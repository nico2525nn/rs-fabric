//! Property tests for the authenticated-v2 readiness pipe that Java writes and
//! Rust decodes (`readiness_protocol::AuthenticatedV2ReadinessDecoder`).
//!
//! Wire layout for one successful launch (165 bytes):
//!   magic "RSFR\x02" (0..5) | 'H' (5) | 'R' (6) | 'C' (7) | 128 lowercase hex (8..136)
//!   | 'B' (136) | 27-byte bind payload (137..164) | terminal 'D' or 'S' (164)

use proptest::prelude::*;
use rs_fabric_runtime::readiness_protocol::{
    encode_authenticated_v2_bind_payload, encode_authenticated_v2_properties_payload,
    AuthenticatedV2Event, AuthenticatedV2ReadinessDecoder, AUTHENTICATED_V2_BIND_PAYLOAD_BYTES,
    AUTHENTICATED_V2_MAGIC, AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES,
};

const C_HEX_START: usize = 8;
const B_MARKER: usize = 8 + AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES;
const B_PAYLOAD_START: usize = B_MARKER + 1;
const TERMINAL: usize = B_PAYLOAD_START + AUTHENTICATED_V2_BIND_PAYLOAD_BYTES;
const STREAM_BYTES: usize = TERMINAL + 1;

#[derive(Clone, Debug)]
struct Launch {
    loaded: [u8; 32],
    raw: [u8; 32],
    family: u8,
    port: u16,
    address: [u8; 16],
    inode: u64,
    stop_requested: bool,
}

impl Launch {
    fn stream(&self) -> Vec<u8> {
        let mut out = AUTHENTICATED_V2_MAGIC.to_vec();
        out.extend_from_slice(b"HRC");
        out.extend_from_slice(&encode_authenticated_v2_properties_payload(
            self.loaded,
            self.raw,
        ));
        out.push(b'B');
        out.extend_from_slice(
            &encode_authenticated_v2_bind_payload(self.family, self.port, self.address, self.inode)
                .expect("generated bind payloads are valid"),
        );
        out.push(if self.stop_requested { b'S' } else { b'D' });
        assert_eq!(out.len(), STREAM_BYTES);
        out
    }

    fn expected_events(&self) -> Vec<AuthenticatedV2Event> {
        let properties = rs_fabric_runtime::readiness_protocol::AuthenticatedV2PropertiesReceipt {
            loaded_properties_digest: self.loaded,
            raw_server_properties_digest: self.raw,
        };
        let bind = rs_fabric_runtime::readiness_protocol::AuthenticatedV2BindReceipt {
            family: self.family,
            port: self.port,
            address: self.address,
            socket_inode: self.inode,
        };
        let mut events = vec![
            AuthenticatedV2Event::SessionHook,
            AuthenticatedV2Event::SessionPath,
            AuthenticatedV2Event::EffectiveProperties(properties),
            AuthenticatedV2Event::AuthenticatedBind(bind),
        ];
        events.push(if self.stop_requested {
            AuthenticatedV2Event::StartupStopRequested
        } else {
            AuthenticatedV2Event::ServerSetup
        });
        events
    }
}

fn launch() -> impl Strategy<Value = Launch> {
    (
        any::<[u8; 32]>(),
        any::<[u8; 32]>(),
        any::<bool>(),
        any::<u16>(),
        any::<[u8; 4]>(),
        any::<[u8; 12]>(),
        any::<u64>(),
        any::<bool>(),
    )
        .prop_map(|(loaded, raw, v4, port, v4_bytes, v6_rest, inode, stop)| {
            let (family, address) = if v4 {
                let mut address = [0_u8; 16];
                address[..4].copy_from_slice(&v4_bytes);
                (4, address)
            } else {
                let mut address = [0_u8; 16];
                address[..4].copy_from_slice(&v4_bytes);
                address[4..].copy_from_slice(&v6_rest);
                (6, address)
            };
            Launch {
                loaded,
                raw,
                family,
                port,
                address,
                inode,
                stop_requested: stop,
            }
        })
}

/// Feeds `bytes` in the given chunk sizes and returns every emitted event.
fn consume_in_chunks(
    decoder: &mut AuthenticatedV2ReadinessDecoder,
    bytes: &[u8],
    cuts: &[usize],
) -> Result<Vec<AuthenticatedV2Event>, String> {
    let mut events = Vec::new();
    let mut start = 0;
    for &cut in cuts {
        let end = (start + cut).min(bytes.len());
        events.extend(decoder.consume(&bytes[start..end])?);
        start = end;
    }
    events.extend(decoder.consume(&bytes[start..])?);
    Ok(events)
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(512))]

    #[test]
    fn valid_launches_round_trip_and_become_ready_only_after_eof(launch in launch()) {
        let stream = launch.stream();
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        let events = decoder.consume(&stream).expect("valid stream is accepted");
        prop_assert_eq!(&events, &launch.expected_events());
        prop_assert!(!decoder.is_ready(), "terminal record alone is not success");
        prop_assert!(!decoder.is_complete());
        decoder.finish().expect("EOF after the terminal record");
        prop_assert!(decoder.is_complete());
        prop_assert_eq!(decoder.is_ready(), !launch.stop_requested);
        prop_assert_eq!(decoder.startup_stop_requested(), launch.stop_requested);
        prop_assert_eq!(
            decoder.properties_receipt().map(|r| r.loaded_properties_digest),
            Some(launch.loaded)
        );
        let bind = decoder.bind_receipt().expect("bind receipt");
        prop_assert_eq!((bind.family, bind.port, bind.address, bind.socket_inode),
            (launch.family, launch.port, launch.address, launch.inode));
    }

    #[test]
    fn chunked_delivery_is_equivalent_to_single_delivery(
        launch in launch(),
        cuts in prop::collection::vec(1_usize..=40, 0..40),
    ) {
        let stream = launch.stream();
        let mut whole = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        let expected = whole.consume(&stream).expect("valid stream");
        let mut chunked = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        let actual = consume_in_chunks(&mut chunked, &stream, &cuts).expect("valid stream");
        prop_assert_eq!(actual, expected);
        chunked.finish().expect("EOF");
        prop_assert_eq!(chunked.is_ready(), !launch.stop_requested);
    }

    #[test]
    fn every_strict_prefix_is_valid_so_far_but_never_ready(
        launch in launch(),
        prefix_len in 0_usize..STREAM_BYTES,
    ) {
        let stream = launch.stream();
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        prop_assert!(decoder.consume(&stream[..prefix_len]).is_ok());
        prop_assert!(decoder.finish().is_err(), "truncated stream must not finish");
        prop_assert!(!decoder.is_ready());
        prop_assert!(!decoder.is_complete());
        prop_assert!(
            decoder.consume(&stream[prefix_len..]).is_err(),
            "a decoder that failed EOF must not recover on later bytes"
        );
    }

    #[test]
    fn any_trailing_byte_after_the_terminal_record_is_rejected(
        launch in launch(),
        trailing in prop::collection::vec(any::<u8>(), 1..16),
    ) {
        let mut stream = launch.stream();
        stream.extend_from_slice(&trailing);
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        prop_assert!(decoder.consume(&stream).is_err());
        prop_assert!(!decoder.is_valid());
        prop_assert!(decoder.finish().is_err());
        prop_assert!(!decoder.is_ready());
    }

    #[test]
    fn a_properties_digest_for_another_server_properties_file_is_rejected(
        launch in launch(),
        mask in prop::array::uniform32(any::<u8>()).prop_filter("nonzero", |m| m.iter().any(|b| *b != 0)),
    ) {
        let mut wrong = launch.raw;
        for (byte, flip) in wrong.iter_mut().zip(mask) {
            *byte ^= flip;
        }
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(wrong);
        prop_assert!(decoder.consume(&launch.stream()).is_err());
        prop_assert!(!decoder.is_ready());
    }

    #[test]
    fn structural_bytes_cannot_be_replaced(
        launch in launch(),
        position in prop_oneof![
            0_usize..5,
            Just(5_usize), Just(6_usize), Just(7_usize),
            Just(B_MARKER), Just(TERMINAL),
        ],
        replacement in any::<u8>(),
    ) {
        let mut stream = launch.stream();
        let original = stream[position];
        let replacement = if position == TERMINAL {
            // 'D' and 'S' are both legal terminals; every other byte is not.
            if replacement == b'D' || replacement == b'S' { b'X' } else { replacement }
        } else {
            replacement
        };
        prop_assume!(replacement != original);
        stream[position] = replacement;
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        let consumed = decoder.consume(&stream);
        prop_assert!(
            consumed.is_err() || decoder.finish().is_err(),
            "replacing structural byte {position} must not yield a complete stream"
        );
        prop_assert!(!decoder.is_ready());
    }

    #[test]
    fn properties_payload_accepts_only_lowercase_hex(
        launch in launch(),
        index in 0_usize..AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES,
        replacement in any::<u8>().prop_filter("not lowercase hex", |b| !matches!(b, b'0'..=b'9' | b'a'..=b'f')),
    ) {
        let mut stream = launch.stream();
        stream[C_HEX_START + index] = replacement;
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        prop_assert!(decoder.consume(&stream).is_err());
        prop_assert!(!decoder.is_valid());
        prop_assert!(!decoder.is_ready());
    }

    #[test]
    fn bind_family_other_than_4_or_6_is_rejected(
        launch in launch(),
        family in any::<u8>().prop_filter("not an IP family", |f| *f != 4 && *f != 6),
    ) {
        let mut stream = launch.stream();
        stream[B_PAYLOAD_START] = family;
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        prop_assert!(decoder.consume(&stream).is_err());
    }

    #[test]
    fn ipv4_bind_with_nonzero_padding_is_rejected(
        launch in launch(),
        padding in prop::collection::vec(1_u8..=255, 12),
        index in 0_usize..12,
    ) {
        let mut stream = launch.stream();
        stream[B_PAYLOAD_START] = 4;
        // Bind payload: family(0) port(1..3) address(3..19); IPv4 uses address[0..4],
        // so its zero padding is address[4..16] = payload[7..19].
        stream[B_PAYLOAD_START + 7 + index] = padding[index];
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        prop_assert!(decoder.consume(&stream).is_err());
    }

    #[test]
    fn arbitrary_bytes_never_panic_never_become_ready_and_emit_bounded_events(
        input in prop::collection::vec(any::<u8>(), 0..512),
        cuts in prop::collection::vec(1_usize..=64, 0..16),
        expected in any::<[u8; 32]>(),
    ) {
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(expected);
        let events = consume_in_chunks(&mut decoder, &input, &cuts).unwrap_or_default();
        // A complete record sequence has at most five events in total, so the
        // decoder's event output is bounded regardless of input length.
        prop_assert!(events.len() <= 5);
        let finished = decoder.finish();
        prop_assert!(finished.is_err() || decoder.is_complete());
        if decoder.is_ready() {
            prop_assert!(input.starts_with(&AUTHENTICATED_V2_MAGIC));
        }
    }

    #[test]
    fn wrong_protocol_version_byte_is_rejected(
        launch in launch(),
        version in any::<u8>().prop_filter("not v2", |v| *v != 2),
    ) {
        let mut stream = launch.stream();
        stream[4] = version;
        let mut decoder = AuthenticatedV2ReadinessDecoder::new(launch.raw);
        prop_assert!(decoder.consume(&stream).is_err());
        prop_assert!(!decoder.is_valid());
    }
}
