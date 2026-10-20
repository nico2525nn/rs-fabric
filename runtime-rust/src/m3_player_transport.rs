//! Single-session M3 transport handoff from Valence's authenticated socket to Fabric's Java player.

use std::{
    collections::VecDeque,
    env,
    net::IpAddr,
    path::PathBuf,
    thread,
    time::{Duration, Instant},
};

use bevy_app::prelude::{App, PreUpdate};
use bevy_ecs::prelude::*;
use valence::{
    client::{Client, ClientMarker, Ip, Properties, SpawnClientsSet, Username},
    event_loop::{EventLoopPlugin, EventLoopPostUpdate, PacketEvent},
    network::{NetworkPlugin, NetworkSettings},
    prelude::IntoSystemConfigs,
    protocol::{encode::WritePacket, profile::Property},
    CompressionThreshold, ServerPlugin, ServerSettings, UniqueId,
};

use crate::java_bridge::JavaCallbackRuntime;

const REQUIRED_ACKNOWLEDGED_TICKS: u64 = 40;
const MAX_PROTOCOL_FRAME_BYTES: usize = 2 * 1024 * 1024;
const MAX_SESSION_QUEUE_BYTES: usize = 8 * 1024 * 1024;
const MAX_SESSION_QUEUE_FRAMES: usize = 128;
const MAX_PACKETS_PER_TICK: usize = 128;
const MAX_OUTBOUND_PACKETS_PER_LOOP: usize = 128;
const MAX_RUN_SECONDS: u64 = 900;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum FailureInjection {
    None,
    BeforeServerStart,
    AfterAcknowledgements(u64),
}

pub fn parse_failure_injection(
    before_server_start: Option<&str>,
    after_acknowledgements: Option<&str>,
) -> Result<FailureInjection, String> {
    let before_server_start = match before_server_start {
        None | Some("0") => false,
        Some("1") => true,
        Some(value) => {
            return Err(format!(
                "invalid M3 pre-start transport-failure injection value {value:?}; expected `0` or `1`"
            ));
        }
    };
    let after_acknowledgements = after_acknowledgements
        .map(|value| {
            value.parse::<u64>().map_err(|error| {
                format!("invalid M3 transport-failure injection threshold {value:?}: {error}")
            })
        })
        .transpose()?;
    if after_acknowledgements == Some(0) {
        return Err("M3 transport-failure injection threshold must be positive".into());
    }
    if before_server_start && after_acknowledgements.is_some() {
        return Err(
            "M3 pre-start and acknowledgement-count transport failure injections are mutually exclusive"
                .into(),
        );
    }

    Ok(if before_server_start {
        FailureInjection::BeforeServerStart
    } else if let Some(threshold) = after_acknowledgements {
        FailureInjection::AfterAcknowledgements(threshold)
    } else {
        FailureInjection::None
    })
}

#[derive(Component)]
struct M3SessionRoute {
    generation: u64,
}

#[derive(Clone)]
struct AuthenticatedProfile {
    uuid: uuid::Uuid,
    username: String,
    properties: Vec<Property>,
    remote_address: IpAddr,
}

struct ActiveSession {
    generation: u64,
    client_entity: Entity,
    profile: AuthenticatedProfile,
    java_opened: bool,
    rust_disconnected: bool,
}

#[derive(Resource, Default)]
struct M3PlayerTransportState {
    next_generation: u64,
    active: Option<ActiveSession>,
    inbound_to_java: VecDeque<Vec<u8>>,
    inbound_bytes: usize,
    inbound_packet_count: u64,
    outbound_packet_count: u64,
    outbound_bytes: u64,
    failure: Option<String>,
}

/// Runs the normal Valence authentication/transport path while Java owns the sole Minecraft player and world.
pub fn run(
    runtime: &JavaCallbackRuntime,
    mut network: NetworkSettings,
    failure_injection: FailureInjection,
) -> Result<(), String> {
    network.max_players = 1;
    network.max_connections = 16;
    if failure_injection == FailureInjection::BeforeServerStart {
        println!("RS_FABRIC_M3_PRESTART_FAILURE_INJECTED");
        return Err(
            "injected M3 Rust transport failure before the Fabric server-start callback".into(),
        );
    }

    let bind_address = network.address;
    let mut app = App::new();
    app.insert_resource(ServerSettings {
        compression_threshold: CompressionThreshold(-1),
        ..ServerSettings::default()
    })
    .insert_resource(network)
    .insert_resource(M3PlayerTransportState::default())
    .add_plugins((ServerPlugin, EventLoopPlugin, NetworkPlugin))
    .add_systems(PreUpdate, capture_new_clients.after(SpawnClientsSet))
    .add_systems(EventLoopPostUpdate, collect_player_packets);

    app.finish();
    app.cleanup();
    println!(
        "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address={bind_address} protocol=763 authentication=valence session_limit=1 compression=disabled"
    );

    let protocol_gate = env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE").map(PathBuf::from);
    let started_at = Instant::now();
    let mut ready_reported = false;
    let mut stop_requested = false;
    let mut stop_requested_at = None;

    loop {
        if let Some(failure) = runtime.phase4_failure() {
            return Err(format!("M3 Java server callback failed: {failure}"));
        }
        if let Some(failure) = app
            .world_mut()
            .resource_mut::<M3PlayerTransportState>()
            .failure
            .take()
        {
            if let Some(active) = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .as_ref()
            {
                let _ = runtime.m3_close_player_session(active.generation);
            }
            return Err(failure);
        }
        if runtime.phase4_server_stopped() {
            // The Java bridge has already asked Minecraft to stop after this
            // failed session. Read its generation-scoped failure once at the
            // terminal boundary instead of polling JNI on every transport loop.
            if let Some(active) = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .as_ref()
            {
                if let Some(failure) = java_player_session_failure(runtime, active.generation)? {
                    return Err(format!("M3 Java player session failed: {failure}"));
                }
            }
            break;
        }
        if started_at.elapsed() > Duration::from_secs(MAX_RUN_SECONDS) {
            return Err(format!(
                "M3 Rust player transport exceeded {MAX_RUN_SECONDS} seconds: server_started={} server_stopped={} acknowledged_ticks={} active_session={}",
                runtime.phase4_server_started(),
                runtime.phase4_server_stopped(),
                runtime.m3_tick_gate_acknowledged_ticks()?,
                app.world().resource::<M3PlayerTransportState>().active.is_some(),
            ));
        }

        if runtime.phase4_server_started() {
            runtime.m3_tick_gate_service_pending()?;
        }

        app.update();

        open_java_session_if_needed(&mut app, runtime)?;
        transfer_rust_packets_to_java(&mut app, runtime)?;
        transfer_java_packets_to_rust(&mut app, runtime)?;
        handle_rust_disconnect(&mut app, runtime)?;

        let acknowledged = runtime.m3_tick_gate_acknowledged_ticks()?;
        if matches!(failure_injection, FailureInjection::AfterAcknowledgements(threshold) if acknowledged >= threshold)
        {
            if let Some(active) = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .as_ref()
                .filter(|active| active.java_opened && !active.rust_disconnected)
            {
                println!(
                    "RS_FABRIC_M3_RUST_TRANSPORT_FAILURE_INJECTED generation={} acknowledged_ticks={acknowledged}",
                    active.generation
                );
                return Err(format!(
                    "injected M3 Rust transport failure after {acknowledged} acknowledged Fabric ticks with an active Java player session"
                ));
            }
        }
        if acknowledged >= REQUIRED_ACKNOWLEDGED_TICKS && !ready_reported {
            if runtime.m3_tick_gate_failure()?.is_some() {
                return Err(format!(
                    "M3 coordinator failed before transport readiness: {:?}",
                    runtime.m3_tick_gate_failure()?
                ));
            }
            println!(
                "RS_FABRIC_M3_RUST_TRANSPORT_READY rust_grants={acknowledged} java_acks={acknowledged} address={bind_address}"
            );
            ready_reported = true;
        }

        if ready_reported
            && protocol_gate.as_ref().is_some_and(|path| path.is_file())
            && !stop_requested
        {
            if stop_requested_at.is_none() {
                stop_requested_at = Some(Instant::now());
            }
            let active = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .as_ref()
                .ok_or_else(|| {
                    "M3 protocol smoke completed without an authenticated Rust client".to_string()
                })?;
            if !active.java_opened || !active.rust_disconnected {
                if stop_requested_at
                    .is_some_and(|started| started.elapsed() > Duration::from_secs(10))
                {
                    return Err(format!(
                        "M3 protocol gate released before the Rust player session closed cleanly: generation={} java_opened={} rust_disconnected={}",
                        active.generation, active.java_opened, active.rust_disconnected
                    ));
                }
            } else if runtime.m3_player_session_closed(active.generation)? {
                runtime.request_fabric_server_stop()?;
                stop_requested = true;
                stop_requested_at = Some(Instant::now());
                println!(
                    "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED generation={} acknowledged_ticks={acknowledged}",
                    active.generation
                );
            } else if stop_requested_at
                .is_some_and(|started| started.elapsed() > Duration::from_secs(10))
            {
                return Err(format!(
                    "Java did not close M3 player-session generation {} within 10 seconds of Rust transport close",
                    active.generation
                ));
            }
        }

        if stop_requested
            && stop_requested_at.is_some_and(|started| started.elapsed() > Duration::from_secs(30))
        {
            return Err("M3 Fabric server did not stop within 30 seconds after the Rust player session closed".into());
        }
        thread::sleep(Duration::from_millis(1));
    }

    let state = app.world().resource::<M3PlayerTransportState>();
    let active = state.active.as_ref().ok_or_else(|| {
        "M3 Fabric server stopped before any authenticated Rust player session was bound"
            .to_string()
    })?;
    let failure = runtime.m3_tick_gate_failure()?;
    if !ready_reported
        || !stop_requested
        || !active.java_opened
        || !active.rust_disconnected
        || !runtime.m3_player_session_closed(active.generation)?
        || failure.is_some()
        || runtime.m3_tick_gate_acknowledged_ticks()? < REQUIRED_ACKNOWLEDGED_TICKS
    {
        return Err(format!(
            "M3 Rust player session ended outside the accepted boundary: ready={ready_reported} stop_requested={stop_requested} java_opened={} rust_disconnected={} java_closed={} acknowledged_ticks={} tick_failure={failure:?}",
            active.java_opened,
            active.rust_disconnected,
            runtime.m3_player_session_closed(active.generation)?,
            runtime.m3_tick_gate_acknowledged_ticks()?,
        ));
    }
    if let Some(failure) = runtime.m3_player_session_failure(active.generation)? {
        return Err(format!("M3 Java player session failed: {failure}"));
    }
    println!(
        "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants={} java_acks={} failure=None",
        runtime.m3_tick_gate_acknowledged_ticks()?,
        runtime.m3_tick_gate_acknowledged_ticks()?,
    );
    println!(
        "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation={} uuid={} username={} rust_packets_to_java={} java_packets_to_rust={} java_outbound_bytes={} rust_disconnect=true java_close=true rust_grants={} java_acks={} failure=None",
        active.generation,
        active.profile.uuid,
        active.profile.username,
        state.inbound_packet_count,
        state.outbound_packet_count,
        state.outbound_bytes,
        runtime.m3_tick_gate_acknowledged_ticks()?,
        runtime.m3_tick_gate_acknowledged_ticks()?,
    );
    Ok(())
}

#[cfg(test)]
mod failure_injection_tests {
    use super::{parse_failure_injection, FailureInjection};

    #[test]
    fn failure_injection_defaults_to_none() {
        assert_eq!(
            parse_failure_injection(None, None).unwrap(),
            FailureInjection::None
        );
        assert_eq!(
            parse_failure_injection(Some("0"), None).unwrap(),
            FailureInjection::None
        );
    }

    #[test]
    fn failure_injection_accepts_prestart_and_positive_ack_thresholds() {
        assert_eq!(
            parse_failure_injection(Some("1"), None).unwrap(),
            FailureInjection::BeforeServerStart
        );
        assert_eq!(
            parse_failure_injection(None, Some("80")).unwrap(),
            FailureInjection::AfterAcknowledgements(80)
        );
    }

    #[test]
    fn failure_injection_rejects_invalid_or_ambiguous_settings() {
        assert!(parse_failure_injection(Some("true"), None).is_err());
        assert!(parse_failure_injection(None, Some("bad")).is_err());
        assert!(parse_failure_injection(None, Some("0")).is_err());
        assert!(parse_failure_injection(Some("1"), Some("80")).is_err());
    }
}

fn capture_new_clients(world: &mut World) {
    let clients = {
        let mut query = world.query_filtered::<
            (Entity, &UniqueId, &Username, &Properties, &Ip),
            Added<ClientMarker>,
        >();
        query
            .iter(world)
            .map(|(entity, uuid, username, properties, ip)| {
                (
                    entity,
                    AuthenticatedProfile {
                        uuid: uuid.0,
                        username: username.0.clone(),
                        properties: properties.0.clone(),
                        remote_address: ip.0,
                    },
                )
            })
            .collect::<Vec<_>>()
    };

    for (entity, profile) in clients {
        let already_active = world.resource::<M3PlayerTransportState>().active.is_some();
        if already_active {
            eprintln!(
                "RS_FABRIC_M3_RUST_TRANSPORT_REJECTED reason=single-player-limit uuid={}",
                profile.uuid
            );
            let _ = world.despawn(entity);
            continue;
        }

        let Some(client) = world.entity_mut(entity).take::<Client>() else {
            world.resource_mut::<M3PlayerTransportState>().failure = Some(
                "Valence spawned an authenticated client without its transport component".into(),
            );
            let _ = world.despawn(entity);
            continue;
        };
        let _ = world.despawn(entity);

        let generation = {
            let mut state = world.resource_mut::<M3PlayerTransportState>();
            match state.next_generation.checked_add(1) {
                Some(generation) => {
                    state.next_generation = generation;
                    Some(generation)
                }
                None => {
                    state.failure = Some("M3 player-session generation exhausted".into());
                    None
                }
            }
        };
        let Some(generation) = generation else {
            drop(client);
            continue;
        };
        let client_entity = world.spawn((client, M3SessionRoute { generation })).id();
        world.resource_mut::<M3PlayerTransportState>().active = Some(ActiveSession {
            generation,
            client_entity,
            profile: profile.clone(),
            java_opened: false,
            rust_disconnected: false,
        });
        println!(
            "RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation={generation} uuid={} username={} remote={}",
            profile.uuid, profile.username, profile.remote_address
        );
    }
}

fn collect_player_packets(
    mut packets: EventReader<PacketEvent>,
    routes: Query<&M3SessionRoute>,
    mut state: ResMut<M3PlayerTransportState>,
) {
    let Some((entity, generation)) = state
        .active
        .as_ref()
        .map(|active| (active.client_entity, active.generation))
    else {
        return;
    };
    for packet in packets.read() {
        if packet.client != entity {
            continue;
        }
        if !matches!(routes.get(packet.client), Ok(route) if route.generation == generation) {
            continue;
        }
        let frame = match encode_frame(packet.id, &packet.data) {
            Ok(frame) => frame,
            Err(error) => {
                state.failure = Some(format!(
                    "invalid Rust transport packet for generation {generation}: {error}"
                ));
                state.inbound_to_java.clear();
                state.inbound_bytes = 0;
                return;
            }
        };
        if state.inbound_to_java.len() >= MAX_SESSION_QUEUE_FRAMES
            || state.inbound_bytes > MAX_SESSION_QUEUE_BYTES.saturating_sub(frame.len())
        {
            state.failure = Some(format!(
                "Rust-to-Java player-session queue exceeded its {}-frame/{}-byte bound",
                MAX_SESSION_QUEUE_FRAMES, MAX_SESSION_QUEUE_BYTES
            ));
            state.inbound_to_java.clear();
            state.inbound_bytes = 0;
            return;
        }
        state.inbound_bytes += frame.len();
        state.inbound_packet_count += 1;
        state.inbound_to_java.push_back(frame);
    }
}

fn open_java_session_if_needed(app: &mut App, runtime: &JavaCallbackRuntime) -> Result<(), String> {
    let pending = {
        let state = app.world().resource::<M3PlayerTransportState>();
        state.active.as_ref().and_then(|active| {
            (!active.java_opened).then(|| (active.generation, active.profile.clone()))
        })
    };
    let Some((generation, profile)) = pending else {
        return Ok(());
    };
    let properties_json = serde_json::to_string(&profile.properties).map_err(|error| {
        format!("cannot serialize authenticated Rust profile properties: {error}")
    })?;
    let opened = runtime.m3_open_player_session(
        generation,
        &profile.uuid.to_string(),
        &profile.username,
        &properties_json,
        &profile.remote_address.to_string(),
    )?;
    if !opened {
        return Err(format!(
            "Java rejected Rust-authenticated player-session generation {generation}"
        ));
    }
    let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
    let active = state
        .active
        .as_mut()
        .filter(|active| active.generation == generation)
        .ok_or_else(|| {
            "authenticated Rust player session changed during Java admission".to_string()
        })?;
    active.java_opened = true;
    println!(
        "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation={generation} uuid={} username={}",
        profile.uuid, profile.username
    );
    Ok(())
}

fn transfer_rust_packets_to_java(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
) -> Result<(), String> {
    let generation = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .as_ref()
        .filter(|active| active.java_opened)
        .map(|active| active.generation);
    let Some(generation) = generation else {
        return Ok(());
    };

    for _ in 0..MAX_PACKETS_PER_TICK {
        let frame = {
            let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
            let frame = state.inbound_to_java.pop_front();
            if let Some(frame) = &frame {
                state.inbound_bytes = state.inbound_bytes.saturating_sub(frame.len());
            }
            frame
        };
        let Some(frame) = frame else {
            break;
        };
        if !runtime.m3_send_player_packet(generation, &frame)? {
            if let Some(failure) = java_player_session_failure(runtime, generation)? {
                return Err(format!("M3 Java player session failed: {failure}"));
            }
            return Err(format!(
                "Java rejected Rust packet for player-session generation {generation}"
            ));
        }
    }
    Ok(())
}

fn java_player_session_failure(
    runtime: &JavaCallbackRuntime,
    generation: u64,
) -> Result<Option<String>, String> {
    let failure = runtime.m3_player_session_failure(generation)?;
    if failure.is_some() {
        println!("RS_FABRIC_M3_JAVA_PLAYER_SESSION_FAILURE_OBSERVED generation={generation}");
    }
    Ok(failure)
}

fn transfer_java_packets_to_rust(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
) -> Result<(), String> {
    let Some((generation, entity, java_opened)) = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .as_ref()
        .map(|active| (active.generation, active.client_entity, active.java_opened))
    else {
        return Ok(());
    };
    if !java_opened {
        return Ok(());
    }

    let mut staged_bytes = 0usize;
    let mut frames = Vec::with_capacity(MAX_OUTBOUND_PACKETS_PER_LOOP);
    loop {
        if frames.len() >= MAX_OUTBOUND_PACKETS_PER_LOOP || staged_bytes >= MAX_SESSION_QUEUE_BYTES
        {
            break;
        }
        let Some(frame) = runtime.m3_poll_player_packet(generation)? else {
            break;
        };
        if !valid_frame(&frame) {
            return Err(format!(
                "Java emitted a malformed or oversized Rust-bound packet for generation {generation}"
            ));
        }
        staged_bytes = staged_bytes.saturating_add(frame.len());
        frames.push(frame);
    }

    if !frames.is_empty() {
        let mut client = app
            .world_mut()
            .get_mut::<Client>(entity)
            .ok_or_else(|| "Java sent a packet after its Rust transport closed".to_string())?;
        for frame in &frames {
            client.write_packet_bytes(frame);
        }
        client.flush_packets().map_err(|error| {
            format!("cannot flush Java player packet through Valence: {error:#}")
        })?;
        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
        state.outbound_packet_count = state
            .outbound_packet_count
            .saturating_add(frames.len() as u64);
        state.outbound_bytes = state.outbound_bytes.saturating_add(staged_bytes as u64);
    }
    Ok(())
}

fn handle_rust_disconnect(app: &mut App, runtime: &JavaCallbackRuntime) -> Result<(), String> {
    let disconnected = {
        let world = app.world_mut();
        let state = world.resource::<M3PlayerTransportState>();
        state.active.as_ref().and_then(|active| {
            (!active.rust_disconnected && world.get::<Client>(active.client_entity).is_none())
                .then_some(active.generation)
        })
    };
    let Some(generation) = disconnected else {
        return Ok(());
    };
    if !runtime.m3_close_player_session(generation)? {
        return Err(format!(
            "Java rejected close for disconnected Rust player-session generation {generation}"
        ));
    }
    let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
    if let Some(active) = state
        .active
        .as_mut()
        .filter(|active| active.generation == generation)
    {
        active.rust_disconnected = true;
    }
    println!("RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation={generation}");
    Ok(())
}

fn encode_frame(packet_id: i32, body: &[u8]) -> Result<Vec<u8>, String> {
    if packet_id < 0 {
        return Err("negative Minecraft packet id".into());
    }
    let mut payload = encode_varint(packet_id as u32);
    payload.extend_from_slice(body);
    if payload.len() > MAX_PROTOCOL_FRAME_BYTES {
        return Err(format!(
            "packet body exceeds {MAX_PROTOCOL_FRAME_BYTES} bytes"
        ));
    }
    let mut frame = encode_varint(payload.len() as u32);
    frame.extend_from_slice(&payload);
    if !valid_frame(&frame) {
        return Err("encoded frame failed its own Protocol 763 boundary check".into());
    }
    Ok(frame)
}

fn valid_frame(frame: &[u8]) -> bool {
    if frame.len() < 2 || frame.len() > MAX_PROTOCOL_FRAME_BYTES {
        return false;
    }
    let Some((frame_length, offset)) = decode_nonnegative_varint(frame, 0) else {
        return false;
    };
    if frame_length < 1 || offset.saturating_add(frame_length) != frame.len() {
        return false;
    }
    matches!(decode_nonnegative_varint(frame, offset), Some((_, end)) if end <= frame.len())
}

fn encode_varint(mut value: u32) -> Vec<u8> {
    let mut encoded = Vec::with_capacity(5);
    loop {
        let mut current = (value & 0x7f) as u8;
        value >>= 7;
        if value != 0 {
            current |= 0x80;
        }
        encoded.push(current);
        if value == 0 {
            return encoded;
        }
    }
}

fn decode_nonnegative_varint(bytes: &[u8], offset: usize) -> Option<(usize, usize)> {
    let mut value = 0usize;
    for index in 0..5 {
        let current = *bytes.get(offset.checked_add(index)?)?;
        let payload = (current & 0x7f) as usize;
        if index == 4 && payload > 0x07 {
            return None;
        }
        value |= payload.checked_shl((index * 7) as u32)?;
        if current & 0x80 == 0 {
            if index > 0 && payload == 0 {
                return None;
            }
            return Some((value, offset + index + 1));
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::{decode_nonnegative_varint, encode_frame, encode_varint, valid_frame};

    #[test]
    fn protocol_frame_round_trips_boundaries_and_empty_packet_bodies() {
        assert_eq!(encode_varint(0), [0]);
        assert_eq!(encode_varint(127), [127]);
        assert_eq!(encode_varint(128), [128, 1]);
        assert_eq!(encode_frame(0, &[]).unwrap(), [1, 0]);
        assert_eq!(encode_frame(300, &[9, 8]).unwrap(), [4, 0xac, 2, 9, 8]);
        assert!(valid_frame(&[1, 0]));
        assert!(!valid_frame(&[2, 0]));
        assert!(!valid_frame(&[0, 0]));
        assert!(!valid_frame(&[2, 0x80, 0]));
    }

    #[test]
    fn protocol_varint_requires_canonical_nonnegative_encoding() {
        assert_eq!(decode_nonnegative_varint(&[0], 0), Some((0, 1)));
        assert_eq!(decode_nonnegative_varint(&[0x80, 1], 0), Some((128, 2)));
        assert_eq!(decode_nonnegative_varint(&[0x80, 0], 0), None);
        assert_eq!(decode_nonnegative_varint(&[0xff; 5], 0), None);
        assert_eq!(decode_nonnegative_varint(&[0x80], 0), None);
    }
}
