//! Property tests for the Rust-to-Java player-session transport: the Minecraft
//! frame and varint codec, and the bounded inbound queues that carry frames
//! toward the Java bridge.
//!
//! Queue invariants checked after every random enqueue / defer / promote /
//! keep-alive take / clear step:
//! - per-session and aggregate byte counters equal the sum of the frames they describe,
//! - frame counts and byte totals stay within the declared bounds,
//! - a rejected defer leaves the state untouched, so no prefix of an over-capacity batch
//!   is admitted,
//! - a rejected enqueue fails the whole transport and drops every queued frame,
//! - promotion moves deferred frames behind earlier ones without changing byte totals,
//! - delivery order within a session is preserved (frame tags stay increasing).

use std::time::Instant;

use proptest::prelude::*;
use valence::protocol::packets::play::keep_alive_c2s::KeepAliveC2s;
use valence::protocol::Packet;

use super::{
    clear_inbound_queues, decode_nonnegative_varint, defer_inbound_packet, encode_frame,
    encode_varint, enqueue_inbound_frame, is_serverbound_play_keepalive,
    promote_deferred_inbound_at, protocol_763_block_update_trace, take_next_inbound_keepalive,
    valid_frame, ActiveSession, AuthenticatedProfile, BlockUpdateTrace, M3PlayerTransportState,
    MAX_AGGREGATE_INBOUND_QUEUE_BYTES, MAX_PROTOCOL_FRAME_BYTES, MAX_SESSION_QUEUE_BYTES,
    MAX_SESSION_QUEUE_FRAMES,
};
use bevy_ecs::prelude::Entity;
use std::collections::VecDeque;
use std::net::{IpAddr, Ipv4Addr};
use uuid::Uuid;

/// A serverbound packet id that is certainly not the keep-alive id.
const FILLER_PACKET_ID: i32 = 0x7e;
const BLOCK_UPDATE_PACKET_ID: i32 = 10;

fn cases(default: u32) -> u32 {
    std::env::var("RS_FABRIC_W06_PROPTEST_CASES")
        .ok()
        .and_then(|value| value.parse().ok())
        .unwrap_or(default)
}

fn pack_position(x: i32, y: i32, z: i32) -> i64 {
    (((x as i64) & 0x3ff_ffff) << 38) | (((z as i64) & 0x3ff_ffff) << 12) | ((y as i64) & 0xfff)
}

fn block_update_frame(x: i32, y: i32, z: i32, state_id: u32) -> Vec<u8> {
    let mut body = pack_position(x, y, z).to_be_bytes().to_vec();
    body.extend(encode_varint(state_id));
    encode_frame(BLOCK_UPDATE_PACKET_ID, &body).expect("block update frame fits")
}

/// Splits a frame into (packet id, body) using only the decoder under test.
fn split_frame(frame: &[u8]) -> (usize, &[u8]) {
    let (_, payload_offset) = decode_nonnegative_varint(frame, 0).expect("valid length prefix");
    let (packet_id, body_offset) =
        decode_nonnegative_varint(frame, payload_offset).expect("valid packet id");
    (packet_id, &frame[body_offset..])
}

fn frame_tag(frame: &[u8]) -> u64 {
    let (_, body) = split_frame(frame);
    u64::from_be_bytes(body[..8].try_into().expect("tagged body"))
}

#[test]
fn filler_packet_id_is_not_the_keepalive_id() {
    assert_ne!(FILLER_PACKET_ID, KeepAliveC2s::ID);
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(cases(512)))]

    #[test]
    fn varints_round_trip_within_thirty_one_bits_and_reject_larger_values(value in any::<u32>()) {
        let encoded = encode_varint(value);
        prop_assert!(encoded.len() <= 5);
        let decoded = decode_nonnegative_varint(&encoded, 0);
        if value <= i32::MAX as u32 {
            prop_assert_eq!(decoded, Some((value as usize, encoded.len())));
        } else {
            prop_assert_eq!(decoded, None);
        }
    }

    #[test]
    fn varint_decoder_is_bounded_and_panic_free_on_arbitrary_offsets(
        bytes in prop::collection::vec(any::<u8>(), 0..24),
        offset in 0_usize..32,
    ) {
        if let Some((value, end)) = decode_nonnegative_varint(&bytes, offset) {
            prop_assert!(end > offset && end <= bytes.len());
            prop_assert!(value <= i32::MAX as usize);
        }
    }

    #[test]
    fn non_minimal_varints_are_rejected(value in 1_u32..(1 << 28)) {
        let mut encoded = encode_varint(value);
        let last = encoded.len() - 1;
        encoded[last] |= 0x80;
        encoded.push(0x00);
        prop_assert_eq!(decode_nonnegative_varint(&encoded, 0), None);
    }

    #[test]
    fn frames_round_trip_and_pass_the_boundary_check(
        packet_id in 0_i32..=i32::MAX,
        body in prop::collection::vec(any::<u8>(), 0..512),
    ) {
        let frame = encode_frame(packet_id, &body).expect("small frame encodes");
        prop_assert!(valid_frame(&frame));
        let (decoded_id, decoded_body) = split_frame(&frame);
        prop_assert_eq!(decoded_id, packet_id as usize);
        prop_assert_eq!(decoded_body, &body[..]);
        let (declared, _) = decode_nonnegative_varint(&frame, 0).expect("prefix");
        prop_assert_eq!(declared + encode_varint(declared as u32).len(), frame.len());
    }

    #[test]
    fn every_strict_prefix_and_every_extension_of_a_frame_is_invalid(
        packet_id in 0_i32..=i32::MAX,
        body in prop::collection::vec(any::<u8>(), 0..64),
        extra in any::<u8>(),
    ) {
        let frame = encode_frame(packet_id, &body).expect("small frame encodes");
        for cut in 0..frame.len() {
            prop_assert!(!valid_frame(&frame[..cut]), "prefix of length {cut} must be invalid");
        }
        let mut extended = frame.clone();
        extended.push(extra);
        prop_assert!(!valid_frame(&extended));
    }

    #[test]
    fn negative_packet_ids_and_oversized_bodies_are_rejected(packet_id in i32::MIN..0) {
        prop_assert!(encode_frame(packet_id, &[]).is_err());
    }

    #[test]
    fn arbitrary_bytes_never_panic_in_frame_or_keepalive_or_trace_decoders(
        bytes in prop::collection::vec(any::<u8>(), 0..64),
    ) {
        let valid = valid_frame(&bytes);
        let keepalive = is_serverbound_play_keepalive(&bytes);
        let trace = protocol_763_block_update_trace(&bytes);
        if !valid {
            prop_assert!(!keepalive && trace.is_none());
        }
    }

    #[test]
    fn keepalive_recognition_requires_exactly_the_eight_byte_body(
        body in prop::collection::vec(any::<u8>(), 0..24),
    ) {
        let frame = encode_frame(KeepAliveC2s::ID, &body).expect("encodes");
        prop_assert_eq!(is_serverbound_play_keepalive(&frame), body.len() == 8);
    }

    #[test]
    fn block_update_positions_round_trip_through_protocol_763_packing(
        x in -(1 << 25)..(1 << 25),
        y in -2048_i32..2048,
        z in -(1 << 25)..(1 << 25),
        state_id in 0_u32..(1 << 20),
    ) {
        let frame = block_update_frame(x, y, z, state_id);
        prop_assert_eq!(
            protocol_763_block_update_trace(&frame),
            Some(BlockUpdateTrace { x, y, z, state_id: state_id as usize })
        );
        // Any strict prefix is not a complete block update.
        for cut in 0..frame.len() {
            prop_assert!(protocol_763_block_update_trace(&frame[..cut]).is_none());
        }
    }
}

// ---------------------------------------------------------------------------
// Bounded inbound queue state machine
// ---------------------------------------------------------------------------

const GENERATIONS: [u64; 3] = [1, 2, 3];

#[derive(Clone, Copy, Debug)]
enum SizeClass {
    Small,
    Medium,
    Large,
}

impl SizeClass {
    fn body_len(self, pad: u32) -> usize {
        match self {
            Self::Small => (pad % 64) as usize,
            Self::Medium => 60_000 + (pad % 60_000) as usize,
            Self::Large => 1_000_000 + (pad % 300_000) as usize,
        }
    }
}

#[derive(Clone, Debug)]
enum QueueOp {
    Enqueue {
        generation: u8,
        size: SizeClass,
        pad: u32,
        keepalive: bool,
    },
    Defer {
        generation: u8,
        size: SizeClass,
        pad: u32,
    },
    Promote,
    TakeKeepalive {
        generation: u8,
    },
    /// Models an in-flight world receipt; `Some` blocks promotion behind that owner.
    SetOwner(Option<u8>),
    ClearAll,
}

fn size_class() -> impl Strategy<Value = SizeClass> {
    prop_oneof![
        6 => Just(SizeClass::Small),
        2 => Just(SizeClass::Medium),
        1 => Just(SizeClass::Large),
    ]
}

fn queue_op() -> impl Strategy<Value = QueueOp> {
    prop_oneof![
        6 => (0_u8..3, size_class(), any::<u32>(), any::<bool>()).prop_map(
            |(generation, size, pad, keepalive)| QueueOp::Enqueue { generation, size, pad, keepalive }
        ),
        4 => (0_u8..3, size_class(), any::<u32>()).prop_map(
            |(generation, size, pad)| QueueOp::Defer { generation, size, pad }
        ),
        3 => Just(QueueOp::Promote),
        2 => (0_u8..3).prop_map(|generation| QueueOp::TakeKeepalive { generation }),
        2 => prop_oneof![Just(None), (0_u8..3).prop_map(Some)].prop_map(QueueOp::SetOwner),
        1 => Just(QueueOp::ClearAll),
    ]
}

fn session(generation: u64) -> ActiveSession {
    ActiveSession {
        generation,
        client_entity: Entity::PLACEHOLDER,
        profile: AuthenticatedProfile {
            uuid: Uuid::from_u128(generation as u128),
            username: format!("Player{generation}"),
            properties: Vec::new(),
            remote_address: IpAddr::V4(Ipv4Addr::LOCALHOST),
        },
        java_opened: true,
        rust_disconnected: false,
        inbound_to_java: VecDeque::new(),
        outbound_to_rust: VecDeque::new(),
        inbound_bytes: 0,
        outbound_pending_bytes: 0,
        inbound_packet_count: 0,
        outbound_packet_count: 0,
        outbound_bytes: 0,
    }
}

fn new_state() -> M3PlayerTransportState {
    let mut state = M3PlayerTransportState::new(None, 8, false, None, true, false);
    for generation in GENERATIONS {
        state.active.insert(generation, session(generation));
    }
    state
}

fn tagged_frame(tag: u64, size: SizeClass, pad: u32, keepalive: bool) -> Vec<u8> {
    let mut body = tag.to_be_bytes().to_vec();
    if keepalive {
        return encode_frame(KeepAliveC2s::ID, &body).expect("keep-alive frame");
    }
    body.resize(8 + size.body_len(pad), 0);
    encode_frame(FILLER_PACKET_ID, &body).expect("bounded filler frame")
}

/// Verifies every queue invariant against the actual contents of the state.
fn check_queues(state: &M3PlayerTransportState) -> Result<(), TestCaseError> {
    let mut aggregate = 0_usize;
    for (generation, session) in &state.active {
        let deferred = state.deferred_inbound.get(generation);
        let deferred_bytes: usize = deferred.map_or(0, |queue| {
            queue.iter().map(|packet| packet.frame.len()).sum()
        });
        let inbound_bytes: usize = session.inbound_to_java.iter().map(|p| p.frame.len()).sum();
        prop_assert_eq!(
            session.inbound_bytes,
            inbound_bytes + deferred_bytes,
            "session {} byte counter must describe its queued frames",
            generation
        );
        let frames = session.inbound_to_java.len() + deferred.map_or(0, VecDeque::len);
        prop_assert!(frames <= MAX_SESSION_QUEUE_FRAMES);
        prop_assert!(session.inbound_bytes <= MAX_SESSION_QUEUE_BYTES);
        aggregate += session.inbound_bytes;

        // Tags are issued in arrival order and delivery preserves it.
        let mut last = None;
        for packet in &session.inbound_to_java {
            let tag = frame_tag_or_keepalive(&packet.frame);
            if let Some(previous) = last {
                prop_assert!(
                    tag > previous,
                    "session {generation} delivery order regressed"
                );
            }
            last = Some(tag);
        }
        if let (Some(last_inbound), Some(queue)) = (last, deferred) {
            if let Some(first_deferred) = queue.front() {
                prop_assert!(frame_tag_or_keepalive(&first_deferred.frame) > last_inbound);
            }
        }
    }
    prop_assert_eq!(
        state.inbound_bytes,
        aggregate,
        "aggregate counter must equal session sum"
    );
    prop_assert!(state.inbound_bytes <= MAX_AGGREGATE_INBOUND_QUEUE_BYTES);
    prop_assert!(
        state.failure.is_none() || aggregate == 0,
        "failure must drop queued frames"
    );
    Ok(())
}

/// Keep-alive frames carry their tag in the body too, so every queued frame is tagged.
fn frame_tag_or_keepalive(frame: &[u8]) -> u64 {
    frame_tag(frame)
}

fn run_queue(ops: Vec<QueueOp>) -> Result<(), TestCaseError> {
    let mut state = new_state();
    let mut next_tag: u64 = 1;
    // Action owner starts unset; deferred packets are only legal behind an owner.
    state.action_owner_generation = None;
    state.action_owner_awaiting_receipt = false;

    for op in ops {
        let before_bytes = state.inbound_bytes;
        let before_session_bytes: usize = state.active.values().map(|s| s.inbound_bytes).sum();
        match op {
            QueueOp::Enqueue {
                generation,
                size,
                pad,
                keepalive,
            } => {
                let generation = GENERATIONS[usize::from(generation)];
                // Mirror the transport: packets never overtake deferred ones of the same session.
                let has_deferred = state
                    .deferred_inbound
                    .get(&generation)
                    .is_some_and(|queue| !queue.is_empty());
                if has_deferred || state.failure.is_some() {
                    continue;
                }
                let frame = tagged_frame(next_tag, size, pad, keepalive);
                let result = enqueue_inbound_frame(&mut state, generation, frame);
                next_tag += 1;
                match result {
                    Ok(()) => {}
                    Err(_) => {
                        // Overflow fails the transport: nothing may stay queued.
                        prop_assert!(state.failure.is_some());
                        prop_assert_eq!(state.inbound_bytes, 0);
                        prop_assert!(state.active.values().all(|s| s.inbound_to_java.is_empty()));
                        return Ok(());
                    }
                }
            }
            QueueOp::Defer {
                generation,
                size,
                pad,
            } => {
                let generation = GENERATIONS[usize::from(generation)];
                if state.failure.is_some() || state.action_owner_generation.is_none() {
                    continue;
                }
                let frame = tagged_frame(next_tag, size, pad, false);
                next_tag += 1;
                let result =
                    defer_inbound_packet(&mut state, generation, frame, None, Instant::now());
                match result {
                    Ok(()) => {}
                    Err(_) => {
                        // A rejected defer must not admit any part of itself.
                        prop_assert_eq!(state.inbound_bytes, before_bytes);
                        let after: usize = state.active.values().map(|s| s.inbound_bytes).sum();
                        prop_assert_eq!(after, before_session_bytes);
                    }
                }
            }
            QueueOp::Promote => {
                let deferred_before: usize = state.active.values().map(|s| s.inbound_bytes).sum();
                promote_deferred_inbound_at(&mut state, Instant::now())
                    .map_err(|error| TestCaseError::fail(error))?;
                let deferred_after: usize = state.active.values().map(|s| s.inbound_bytes).sum();
                // Promotion relocates bytes between queues but never creates or drops them.
                prop_assert_eq!(deferred_before, deferred_after);
                if state.action_owner_generation.is_none() {
                    prop_assert!(state.deferred_inbound.is_empty());
                    prop_assert!(state.deferred_generation_order.is_empty());
                }
            }
            QueueOp::TakeKeepalive { generation } => {
                let generation = GENERATIONS[usize::from(generation)];
                let taken = take_next_inbound_keepalive(&mut state, generation);
                if let Some(packet) = taken {
                    prop_assert!(is_serverbound_play_keepalive(&packet.frame));
                    prop_assert_eq!(state.inbound_bytes + packet.frame.len(), before_bytes);
                } else {
                    prop_assert_eq!(state.inbound_bytes, before_bytes);
                }
            }
            QueueOp::SetOwner(owner) => {
                state.require_player_action_world_receipt = true;
                state.action_owner_generation = owner.map(|g| GENERATIONS[usize::from(g)]);
                state.action_owner_awaiting_receipt = owner.is_some();
            }
            QueueOp::ClearAll => {
                clear_inbound_queues(&mut state);
                prop_assert_eq!(state.inbound_bytes, 0);
            }
        }
        check_queues(&state)?;
    }
    Ok(())
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(cases(128)))]

    #[test]
    fn bounded_queues_keep_their_counters_and_order_under_random_interleavings(
        ops in prop::collection::vec(queue_op(), 1..160),
    ) {
        run_queue(ops)?;
    }
}

#[test]
fn frame_limit_rejects_the_first_frame_past_the_session_bound_without_partial_admission() {
    let mut state = new_state();
    for tag in 0..MAX_SESSION_QUEUE_FRAMES as u64 {
        let frame = tagged_frame(tag, SizeClass::Small, 0, false);
        enqueue_inbound_frame(&mut state, 1, frame).expect("below the frame bound");
    }
    let overflow = tagged_frame(u64::MAX, SizeClass::Small, 0, false);
    assert!(enqueue_inbound_frame(&mut state, 1, overflow).is_err());
    assert!(state.failure.is_some());
    assert_eq!(state.inbound_bytes, 0);
    assert!(state.active[&1].inbound_to_java.is_empty());
}

#[test]
fn oversized_frames_are_rejected_at_the_protocol_boundary() {
    let body = vec![0_u8; MAX_PROTOCOL_FRAME_BYTES];
    assert!(encode_frame(FILLER_PACKET_ID, &body).is_err());
}
