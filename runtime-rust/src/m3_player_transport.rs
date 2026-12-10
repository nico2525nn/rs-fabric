//! Bounded per-generation M3 handoff from Valence sockets to Fabric Java player sessions.

use std::{
    collections::{BTreeMap, VecDeque},
    env,
    net::IpAddr,
    path::PathBuf,
    sync::{Arc, Mutex, OnceLock},
    thread,
    time::{Duration, Instant},
};

use bevy_app::prelude::{App, PreUpdate};
use bevy_ecs::{prelude::*, world::Command};
use uuid::Uuid;
use valence::{
    client::{Client, ClientMarker, DisconnectClient, Ip, Properties, SpawnClientsSet, Username},
    event_loop::{EventLoopPlugin, EventLoopPostUpdate, PacketEvent},
    network::{NetworkPlugin, NetworkSettings, SharedNetworkState},
    prelude::IntoSystemConfigs,
    protocol::{
        encode::WritePacket,
        packets::play::{
            player_action_c2s::PlayerAction, BookUpdateC2s, KeepAliveC2s, PlayerActionC2s,
            PlayerInteractBlockC2s,
        },
        profile::Property,
        text::IntoText,
        Packet,
    },
    CompressionThreshold, ServerPlugin, ServerSettings, UniqueId,
};

use crate::java_bridge::JavaCallbackRuntime;
use crate::m3_player_action::{
    M3PlayerActionResult, M3PlayerActionTracker, M3PlayerActionWorldExpectation,
};
use crate::m3_tick_gate::{M3PlayerActionRegistration, M3RepeatActionRoute};
use crate::m3_world_commit::M3WorldCommitReceipt;
use crate::m3_world_mutation::is_supported_m3_dimension;
use crate::m3_world_snapshot::M3WorldSnapshot;
use crate::tick_authority::{RustTickPermitScheduler, RUST_TICK_INTERVAL};

const REQUIRED_ACKNOWLEDGED_TICKS: u64 = 40;
const MAX_PROTOCOL_FRAME_BYTES: usize = 2 * 1024 * 1024;
const MAX_SESSION_QUEUE_BYTES: usize = 8 * 1024 * 1024;
const MAX_AGGREGATE_INBOUND_QUEUE_BYTES: usize = 64 * 1024 * 1024;
const MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES: usize = 128 * 1024 * 1024;
// A durability-fenced world tick may pause Java packet dispatch while the Rust
// network loop remains live. Bound the resulting per-session input backlog so
// KeepAlive replies can be serviced without dropping ordinary client packets.
const MAX_SESSION_QUEUE_FRAMES: usize = 4096;
const MAX_PACKETS_PER_TICK: usize = 128;
const MAX_OUTBOUND_PACKETS_PER_LOOP: usize = 128;
const MAX_OUTBOUND_BYTES_PER_LOOP: usize = 256 * 1024;
const TRACE_OUTBOUND_BLOCK_UPDATES_ENV: &str = "RS_FABRIC_M3_TRACE_OUTBOUND_BLOCK_UPDATES";
static TRACE_OUTBOUND_BLOCK_UPDATES: OnceLock<bool> = OnceLock::new();
const MAX_PLAYER_ACTION_PERMIT_BYTES: usize = 2048;
const MAX_RUN_SECONDS: u64 = 900;
const MAX_REQUIRED_SESSIONS: u64 = 16;
const ACTION_ABORT_CLOSE_CONFIRMATION_TIMEOUT: Duration = Duration::from_secs(10);
const EXPECTED_PLAYERDATA_FILE_FORCE_FAILURE: &str =
    "java.io.IOException: injected M3 durability force failure at playerdata-file";
const EXPECTED_PLAYERDATA_READBACK_RECEIPT_CALLBACK_FAILURE: &str =
    "M3 playerdata readback receipt rejected: InvalidPlayerDataReadbackReceipt";
const EXPECTED_PLAYERDATA_READBACK_RECEIPT_REJECTION: &str =
    "java.lang.IllegalStateException: Rust rejected the exact forced M3 playerdata readback receipt";
/// Allows Minecraft's world and region saves to finish before an M3 smoke fails closed.
pub const M3_SERVER_STOP_TIMEOUT: Duration = Duration::from_secs(300);

fn player_session_tick_counts_match(
    clock_opportunities: u64,
    clock_matched_grants: u64,
    granted_ticks: u64,
    acknowledged_ticks: u64,
) -> bool {
    clock_opportunities == clock_matched_grants
        && clock_matched_grants == granted_ticks
        && granted_ticks == acknowledged_ticks
}

fn tick_window_valid_for_profile(
    bounded_verification: bool,
    ready_reported: bool,
    acknowledged_ticks: u64,
    minimum_grant_interval_micros: Option<u128>,
) -> bool {
    if bounded_verification {
        ready_reported
            && acknowledged_ticks >= REQUIRED_ACKNOWLEDGED_TICKS
            && minimum_grant_interval_micros
                .is_some_and(|interval| interval >= RUST_TICK_INTERVAL.as_micros())
    } else {
        minimum_grant_interval_micros
            .is_none_or(|interval| interval >= RUST_TICK_INTERVAL.as_micros())
    }
}

fn poll_world_snapshot_before_action_deadline(
    require_world_snapshot: bool,
    last_observed_world_snapshot_sequence: u64,
    poll_world_snapshot: impl FnOnce() -> Result<Option<M3WorldSnapshot>, String>,
    check_action_deadline: impl FnOnce() -> Option<String>,
) -> Result<(Option<M3WorldSnapshot>, Option<String>), String> {
    let world_snapshot = if require_world_snapshot {
        poll_world_snapshot()?
    } else {
        None
    };
    let unobserved_world_snapshot = world_snapshot
        .as_ref()
        .is_some_and(|snapshot| snapshot.sequence() > last_observed_world_snapshot_sequence);
    let action_deadline_failure = if unobserved_world_snapshot {
        None
    } else {
        check_action_deadline()
    };
    Ok((world_snapshot, action_deadline_failure))
}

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

pub fn parse_required_sessions(value: Option<&str>) -> Result<u64, String> {
    let Some(value) = value else {
        return Ok(1);
    };
    let sessions = value
        .parse::<u64>()
        .map_err(|error| format!("invalid M3 required player-session count {value:?}: {error}"))?;
    if !(1..=MAX_REQUIRED_SESSIONS).contains(&sessions) {
        return Err(format!(
            "M3 required player-session count must be between 1 and {MAX_REQUIRED_SESSIONS}"
        ));
    }
    Ok(sessions)
}

pub fn parse_max_active_sessions(
    value: Option<&str>,
    required_sessions: u64,
) -> Result<usize, String> {
    if !(1..=MAX_REQUIRED_SESSIONS).contains(&required_sessions) {
        return Err(format!(
            "M3 required player-session count must be between 1 and {MAX_REQUIRED_SESSIONS}"
        ));
    }
    let max_active_sessions = parse_required_sessions(value)?;
    if max_active_sessions > required_sessions {
        return Err(format!(
            "M3 maximum active player-session count cannot exceed required_sessions={required_sessions}"
        ));
    }
    Ok(max_active_sessions as usize)
}

pub fn parse_queue_drain_pause(value: Option<&str>) -> Result<bool, String> {
    match value {
        None | Some("0") => Ok(false),
        Some("1") => Ok(true),
        Some(value) => Err(format!(
            "invalid M3 player-queue drain-pause value {value:?}; expected `0` or `1`"
        )),
    }
}

fn configure_network_session_capacity(
    network: &mut NetworkSettings,
    capacity: usize,
) -> Result<(), String> {
    if !(1..=MAX_REQUIRED_SESSIONS as usize).contains(&capacity) {
        return Err(format!(
            "M3 active player-session capacity must be between 1 and {MAX_REQUIRED_SESSIONS}"
        ));
    }
    network.max_players = capacity;
    network.max_connections = capacity;
    Ok(())
}

fn aggregate_outbound_queue_bytes(
    pending_bytes: usize,
    incoming_bytes: usize,
) -> Result<usize, String> {
    let Some(total_bytes) = pending_bytes.checked_add(incoming_bytes) else {
        return Err("M3 aggregate Java packet output queue byte count overflowed".into());
    };
    if total_bytes > MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES {
        return Err(format!(
            "M3 aggregate Java packet output queue capacity exceeded queued_bytes={pending_bytes} incoming_bytes={incoming_bytes} max_bytes={MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES}"
        ));
    }
    Ok(total_bytes)
}

#[derive(Component)]
struct M3SessionRoute {
    generation: u64,
}

#[derive(Component)]
struct M3QueuedClient {
    waiting_for_generation: u64,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum ClientAdmission {
    Admit,
    QueueBehind(u64),
    RejectRequiredLimit,
}

fn client_admission(
    active_generation: Option<u64>,
    active_sessions: usize,
    next_generation: u64,
    session_limit: Option<u64>,
    max_active_sessions: usize,
) -> ClientAdmission {
    if session_limit.is_some_and(|limit| next_generation >= limit) {
        ClientAdmission::RejectRequiredLimit
    } else if active_sessions < max_active_sessions {
        ClientAdmission::Admit
    } else if let Some(generation) = active_generation {
        ClientAdmission::QueueBehind(generation)
    } else {
        ClientAdmission::RejectRequiredLimit
    }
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
    inbound_to_java: VecDeque<InboundPacket>,
    outbound_to_rust: VecDeque<PendingJavaPacket>,
    inbound_bytes: usize,
    outbound_pending_bytes: usize,
    inbound_packet_count: u64,
    outbound_packet_count: u64,
    outbound_bytes: u64,
}

struct CompletedSession {
    generation: u64,
    profile: AuthenticatedProfile,
    rust_packets_to_java: u64,
    java_packets_to_rust: u64,
    java_outbound_bytes: u64,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum M3WorldSnapshotExpectation {
    Air,
    GoldBlock,
    Stone,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct M3PlayerActionObservation {
    expected_world_snapshot: Option<M3WorldSnapshotExpectation>,
    allow_startup_java_actions: bool,
    require_live_snapshot_at_shutdown: bool,
    require_world_receipt: bool,
    require_abort_consumption_acknowledgement: bool,
    require_inventory_callback_receipt: bool,
    exact_world_receipt_count: Option<u64>,
    maximum_operation_count: Option<u64>,
}

struct M3PlayerTransportRunConfig {
    network: NetworkSettings,
    failure_injection: FailureInjection,
    session_limit: Option<u64>,
    max_active_sessions: usize,
    runtime_deadline: Option<Duration>,
    pause_packet_drain_after_player_action: bool,
    stop_after_required_sessions: bool,
    expected_playerdata_file_force_failure: bool,
    expected_playerdata_receipt_rejection: bool,
    expected_region_force_failure: bool,
    expected_participant_force_failure: bool,
}

#[derive(Clone, Copy)]
struct ExpectedDurabilityFailureEvidence<'a> {
    player_session_failure: Option<&'a str>,
    expected_player_session_failure: Option<&'a str>,
    ready_reported: bool,
    stop_requested: bool,
    active_session: bool,
    completed_sessions: usize,
    world_snapshot_sequence: u64,
    required_action_receipts: Option<u64>,
    accepted_action_receipts: u64,
    tick_failure_mismatch: bool,
    tick_counts_match: bool,
    acknowledged_ticks: u64,
    minimum_grant_interval_micros: Option<u128>,
}

fn validate_expected_durability_failure(
    evidence: ExpectedDurabilityFailureEvidence<'_>,
) -> Result<(), &'static str> {
    if evidence.player_session_failure != evidence.expected_player_session_failure {
        return Err("Java player session did not report the expected exact durability failure");
    }
    if !evidence.ready_reported || evidence.stop_requested || !evidence.active_session {
        return Err(
            "expected durability failure did not stop an active ready session before a normal stop",
        );
    }
    if evidence.completed_sessions != 0 || evidence.world_snapshot_sequence == 0 {
        return Err("expected durability failure crossed session completion or lacked its exact world snapshot");
    }
    if evidence.required_action_receipts != Some(1) || evidence.accepted_action_receipts != 1 {
        return Err("expected durability failure did not preserve exactly one correlated callback action receipt");
    }
    if evidence.tick_failure_mismatch || !evidence.tick_counts_match {
        return Err(
            "expected durability failure had a mismatched Rust tick-gate fault or grant counts",
        );
    }
    if evidence.acknowledged_ticks < REQUIRED_ACKNOWLEDGED_TICKS
        || evidence
            .minimum_grant_interval_micros
            .is_none_or(|interval| interval < RUST_TICK_INTERVAL.as_micros())
    {
        return Err("expected durability failure did not preserve the bounded Rust tick cadence");
    }
    Ok(())
}

impl M3PlayerActionObservation {
    pub const fn disabled() -> Self {
        Self {
            expected_world_snapshot: None,
            allow_startup_java_actions: false,
            require_live_snapshot_at_shutdown: false,
            require_world_receipt: false,
            require_abort_consumption_acknowledgement: false,
            require_inventory_callback_receipt: false,
            exact_world_receipt_count: None,
            maximum_operation_count: None,
        }
    }

    /// Admits repeated sequential empty-hand Survival Glass-to-Air actions.
    /// Every action still requires its exact durable receipt; there is no
    /// terminal receipt count or lifetime operation total in product admission.
    /// The actual world bound is the existing 512-cell / 45,056-byte checkpoint
    /// limit in `M3WorldAuthorityCheckpoint`; the smoke summary is last-operation only.
    pub const fn repeated_glass_break_receipts() -> Self {
        Self {
            expected_world_snapshot: Some(M3WorldSnapshotExpectation::Air),
            allow_startup_java_actions: true,
            require_live_snapshot_at_shutdown: false,
            require_world_receipt: true,
            require_abort_consumption_acknowledgement: true,
            require_inventory_callback_receipt: false,
            exact_world_receipt_count: None,
            maximum_operation_count: None,
        }
    }

    /// Admits repeated sequential empty-hand Survival Glass-to-Gold actions
    /// through the exact known Fabric AFTER projection. Every action still
    /// requires its durable world receipt; no terminal receipt count is admitted.
    pub const fn repeated_known_fabric_after_receipts() -> Self {
        Self {
            expected_world_snapshot: Some(M3WorldSnapshotExpectation::GoldBlock),
            allow_startup_java_actions: true,
            require_live_snapshot_at_shutdown: false,
            require_world_receipt: true,
            require_abort_consumption_acknowledgement: true,
            require_inventory_callback_receipt: false,
            exact_world_receipt_count: None,
            maximum_operation_count: None,
        }
    }

    pub fn from_snapshot_probe(
        expected_world_snapshot: Option<M3WorldSnapshotExpectation>,
        require_world_receipt: bool,
    ) -> Result<Self, String> {
        if require_world_receipt && expected_world_snapshot.is_none() {
            return Err(
                "M3 player-action world receipts require the live world snapshot probe".into(),
            );
        }
        Ok(Self {
            expected_world_snapshot,
            allow_startup_java_actions: false,
            require_live_snapshot_at_shutdown: expected_world_snapshot.is_some(),
            require_world_receipt,
            require_abort_consumption_acknowledgement: require_world_receipt,
            require_inventory_callback_receipt: false,
            exact_world_receipt_count: None,
            maximum_operation_count: None,
        })
    }

    pub fn with_exact_world_receipt_count(
        expected_world_snapshot: M3WorldSnapshotExpectation,
        exact_world_receipt_count: u64,
    ) -> Result<Self, String> {
        if exact_world_receipt_count == 0 {
            return Err("M3 required player-action receipt count must be positive".into());
        }
        Ok(Self {
            expected_world_snapshot: Some(expected_world_snapshot),
            allow_startup_java_actions: false,
            require_live_snapshot_at_shutdown: true,
            require_world_receipt: true,
            require_abort_consumption_acknowledgement: true,
            require_inventory_callback_receipt: false,
            exact_world_receipt_count: Some(exact_world_receipt_count),
            maximum_operation_count: Some(exact_world_receipt_count),
        })
    }

    pub fn with_exact_inventory_callback_receipt_count(
        expected_world_snapshot: M3WorldSnapshotExpectation,
        exact_world_receipt_count: u64,
    ) -> Result<Self, String> {
        let mut observation = Self::with_exact_world_receipt_count(
            expected_world_snapshot,
            exact_world_receipt_count,
        )?;
        observation.require_inventory_callback_receipt = true;
        Ok(observation)
    }

    pub fn with_maximum_operation_count(
        mut self,
        maximum_operation_count: u64,
    ) -> Result<Self, String> {
        if maximum_operation_count == 0
            || self
                .exact_world_receipt_count
                .is_some_and(|receipt_count| maximum_operation_count < receipt_count)
        {
            return Err(
                "M3 maximum player-action operation count must cover every required world receipt"
                    .into(),
            );
        }
        self.maximum_operation_count = Some(maximum_operation_count);
        Ok(self)
    }

    pub fn with_exact_single_stone_placement_receipt_count(
        exact_world_receipt_count: u64,
    ) -> Result<Self, String> {
        if exact_world_receipt_count == 0 {
            return Err("M3 required player-placement receipt count must be positive".into());
        }
        Ok(Self {
            expected_world_snapshot: Some(M3WorldSnapshotExpectation::Stone),
            allow_startup_java_actions: false,
            require_live_snapshot_at_shutdown: true,
            require_world_receipt: true,
            require_abort_consumption_acknowledgement: true,
            require_inventory_callback_receipt: true,
            exact_world_receipt_count: Some(exact_world_receipt_count),
            maximum_operation_count: Some(exact_world_receipt_count),
        })
    }

    fn expected_world_snapshot(self) -> Option<M3WorldSnapshotExpectation> {
        self.expected_world_snapshot
    }

    fn shutdown_snapshot_requirement_met(self, last_observed_world_snapshot_sequence: u64) -> bool {
        !self.require_live_snapshot_at_shutdown || last_observed_world_snapshot_sequence > 0
    }

    fn requires_world_receipt(self) -> bool {
        self.require_world_receipt
    }

    fn requires_abort_consumption_acknowledgement(self) -> bool {
        self.require_abort_consumption_acknowledgement
    }

    fn exact_world_receipt_count(self) -> Option<u64> {
        self.exact_world_receipt_count
    }

    fn maximum_operation_count(self) -> Option<u64> {
        self.maximum_operation_count
    }

    fn requires_inventory_callback_receipt(self) -> bool {
        self.require_inventory_callback_receipt
    }
}

pub fn world_snapshot_expectation(
    player_action_probe: bool,
    fabric_mod_mutation_probe: bool,
) -> Result<Option<M3WorldSnapshotExpectation>, String> {
    if fabric_mod_mutation_probe && !player_action_probe {
        return Err(
            "Fabric Mod mutation probe requires the Rust player-action world snapshot probe".into(),
        );
    }
    Ok(if player_action_probe {
        Some(if fabric_mod_mutation_probe {
            M3WorldSnapshotExpectation::GoldBlock
        } else {
            M3WorldSnapshotExpectation::Air
        })
    } else {
        None
    })
}

pub fn require_player_action_world_receipt(
    player_action_probe: bool,
    transaction_probe: bool,
) -> Result<bool, String> {
    if transaction_probe && !player_action_probe {
        return Err(
            "M3 player-action transaction receipts require the player-action world probe".into(),
        );
    }
    Ok(transaction_probe)
}

impl M3WorldSnapshotExpectation {
    fn matches(self, block_id: &str, block_state_id: i32) -> bool {
        match self {
            Self::Air => block_id == "minecraft:air" && block_state_id == 0,
            Self::GoldBlock => block_id == "minecraft:gold_block" && block_state_id > 0,
            Self::Stone => block_id == "minecraft:stone" && block_state_id > 0,
        }
    }
}

#[derive(Resource)]
struct M3PlayerTransportState {
    repeat_action_route: Option<Arc<Mutex<M3RepeatActionRoute>>>,
    session_limit: Option<u64>,
    max_active_sessions: usize,
    retain_completed_session_details: bool,
    pause_packet_drain_after_player_action: bool,
    require_player_action_world_receipt: bool,
    require_abort_consumption_acknowledgement: bool,
    // Without Java's durable commit policy no durable receipt is ever produced, so the live
    // world receipt is the action's only commit boundary.
    durable_world_commit: bool,
    packet_drain_paused: bool,
    action_owner_generation: Option<u64>,
    action_owner_awaiting_receipt: bool,
    action_owner_commit_dispatched: bool,
    next_generation: u64,
    active: BTreeMap<u64, ActiveSession>,
    deferred_inbound: BTreeMap<u64, VecDeque<DeferredInboundPacket>>,
    deferred_generation_order: VecDeque<u64>,
    // Rebase only PacketEvents that were already received before a deferred
    // batch was promoted but were collected after the durability gate opened.
    // The clock expires as soon as live ingress reaches replay_origin.
    inbound_replay_clocks: BTreeMap<u64, DeferredPacketReplayClock>,
    /// Sessions whose unmatched or deferred action expired before any world commit. Each is
    /// disconnected on the next transport pass; the Hybrid runtime itself keeps running.
    session_rejections: VecDeque<(u64, &'static str)>,
    completed_sessions: Vec<CompletedSession>,
    completed_session_count: u64,
    player_action_tracker: Option<M3PlayerActionTracker>,
    pending_durable_action_snapshot: Option<M3WorldSnapshot>,
    pending_action_abort_acknowledgement: Option<PendingActionAbortAcknowledgement>,
    inbound_bytes: usize,
    outbound_pending_bytes: usize,
    inbound_packet_count: u64,
    outbound_packet_count: u64,
    outbound_bytes: u64,
    failure: Option<String>,
}

struct InboundPacket {
    generation: u64,
    frame: Vec<u8>,
    not_before: Option<Instant>,
    action_permit: Option<String>,
    action_world_expectation: Option<M3PlayerActionWorldExpectation>,
    abort_acknowledgement: Option<PlayerActionAbortAcknowledgement>,
}

struct ActionDispatch {
    permit: String,
    world_expectation: Option<M3PlayerActionWorldExpectation>,
    abort_acknowledgement: Option<PlayerActionAbortAcknowledgement>,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct PlayerActionAbortAcknowledgement {
    generation: u64,
    operation_sequence: u64,
    idempotency_key: Uuid,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct PendingActionAbortAcknowledgement {
    expected: PlayerActionAbortAcknowledgement,
    deadline: Instant,
    disconnect_close_deadline: Option<Instant>,
}

impl PendingActionAbortAcknowledgement {
    fn effective_deadline(self) -> Instant {
        self.disconnect_close_deadline.unwrap_or(self.deadline)
    }

    fn deadline_failure_reason(self) -> &'static str {
        if self.disconnect_close_deadline.is_some() {
            "Java did not confirm the disconnected generation closed"
        } else {
            "Java did not consume M3 ABORT before the Rust action-owner deadline"
        }
    }
}

struct DeferredInboundPacket {
    generation: u64,
    frame: Vec<u8>,
    received_at: Instant,
    action: Option<DeferredAction>,
}

#[derive(Clone, Copy)]
struct DeferredPacketReplayClock {
    ingress_origin: Instant,
    replay_origin: Instant,
}

impl DeferredPacketReplayClock {
    fn dispatch_at(self, received_at: Instant) -> Instant {
        self.replay_origin + received_at.saturating_duration_since(self.ingress_origin)
    }
}

fn live_packet_replay_timing(
    state: &mut M3PlayerTransportState,
    generation: u64,
    received_at: Instant,
) -> (Instant, Option<Instant>) {
    let Some(clock) = state.inbound_replay_clocks.get(&generation).copied() else {
        return (received_at, None);
    };
    if received_at < clock.replay_origin {
        let replay_at = clock.dispatch_at(received_at);
        (replay_at, Some(replay_at))
    } else {
        // PacketEvent timestamps are ordered per socket. Once the live stream
        // reaches replay_origin, every later event belongs to wall-clock time;
        // applying the old queue-wait offset would push actions into the future.
        state.inbound_replay_clocks.remove(&generation);
        (received_at, None)
    }
}

enum DeferredAction {
    BlockAction(PlayerActionC2s),
    BlockPlacement(PlayerInteractBlockC2s),
}

struct PendingJavaPacket {
    frame: Vec<u8>,
    offset: usize,
    block_update_trace: Option<BlockUpdateTrace>,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct BlockUpdateTrace {
    x: i32,
    y: i32,
    z: i32,
    state_id: usize,
}

impl M3PlayerTransportState {
    fn new(
        session_limit: Option<u64>,
        max_active_sessions: usize,
        pause_packet_drain_after_player_action: bool,
        player_action_tracker: Option<M3PlayerActionTracker>,
        require_player_action_world_receipt: bool,
        require_abort_consumption_acknowledgement: bool,
    ) -> Self {
        Self {
            repeat_action_route: None,
            session_limit,
            max_active_sessions,
            retain_completed_session_details: session_limit.is_some(),
            pause_packet_drain_after_player_action,
            require_player_action_world_receipt,
            require_abort_consumption_acknowledgement,
            durable_world_commit: true,
            packet_drain_paused: false,
            action_owner_generation: None,
            action_owner_awaiting_receipt: false,
            action_owner_commit_dispatched: false,
            next_generation: 0,
            active: BTreeMap::new(),
            deferred_inbound: BTreeMap::new(),
            deferred_generation_order: VecDeque::new(),
            inbound_replay_clocks: BTreeMap::new(),
            session_rejections: VecDeque::new(),
            completed_sessions: Vec::with_capacity(session_limit.map_or(0, |limit| limit as usize)),
            completed_session_count: 0,
            player_action_tracker,
            pending_durable_action_snapshot: None,
            pending_action_abort_acknowledgement: None,
            inbound_bytes: 0,
            outbound_pending_bytes: 0,
            inbound_packet_count: 0,
            outbound_packet_count: 0,
            outbound_bytes: 0,
            failure: None,
        }
    }

    fn disable_rust_player_actions(&mut self) {
        self.player_action_tracker = None;
        self.require_player_action_world_receipt = false;
        self.require_abort_consumption_acknowledgement = false;
    }
}

/// The launched Java runtime's durable-commit policy, as the transport reads it.
trait M3DurableCommitPolicy {
    fn m3_player_action_durable_commit(&self) -> bool;
}

impl M3DurableCommitPolicy for JavaCallbackRuntime {
    fn m3_player_action_durable_commit(&self) -> bool {
        JavaCallbackRuntime::m3_player_action_durable_commit(self)
    }
}

fn adopt_durable_commit_policy(
    state: &mut M3PlayerTransportState,
    java: &impl M3DurableCommitPolicy,
) {
    state.durable_world_commit = java.m3_player_action_durable_commit();
}

/// Runs the Valence authentication/transport profile on the root-owned runtime application.
///
/// This profile intentionally installs only the server, event-loop, and network
/// plugins. `DefaultPlugins` also installs Rust-side gameplay handlers, which
/// must not mutate a second player or world while Java owns M3 gameplay.
pub fn run_on_app(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    failure_injection: FailureInjection,
    required_sessions: u64,
    pause_packet_drain_after_player_action: bool,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_with_max_active_sessions(
        app,
        runtime,
        network,
        failure_injection,
        required_sessions,
        1,
        pause_packet_drain_after_player_action,
        action_observation,
    )
}

/// Runs the embedded Phase 4 player-session profile with an explicit active-session bound.
///
/// The compatibility wrapper [`run_on_app`] retains its original single-active-session policy.
pub fn run_on_app_with_max_active_sessions(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    failure_injection: FailureInjection,
    required_sessions: u64,
    max_active_sessions: usize,
    pause_packet_drain_after_player_action: bool,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection,
            session_limit: Some(required_sessions),
            max_active_sessions,
            runtime_deadline: Some(Duration::from_secs(MAX_RUN_SECONDS)),
            pause_packet_drain_after_player_action,
            stop_after_required_sessions: false,
            expected_playerdata_file_force_failure: false,
            expected_playerdata_receipt_rejection: false,
            expected_region_force_failure: false,
            expected_participant_force_failure: false,
        },
        action_observation,
    )
}

pub fn run_on_app_until_required_sessions_finish(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    required_sessions: u64,
    max_active_sessions: usize,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection: FailureInjection::None,
            session_limit: Some(required_sessions),
            max_active_sessions,
            runtime_deadline: Some(Duration::from_secs(MAX_RUN_SECONDS)),
            pause_packet_drain_after_player_action: false,
            stop_after_required_sessions: true,
            expected_playerdata_file_force_failure: false,
            expected_playerdata_receipt_rejection: false,
            expected_region_force_failure: false,
            expected_participant_force_failure: false,
        },
        action_observation,
    )
}

pub fn run_on_app_until_playerdata_file_force_failure(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection: FailureInjection::None,
            session_limit: Some(1),
            max_active_sessions: 1,
            runtime_deadline: Some(Duration::from_secs(MAX_RUN_SECONDS)),
            pause_packet_drain_after_player_action: false,
            stop_after_required_sessions: true,
            expected_playerdata_file_force_failure: true,
            expected_playerdata_receipt_rejection: false,
            expected_region_force_failure: false,
            expected_participant_force_failure: false,
        },
        action_observation,
    )
}

pub fn run_on_app_until_playerdata_receipt_rejection(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection: FailureInjection::None,
            session_limit: Some(1),
            max_active_sessions: 1,
            runtime_deadline: Some(Duration::from_secs(MAX_RUN_SECONDS)),
            pause_packet_drain_after_player_action: false,
            stop_after_required_sessions: true,
            expected_playerdata_file_force_failure: false,
            expected_playerdata_receipt_rejection: true,
            expected_region_force_failure: false,
            expected_participant_force_failure: false,
        },
        action_observation,
    )
}

pub fn run_on_app_until_region_force_failure(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection: FailureInjection::None,
            session_limit: Some(1),
            max_active_sessions: 1,
            runtime_deadline: Some(Duration::from_secs(MAX_RUN_SECONDS)),
            pause_packet_drain_after_player_action: false,
            stop_after_required_sessions: true,
            expected_playerdata_file_force_failure: false,
            expected_playerdata_receipt_rejection: false,
            expected_region_force_failure: true,
            expected_participant_force_failure: false,
        },
        action_observation,
    )
}

pub fn run_on_app_until_participant_force_failure(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_until_participant_force_failure_with_max_active_sessions(
        app,
        runtime,
        network,
        action_observation,
        1,
    )
}

fn participant_force_failure_session_limit(max_active_sessions: usize) -> Result<u64, String> {
    u64::try_from(max_active_sessions)
        .ok()
        .filter(|sessions| (1..=MAX_REQUIRED_SESSIONS).contains(sessions))
        .ok_or_else(|| {
            format!(
                "M3 participant-force failure session capacity must be between 1 and {MAX_REQUIRED_SESSIONS}"
            )
        })
}

/// Runs the bounded participant-force failure profile with an exact finite
/// session capacity. Multi-session use is reserved for the persistent-server
/// failure probe that verifies queued peers are retired without promotion.
pub fn run_on_app_until_participant_force_failure_with_max_active_sessions(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    action_observation: M3PlayerActionObservation,
    max_active_sessions: usize,
) -> Result<(), String> {
    let session_limit = participant_force_failure_session_limit(max_active_sessions)?;
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection: FailureInjection::None,
            session_limit: Some(session_limit),
            max_active_sessions,
            runtime_deadline: Some(Duration::from_secs(MAX_RUN_SECONDS)),
            pause_packet_drain_after_player_action: false,
            stop_after_required_sessions: true,
            expected_playerdata_file_force_failure: false,
            expected_playerdata_receipt_rejection: false,
            expected_region_force_failure: false,
            expected_participant_force_failure: true,
        },
        action_observation,
    )
}

/// Runs an authenticated M3 transport for the lifetime of the Java server.
///
/// Bounded verification profiles use a finite session count, a 15-minute
/// deadline, and retain each completed session for their final assertions.
/// This runtime entry instead allows reconnects until the server stops, has no
/// smoke deadline, and retains only aggregate session counts. It intentionally
/// installs no `DefaultPlugins` or Pumpkin world; the caller must supply the
/// root application and Java runtime holding the same M3 world-authority lease.
pub fn run_on_app_until_server_stops(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    network: NetworkSettings,
    max_active_sessions: usize,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    run_on_app_profile(
        app,
        runtime,
        M3PlayerTransportRunConfig {
            network,
            failure_injection: FailureInjection::None,
            session_limit: None,
            max_active_sessions,
            runtime_deadline: None,
            pause_packet_drain_after_player_action: false,
            stop_after_required_sessions: false,
            expected_playerdata_file_force_failure: false,
            expected_playerdata_receipt_rejection: false,
            expected_region_force_failure: false,
            expected_participant_force_failure: false,
        },
        action_observation,
    )
}

fn run_on_app_profile(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    config: M3PlayerTransportRunConfig,
    action_observation: M3PlayerActionObservation,
) -> Result<(), String> {
    let M3PlayerTransportRunConfig {
        mut network,
        failure_injection,
        session_limit,
        max_active_sessions,
        runtime_deadline,
        pause_packet_drain_after_player_action,
        stop_after_required_sessions,
        expected_playerdata_file_force_failure,
        expected_playerdata_receipt_rejection,
        expected_region_force_failure,
        expected_participant_force_failure,
    } = config;
    let expected_world_snapshot = action_observation.expected_world_snapshot();
    let require_player_action_world_receipt = action_observation.requires_world_receipt();
    let require_abort_consumption_acknowledgement =
        action_observation.requires_abort_consumption_acknowledgement();
    if require_player_action_world_receipt != require_abort_consumption_acknowledgement {
        return Err(
            "M3 transaction-receipt profiles require the matching Java ABORT-consumption acknowledgement".into(),
        );
    }
    let required_action_receipts = action_observation.exact_world_receipt_count();
    let maximum_action_operations = action_observation.maximum_operation_count();
    let require_inventory_callback_receipt =
        action_observation.requires_inventory_callback_receipt();
    let mut require_world_snapshot = expected_world_snapshot.is_some();
    let player_action_tracker = expected_world_snapshot
        .map(|expected| {
            let (world_id, epoch) = runtime.m3_tick_gate_identity()?;
            let result = match expected {
                M3WorldSnapshotExpectation::Air => M3PlayerActionResult::Air,
                M3WorldSnapshotExpectation::GoldBlock => M3PlayerActionResult::GoldBlock,
                M3WorldSnapshotExpectation::Stone => M3PlayerActionResult::Stone,
            };
            if let Some(maximum_operation_count) = maximum_action_operations {
                if require_inventory_callback_receipt {
                    if result == M3PlayerActionResult::Stone {
                        return M3PlayerActionTracker::new_with_single_stone_placement_receipts(
                            world_id,
                            epoch,
                            maximum_operation_count,
                        );
                    }
                    return M3PlayerActionTracker::new_with_inventory_callback_receipt_limit(
                        world_id,
                        epoch,
                        result,
                        maximum_operation_count,
                    );
                }
                M3PlayerActionTracker::new_with_world_receipt_limit(
                    world_id,
                    epoch,
                    result,
                    require_player_action_world_receipt,
                    maximum_operation_count,
                )
            } else {
                M3PlayerActionTracker::new_with_world_receipt(
                    world_id,
                    epoch,
                    result,
                    require_player_action_world_receipt,
                )
            }
        })
        .transpose()?;
    let network_capacity = session_limit
        .map(|limit| {
            usize::try_from(limit).map_err(|_| {
                "M3 player-session capacity exceeds this platform's limits".to_string()
            })
        })
        .transpose()?
        .unwrap_or(max_active_sessions);
    configure_network_session_capacity(&mut network, network_capacity)?;
    if max_active_sessions == 0
        || max_active_sessions > MAX_REQUIRED_SESSIONS as usize
        || session_limit.is_some_and(|limit| {
            u64::try_from(max_active_sessions).map_or(true, |maximum| maximum > limit)
        })
    {
        return Err(format!(
            "M3 max active player-session count must be between 1 and {MAX_REQUIRED_SESSIONS} and cannot exceed the configured session limit"
        ));
    }
    if failure_injection == FailureInjection::BeforeServerStart {
        println!("RS_FABRIC_M3_PRESTART_FAILURE_INJECTED");
        return Err(
            "injected M3 Rust transport failure before the Fabric server-start callback".into(),
        );
    }
    ensure_transport_profile_can_be_added(app)?;

    let repeat_action_route = action_observation
        .allow_startup_java_actions
        .then(|| runtime.m3_repeat_action_route())
        .transpose()?;
    let requested_address = network.address;
    app.insert_resource(ServerSettings {
        compression_threshold: CompressionThreshold(-1),
        ..ServerSettings::default()
    })
    .insert_resource(network)
    .insert_resource(M3PlayerTransportState::new(
        session_limit,
        max_active_sessions,
        pause_packet_drain_after_player_action,
        player_action_tracker,
        require_player_action_world_receipt,
        require_abort_consumption_acknowledgement,
    ))
    .add_plugins((ServerPlugin, EventLoopPlugin, NetworkPlugin))
    .add_systems(
        PreUpdate,
        (capture_new_clients, cleanup_disconnected_queued_clients)
            .chain()
            .after(SpawnClientsSet),
    )
    .add_systems(EventLoopPostUpdate, collect_player_packets);
    let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
    state.repeat_action_route = repeat_action_route.clone();
    adopt_durable_commit_policy(&mut state, runtime);

    app.finish();
    app.cleanup();
    let network_state = app
        .world()
        .get_resource::<SharedNetworkState>()
        .ok_or("M3 Rust player transport could not initialize Valence networking")?
        .clone();
    // The socket can answer status and queue authenticated clients while the
    // repeat profile waits for Java to reconcile the saved world owner.
    network_state.start_listener();

    let protocol_gate = session_limit
        .and_then(|_| env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE"))
        .map(PathBuf::from);
    let started_at = Instant::now();
    let mut rust_tick_clock = RustTickPermitScheduler::default();
    let mut clock_matched_grants = 0_u64;
    let mut last_grant_at = None;
    let mut minimum_grant_interval: Option<Duration> = None;
    let mut ready_reported = false;
    let mut last_observed_world_snapshot_sequence = 0;
    let mut stop_requested = false;
    let mut stop_requested_at = None;
    let mut stop_callback_completed_at = None;
    let mut startup_action_owner_pending = action_observation.allow_startup_java_actions;
    let mut listening_address = None;

    loop {
        runtime.m3_check_transaction_deadline()?;
        let server_stopped = runtime.phase4_server_stopped();
        // Sample pending finalization before reading the callback failure.
        // Finalization publishes the failure before clearing this pending state.
        let stop_finalization_pending = server_stopped && runtime.phase4_server_stop_pending();
        if (!server_stopped || stop_finalization_pending)
            && runtime
                .m3_server_stop_deadline()
                .is_some_and(|deadline| Instant::now() >= deadline)
        {
            return Err(format!(
                "M3 stop did not finish its Fabric lifecycle within the {}-second deadline",
                crate::m3_receipt_journal::SERVER_STOP_DEADLINE.as_secs()
            ));
        }
        if let Some(failure) = runtime.phase4_failure() {
            if !expected_playerdata_receipt_rejection
                || failure != EXPECTED_PLAYERDATA_READBACK_RECEIPT_CALLBACK_FAILURE
            {
                return Err(format!("M3 Java server callback failed: {failure}"));
            }
        }
        if let Some(failure) = app
            .world_mut()
            .resource_mut::<M3PlayerTransportState>()
            .failure
            .take()
        {
            let generations = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .keys()
                .copied()
                .collect::<Vec<_>>();
            for generation in generations {
                match runtime.m3_close_player_session(generation) {
                    Ok(true) => println!(
                        "RS_FABRIC_M3_RUST_PLAYER_CLOSE_REQUEST_ACCEPTED generation={generation}"
                    ),
                    Ok(false) => {
                        return Err(format!(
                            "{failure}; Java rejected close for failed Rust player-session generation {generation}"
                        ));
                    }
                    Err(close_failure) => {
                        return Err(format!(
                            "{failure}; cannot request Java close for failed Rust player-session generation {generation}: {close_failure}"
                        ));
                    }
                }
            }
            return Err(failure);
        }
        if stop_finalization_pending {
            let completed_at = *stop_callback_completed_at.get_or_insert_with(Instant::now);
            if completed_at.elapsed() >= M3_SERVER_STOP_TIMEOUT
                || runtime_deadline.is_some_and(|deadline| started_at.elapsed() >= deadline)
            {
                return Err(
                    "M3 Java server did not finalize its startup rejection before the deadline"
                        .into(),
                );
            }
            thread::sleep(Duration::from_millis(1));
            continue;
        }
        if server_stopped {
            if session_limit.is_none() {
                close_persistent_sessions_after_java_stop(app, runtime)?;
            }
            // The Java bridge has already asked Minecraft to stop after this
            // failed session. Read its generation-scoped failure once at the
            // terminal boundary instead of polling JNI on every transport loop.
            let active_generation = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .keys()
                .next()
                .copied();
            let player_session_failure = active_generation
                .map(|generation| runtime.m3_player_session_failure(generation))
                .transpose()?
                .flatten();
            if expected_playerdata_file_force_failure
                || expected_playerdata_receipt_rejection
                || expected_region_force_failure
                || expected_participant_force_failure
            {
                let state = app.world().resource::<M3PlayerTransportState>();
                let active = state.active.values().next();
                let active_session = state.active.values().any(|session| {
                    session.java_opened && !session.rust_disconnected && session.generation > 0
                });
                let accepted_action_receipts = state
                    .player_action_tracker
                    .as_ref()
                    .map(M3PlayerActionTracker::accepted_world_receipts)
                    .unwrap_or(0);
                let acknowledged_ticks = runtime.m3_tick_gate_acknowledged_ticks()?;
                let granted_ticks = runtime.m3_tick_gate_granted_ticks()?;
                let minimum_grant_interval_micros =
                    minimum_grant_interval.map(|interval| interval.as_micros());
                let tick_failure = runtime.m3_tick_gate_failure()?;
                let tick_failure_mismatch = if expected_playerdata_receipt_rejection {
                    tick_failure
                        != Some(
                            crate::tick_authority::TickGateFault::InvalidPlayerDataReadbackReceipt,
                        )
                } else {
                    tick_failure.is_some()
                };
                let expected_player_session_failure =
                    if expected_region_force_failure || expected_participant_force_failure {
                        None
                    } else if expected_playerdata_receipt_rejection {
                        Some(EXPECTED_PLAYERDATA_READBACK_RECEIPT_REJECTION)
                    } else {
                        Some(EXPECTED_PLAYERDATA_FILE_FORCE_FAILURE)
                    };
                if let Err(reason) =
                    validate_expected_durability_failure(ExpectedDurabilityFailureEvidence {
                        player_session_failure: player_session_failure.as_deref(),
                        expected_player_session_failure,
                        ready_reported,
                        stop_requested,
                        active_session,
                        completed_sessions: state.completed_sessions.len(),
                        world_snapshot_sequence: last_observed_world_snapshot_sequence,
                        required_action_receipts,
                        accepted_action_receipts,
                        tick_failure_mismatch,
                        tick_counts_match: player_session_tick_counts_match(
                            rust_tick_clock.issued_opportunities(),
                            clock_matched_grants,
                            granted_ticks,
                            acknowledged_ticks,
                        ),
                        acknowledged_ticks,
                        minimum_grant_interval_micros,
                    })
                {
                    return Err(format!(
                        "M3 expected durability failure did not stop at its exact expected session boundary: {reason}; player_session_failure={player_session_failure:?} ready={ready_reported} stop_requested={stop_requested} active_session={} completed_sessions={} world_snapshot_sequence={last_observed_world_snapshot_sequence} accepted_action_receipts={accepted_action_receipts} required_action_receipts={required_action_receipts:?} grants={granted_ticks} acknowledgements={acknowledged_ticks} minimum_grant_interval_micros={minimum_grant_interval_micros:?} tick_failure={tick_failure:?}",
                        active.is_some(),
                        state.completed_sessions.len(),
                    ));
                }
                let marker = if expected_region_force_failure {
                    "RS_FABRIC_M3_REGION_FORCE_FAILURE_EXPECTED"
                } else if expected_participant_force_failure {
                    "RS_FABRIC_M3_PARTICIPANT_FORCE_FAILURE_EXPECTED"
                } else if expected_playerdata_receipt_rejection {
                    "RS_FABRIC_M3_PLAYERDATA_RECEIPT_REJECTION_EXPECTED"
                } else {
                    "RS_FABRIC_M3_PLAYERDATA_FILE_FORCE_FAILURE_EXPECTED"
                };
                println!(
                    "{marker} generation={} world_snapshot_sequence={} accepted_action_receipts={} rust_grants={} java_acks={} durable_receipt=false packet_gate_released=false",
                    active.expect("validated active failed player session").generation,
                    last_observed_world_snapshot_sequence,
                    accepted_action_receipts,
                    granted_ticks,
                    acknowledged_ticks,
                );
                if expected_region_force_failure || expected_participant_force_failure {
                    close_persistent_sessions_after_java_stop(app, runtime)?;
                }
                return Ok(());
            }
            if let Some(failure) = player_session_failure {
                return Err(format!("M3 Java player session failed: {failure}"));
            }
            break;
        }
        if runtime_deadline.is_some_and(|deadline| started_at.elapsed() > deadline) {
            return Err(format!(
                "M3 Rust player transport exceeded {} seconds: server_started={} server_stopped={} acknowledged_ticks={} active_session={}",
                runtime_deadline.expect("the checked deadline is present").as_secs(),
                runtime.phase4_server_started(),
                runtime.phase4_server_stopped(),
                runtime.m3_tick_gate_acknowledged_ticks()?,
                !app.world().resource::<M3PlayerTransportState>().active.is_empty(),
            ));
        }

        let bind_address = if let Some(address) = listening_address {
            address
        } else {
            let Some(result) = network_state.listener_bind_result() else {
                thread::sleep(Duration::from_millis(1));
                continue;
            };
            let address = *result.as_ref().map_err(|error| {
                format!("M3 Rust player transport could not listen on {requested_address}: {error}")
            })?;
            println!(
                "RS_FABRIC_M3_RUST_TRANSPORT_LISTENING address={address} protocol=763 authentication=valence active_java_player_limit={max_active_sessions} authenticated_client_limit={network_capacity} session_limit={} inbound_queue_max_frames={MAX_SESSION_QUEUE_FRAMES} inbound_queue_max_bytes={MAX_SESSION_QUEUE_BYTES} queue_probe_book_update_packet_id={} compression=disabled",
                session_limit.map_or_else(|| "unbounded".to_owned(), |limit| limit.to_string()),
                BookUpdateC2s::ID,
            );
            listening_address = Some(address);
            address
        };

        if runtime.phase4_server_started() {
            let has_pending_request = runtime.m3_tick_gate_has_pending_request()?;
            if has_pending_request {
                if startup_action_owner_pending {
                    // Java has reconciled the saved owner before requesting its first tick.
                    // Resolve the action route before admitting any client into the world.
                    startup_action_owner_pending = false;
                    if runtime.m3_startup_java_owned_world_baseline()? {
                        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                        state.disable_rust_player_actions();
                        require_world_snapshot = false;
                        println!(
                            "RS_FABRIC_M3_RUST_PLAYER_ACTION_STARTUP_ROUTE owner=java rust_permits=false"
                        );
                    } else {
                        println!(
                            "RS_FABRIC_M3_RUST_PLAYER_ACTION_STARTUP_ROUTE owner=rust rust_permits=true"
                        );
                    }
                }
                if let Some(opportunity) = rust_tick_clock.poll(started_at.elapsed()) {
                    if runtime.m3_tick_gate_service_pending()? {
                        let granted_at = Instant::now();
                        if !rust_tick_clock.record_granted_opportunity(
                            opportunity,
                            granted_at.duration_since(started_at),
                        ) {
                            return Err(format!(
                                "Rust tick-clock rejected completed opportunity {opportunity}"
                            ));
                        }
                        clock_matched_grants = clock_matched_grants.saturating_add(1);
                        if let Some(previous_grant) = last_grant_at {
                            let interval = granted_at.duration_since(previous_grant);
                            minimum_grant_interval = Some(
                                minimum_grant_interval
                                    .map_or(interval, |minimum: Duration| minimum.min(interval)),
                            );
                        }
                        last_grant_at = Some(granted_at);
                    } else if !runtime.phase4_server_stop_pending() {
                        return Err(
                            "Rust tick-clock opportunity lost its pending Java request before grant"
                                .into(),
                        );
                    }
                }
            }
        }

        if startup_action_owner_pending {
            thread::sleep(Duration::from_millis(1));
            continue;
        }
        app.update();

        if require_world_snapshot
            && repeat_action_route.as_ref().is_some_and(|route| {
                *route
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    == M3RepeatActionRoute::Java
            })
        {
            app.world_mut()
                .resource_mut::<M3PlayerTransportState>()
                .disable_rust_player_actions();
            require_world_snapshot = false;
            println!("RS_FABRIC_M3_RUST_PLAYER_ACTION_LIVE_ROUTE owner=java rust_permits=false");
        }

        let (world_snapshot, action_deadline_failure) = poll_world_snapshot_before_action_deadline(
            require_world_snapshot,
            last_observed_world_snapshot_sequence,
            || runtime.m3_last_world_snapshot(),
            || {
                let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                if let Some(generation) = state
                    .player_action_tracker
                    .as_mut()
                    .and_then(|tracker| tracker.expire_pending_start(Instant::now()))
                {
                    // An unmatched START never reached a world commit. Reject only its session.
                    state
                        .session_rejections
                        .push_back((generation, "unmatched-start-expired"));
                    return None;
                }
                state
                    .player_action_tracker
                    .as_mut()
                    .and_then(|tracker| tracker.check_deadline(Instant::now()).err())
            },
        )?;
        if let Some(error) = action_deadline_failure {
            let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
            state.failure = Some(error);
            clear_inbound_queues(&mut state);
        }

        if require_world_snapshot {
            if let Some(snapshot) = world_snapshot {
                if snapshot.sequence() > last_observed_world_snapshot_sequence {
                    let active = app
                        .world()
                        .resource::<M3PlayerTransportState>()
                        .active
                        .get(&snapshot.session_generation())
                        .ok_or_else(|| {
                            "M3 world snapshot arrived without an active Rust player session"
                                .to_string()
                        })?;
                    let java_fallback_receipt =
                        snapshot.player_action_receipt().is_some_and(|receipt| {
                            expected_world_snapshot == Some(M3WorldSnapshotExpectation::Air)
                                && receipt.is_block_break_java_fallback()
                        });
                    if snapshot.session_generation() != active.generation
                        || snapshot.player_uuid() != active.profile.uuid
                        || !is_supported_m3_dimension(snapshot.dimension())
                        || !(expected_world_snapshot.is_some_and(|expected| {
                            expected.matches(snapshot.block_id(), snapshot.block_state_id())
                        }) || java_fallback_receipt)
                    {
                        return Err(format!(
                            "M3 live world snapshot does not match its Rust player session or expected Java world state: snapshot={snapshot:?} expected={expected_world_snapshot:?} generation={} player_uuid={}",
                            active.generation,
                            active.profile.uuid,
                        ));
                    }
                    {
                        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                        confirm_player_action_world_snapshot(&mut state, &snapshot).map_err(
                            |error| {
                                format!(
                                    "M3 Rust rejected the player-action world receipt: {error}; snapshot={snapshot:?}"
                                )
                            },
                        )?
                    };
                    last_observed_world_snapshot_sequence = snapshot.sequence();
                    println!(
                        "RS_FABRIC_M3_RUST_WORLD_SNAPSHOT_ACCEPTED world_id={} epoch={} idempotency_key={} sequence={} generation={} player_uuid={} dimension={} position={},{},{} block={} state_id={} action_receipt={} inventory_callback_receipt={}",
                        snapshot.world_id(),
                        snapshot.epoch(),
                        snapshot.idempotency_key(),
                        snapshot.sequence(),
                        snapshot.session_generation(),
                        snapshot.player_uuid(),
                        snapshot.dimension(),
                        snapshot.position().0,
                        snapshot.position().1,
                        snapshot.position().2,
                        snapshot.block_id(),
                        snapshot.block_state_id(),
                        snapshot.player_action_receipt().map_or_else(
                            || "none".to_string(),
                            |receipt| format!(
                                "v{}:{}:{}:{}:{}:{}:{}",
                                receipt.version(),
                                receipt.operation_sequence(),
                                receipt.idempotency_key(),
                                receipt.start_packet_sequence(),
                                receipt.completion_packet_sequence(),
                                receipt.before_block_id(),
                                receipt.before_block_state_id(),
                            ),
                        ),
                        snapshot
                            .player_action_receipt()
                            .and_then(|receipt| receipt.inventory_callback_receipt())
                            .map_or_else(
                                || "none".to_string(),
                                |receipt| {
                                    format!(
                                        "v{}:{}:{}:{}:{}:{}:{}:{}",
                                        receipt.version(),
                                        receipt.callback_id(),
                                        receipt.domain_id(),
                                        receipt.slot(),
                                        receipt.before_item_id(),
                                        receipt.before_count(),
                                        receipt.after_item_id(),
                                        receipt.after_count(),
                                    )
                                },
                            ),
                    );
                }
            }
        }

        let has_pending_durable_action = app
            .world()
            .resource::<M3PlayerTransportState>()
            .pending_durable_action_snapshot
            .is_some();
        if has_pending_durable_action {
            if let Some(receipt) = runtime.m3_last_durable_world_commit_receipt()? {
                let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                confirm_player_action_durable_world_receipt(&mut state, &receipt)?;
            }
        }

        open_java_session_if_needed(app, runtime)?;
        // Apply per-session rejections before the disconnect sweep. A rejected client is removed
        // here, so handle_rust_disconnect marks it disconnected and its queued frames are dropped
        // before transfer_rust_packets_to_java can forward any of them, including a promoted START.
        drain_session_rejections(app)?;
        // Observe a removed Valence Client before transferring either
        // direction. Closing the generation clears its Java mailbox queues;
        // attempting to flush already queued Java frames into the removed
        // Client first turns an orderly disconnect into a transport failure.
        handle_rust_disconnect(app, runtime)?;
        let pending_abort_acknowledgement = app
            .world()
            .resource::<M3PlayerTransportState>()
            .pending_action_abort_acknowledgement;
        if let Some(pending) = pending_abort_acknowledgement {
            if let Some((generation, operation_sequence, idempotency_key)) =
                runtime.m3_poll_player_action_abort_acknowledgement()?
            {
                let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                confirm_action_abort_consumed(
                    &mut state,
                    PlayerActionAbortAcknowledgement {
                        generation,
                        operation_sequence,
                        idempotency_key,
                    },
                )?;
            } else {
                if Instant::now() >= pending.effective_deadline() {
                    return Err(format!(
                        "{}: generation={} operation_sequence={}",
                        pending.deadline_failure_reason(),
                        pending.expected.generation,
                        pending.expected.operation_sequence,
                    ));
                }
            }
        }
        let transferring = repeat_action_route.as_ref().is_some_and(|route| {
            *route
                .lock()
                .unwrap_or_else(std::sync::PoisonError::into_inner)
                == M3RepeatActionRoute::TransferringToJava
        });
        if !transferring {
            transfer_rust_packets_to_java(app, runtime)?;
        }
        transfer_java_packets_to_rust(app, runtime)?;
        retire_closed_session(app, runtime, false)?;
        if let Some(route) = &repeat_action_route {
            if app
                .world()
                .resource::<M3PlayerTransportState>()
                .action_owner_generation
                .is_none()
            {
                route
                    .lock()
                    .unwrap_or_else(std::sync::PoisonError::into_inner)
                    .release_rust_action();
            }
        }

        let acknowledged = runtime.m3_tick_gate_acknowledged_ticks()?;
        if matches!(failure_injection, FailureInjection::AfterAcknowledgements(threshold) if acknowledged >= threshold)
        {
            if let Some(active) = app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .values()
                .filter(|active| active.java_opened && !active.rust_disconnected)
                .next()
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
            let granted_ticks = runtime.m3_tick_gate_granted_ticks()?;
            println!(
                "RS_FABRIC_M3_RUST_TRANSPORT_READY rust_clock_opportunities={} clock_matched_grants={clock_matched_grants} rust_grants={granted_ticks} java_acks={acknowledged} address={bind_address}",
                rust_tick_clock.issued_opportunities(),
            );
            ready_reported = true;
        }

        if stop_after_required_sessions
            && ready_reported
            && !stop_requested
            && session_limit.is_some_and(|limit| {
                app.world()
                    .resource::<M3PlayerTransportState>()
                    .completed_session_count
                    == limit
            })
            && app
                .world()
                .resource::<M3PlayerTransportState>()
                .active
                .is_empty()
        {
            let required_sessions = session_limit.expect("finite profile has a session limit");
            runtime.request_fabric_server_stop()?;
            stop_requested = true;
            stop_requested_at = Some(Instant::now());
            println!(
                "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED sessions={required_sessions} required_sessions={required_sessions} acknowledged_ticks={acknowledged} completion=runtime-profile"
            );
        }

        if let Some(required_sessions) = session_limit.filter(|_| {
            !stop_after_required_sessions
                && ready_reported
                && protocol_gate.as_ref().is_some_and(|path| path.is_file())
                && !stop_requested
        }) {
            if stop_requested_at.is_none() {
                stop_requested_at = Some(Instant::now());
            }
            let (completed_sessions, active_generations) = {
                let state = app.world().resource::<M3PlayerTransportState>();
                (
                    state.completed_session_count,
                    state.active.keys().copied().collect::<Vec<_>>(),
                )
            };
            if completed_sessions == required_sessions && active_generations.is_empty() {
                runtime.request_fabric_server_stop()?;
                stop_requested = true;
                stop_requested_at = Some(Instant::now());
                println!(
                    "RS_FABRIC_M3_RUST_PLAYER_STOP_REQUESTED sessions={completed_sessions} required_sessions={required_sessions} acknowledged_ticks={acknowledged}"
                );
            } else if stop_requested_at
                .is_some_and(|started| started.elapsed() > Duration::from_secs(10))
            {
                return Err(format!(
                    "M3 protocol gate released before the required Rust player sessions closed: completed_sessions={completed_sessions} required_sessions={required_sessions} active_generations={active_generations:?}"
                ));
            }
        }

        if stop_requested
            && stop_requested_at.is_some_and(|started| started.elapsed() > M3_SERVER_STOP_TIMEOUT)
        {
            return Err(format!(
                "M3 Fabric server did not stop within {} seconds after the Rust player session closed",
                M3_SERVER_STOP_TIMEOUT.as_secs()
            ));
        }
        thread::sleep(Duration::from_millis(1));
    }

    let state = app.world().resource::<M3PlayerTransportState>();
    let failure = runtime.m3_tick_gate_failure()?;
    let granted_ticks = runtime.m3_tick_gate_granted_ticks()?;
    let acknowledged_ticks = runtime.m3_tick_gate_acknowledged_ticks()?;
    let minimum_grant_interval_micros = minimum_grant_interval.map(|interval| interval.as_micros());
    let accepted_action_receipts = state
        .player_action_tracker
        .as_ref()
        .map(M3PlayerActionTracker::accepted_world_receipts)
        .unwrap_or(0);
    let action_receipt_count_matches =
        required_action_receipts.is_none_or(|required| accepted_action_receipts == required);
    let expected_stop_boundary = if session_limit.is_some() {
        stop_requested
    } else {
        runtime.phase4_server_stopped()
            && state.action_owner_generation.is_none()
            && state.pending_durable_action_snapshot.is_none()
            && state.pending_action_abort_acknowledgement.is_none()
    };
    let session_count_matches =
        session_limit.is_none_or(|limit| state.completed_session_count == limit);
    if !expected_stop_boundary
        || !state.active.is_empty()
        || !session_count_matches
        || failure.is_some()
        || !player_session_tick_counts_match(
            rust_tick_clock.issued_opportunities(),
            clock_matched_grants,
            granted_ticks,
            acknowledged_ticks,
        )
        || !tick_window_valid_for_profile(
            session_limit.is_some(),
            ready_reported,
            acknowledged_ticks,
            minimum_grant_interval_micros,
        )
        || !action_observation
            .shutdown_snapshot_requirement_met(last_observed_world_snapshot_sequence)
        || !action_receipt_count_matches
    {
        return Err(format!(
            "M3 Rust player sessions ended outside the accepted boundary: ready={ready_reported} stop_requested={stop_requested} active_session={} completed_sessions={} session_limit={} clock_opportunities={} clock_matched_grants={clock_matched_grants} grants={granted_ticks} acknowledgements={acknowledged_ticks} minimum_grant_interval_micros={minimum_grant_interval_micros:?} required_interval_micros={} world_snapshot_sequence={last_observed_world_snapshot_sequence} action_owner_generation={:?} accepted_action_receipts={accepted_action_receipts} required_action_receipts={required_action_receipts:?} tick_failure={failure:?}",
            !state.active.is_empty(),
            state.completed_session_count,
            session_limit.map_or_else(|| "unbounded".to_owned(), |limit| limit.to_string()),
            rust_tick_clock.issued_opportunities(),
            RUST_TICK_INTERVAL.as_micros(),
            state.action_owner_generation,
        ));
    }
    if session_limit.is_some() && state.completed_session_count == 0 {
        return Err(
            "M3 Fabric server stopped before any authenticated Rust player session completed"
                .into(),
        );
    }
    let minimum_grant_interval = minimum_grant_interval_micros.map_or_else(
        || "not-observed".to_string(),
        |interval| interval.to_string(),
    );
    println!(
        "RS_FABRIC_M3_TICK_GATE_COMPLETE mode=m3-rust-player-session rust_grants={granted_ticks} java_acks={acknowledged_ticks} failure=None rust_clock_opportunities={} clock_matched_grants={clock_matched_grants} minimum_grant_interval_micros={minimum_grant_interval} target_interval_micros={} driver=rust-tick-permit-scheduler",
        rust_tick_clock.issued_opportunities(),
        RUST_TICK_INTERVAL.as_micros(),
    );
    if let Some(required) = required_action_receipts {
        println!(
            "RS_FABRIC_M3_PLAYER_ACTION_RECEIPTS_ACCEPTED count={accepted_action_receipts} required={required}"
        );
    }
    for session in &state.completed_sessions {
        println!(
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_COMPLETE generation={} uuid={} username={} rust_packets_to_java={} java_packets_to_rust={} java_outbound_bytes={} rust_disconnect=true java_close=true",
            session.generation,
            session.profile.uuid,
            session.profile.username,
            session.rust_packets_to_java,
            session.java_packets_to_rust,
            session.java_outbound_bytes,
        );
    }
    let generations = state
        .completed_sessions
        .iter()
        .map(|session| session.generation.to_string())
        .collect::<Vec<_>>()
        .join(",");
    println!(
        "RS_FABRIC_M3_RUST_PLAYER_SESSIONS_COMPLETE sessions={} session_limit={} generations={generations} rust_grants={} java_acks={} failure=None",
        state.completed_session_count,
        session_limit.map_or_else(|| "unbounded".to_owned(), |limit| limit.to_string()),
        runtime.m3_tick_gate_granted_ticks()?,
        runtime.m3_tick_gate_acknowledged_ticks()?,
    );
    Ok(())
}

fn ensure_transport_profile_can_be_added(app: &App) -> Result<(), String> {
    if app.is_plugin_added::<ServerPlugin>()
        || app.is_plugin_added::<EventLoopPlugin>()
        || app.is_plugin_added::<NetworkPlugin>()
    {
        return Err(
            "M3 player transport requires the root runtime's empty transport-profile app; a Valence server or DefaultPlugins profile is already installed".into(),
        );
    }
    Ok(())
}

/// The one Java failure a run's clean stop may carry, or `None` when no recorded failure is legitimate.
///
/// The transport loop already turns any recorded failure into an error, except the receipt-rejection profile's
/// exact sentence. The stop attestation therefore accepts nothing else: a failure seen there after the loop
/// returned is a late refusal, and it must fail the run for every runner.
pub fn accepted_stop_failure(runner: crate::m3_scenario::Runner) -> Option<&'static str> {
    use crate::m3_scenario::Runner;
    match runner {
        Runner::PlayerDataReceiptRejection => {
            Some(EXPECTED_PLAYERDATA_READBACK_RECEIPT_CALLBACK_FAILURE)
        }
        Runner::RequiredSessions { .. }
        | Runner::PlayerDataFileForceFailure
        | Runner::ParticipantForceFailure
        | Runner::RegionForceFailure => None,
    }
}

#[cfg(test)]
mod accepted_stop_failure_tests {
    use super::{accepted_stop_failure, EXPECTED_PLAYERDATA_READBACK_RECEIPT_CALLBACK_FAILURE};
    use crate::m3_scenario::Runner;

    #[test]
    fn each_runner_accepts_exactly_its_own_stop_failure() {
        let cases = [
            (
                Runner::RequiredSessions {
                    required: 1,
                    max_active: 1,
                },
                None,
            ),
            (Runner::PlayerDataFileForceFailure, None),
            (
                Runner::PlayerDataReceiptRejection,
                Some(EXPECTED_PLAYERDATA_READBACK_RECEIPT_CALLBACK_FAILURE),
            ),
            (Runner::ParticipantForceFailure, None),
            (Runner::RegionForceFailure, None),
        ];
        for (runner, accepted) in cases {
            assert_eq!(accepted_stop_failure(runner), accepted, "{runner:?}");
        }
    }
}

#[cfg(test)]
mod expected_playerdata_failure_tests {
    use super::{
        validate_expected_durability_failure, ExpectedDurabilityFailureEvidence,
        EXPECTED_PLAYERDATA_FILE_FORCE_FAILURE, EXPECTED_PLAYERDATA_READBACK_RECEIPT_REJECTION,
    };

    fn valid_evidence() -> ExpectedDurabilityFailureEvidence<'static> {
        ExpectedDurabilityFailureEvidence {
            player_session_failure: Some(EXPECTED_PLAYERDATA_FILE_FORCE_FAILURE),
            expected_player_session_failure: Some(EXPECTED_PLAYERDATA_FILE_FORCE_FAILURE),
            ready_reported: true,
            stop_requested: false,
            active_session: true,
            completed_sessions: 0,
            world_snapshot_sequence: 374,
            required_action_receipts: Some(1),
            accepted_action_receipts: 1,
            tick_failure_mismatch: false,
            tick_counts_match: true,
            acknowledged_ticks: 80,
            minimum_grant_interval_micros: Some(50_010),
        }
    }

    #[test]
    fn only_the_exact_playerdata_force_failure_can_finish_the_fault_profile() {
        assert!(validate_expected_durability_failure(valid_evidence()).is_ok());
    }

    #[test]
    fn only_the_exact_playerdata_receipt_rejection_can_finish_its_fault_profile() {
        let mut evidence = valid_evidence();
        evidence.player_session_failure = Some(EXPECTED_PLAYERDATA_READBACK_RECEIPT_REJECTION);
        evidence.expected_player_session_failure =
            Some(EXPECTED_PLAYERDATA_READBACK_RECEIPT_REJECTION);
        assert!(validate_expected_durability_failure(evidence).is_ok());

        let mut wrong_failure = valid_evidence();
        wrong_failure.expected_player_session_failure =
            Some(EXPECTED_PLAYERDATA_READBACK_RECEIPT_REJECTION);
        assert!(validate_expected_durability_failure(wrong_failure).is_err());
    }

    #[test]
    fn exact_region_force_failure_stops_without_a_player_session_error() {
        let mut evidence = valid_evidence();
        evidence.player_session_failure = None;
        evidence.expected_player_session_failure = None;
        assert!(validate_expected_durability_failure(evidence).is_ok());

        let mut unexpected_session_error = evidence;
        unexpected_session_error.player_session_failure = Some("unrelated server failure");
        assert!(validate_expected_durability_failure(unexpected_session_error).is_err());
    }

    #[test]
    fn exact_participant_force_failure_stops_without_a_player_session_error() {
        let mut evidence = valid_evidence();
        evidence.player_session_failure = None;
        evidence.expected_player_session_failure = None;
        assert!(validate_expected_durability_failure(evidence).is_ok());

        let mut unexpected_session_error = evidence;
        unexpected_session_error.player_session_failure = Some("unrelated server failure");
        assert!(validate_expected_durability_failure(unexpected_session_error).is_err());
    }

    #[test]
    fn unexpected_or_incomplete_failure_evidence_stays_a_runtime_error() {
        let mut mismatched = valid_evidence();
        mismatched.player_session_failure = Some("java.io.IOException: another failure");
        assert!(validate_expected_durability_failure(mismatched).is_err());

        let mut early_stop = valid_evidence();
        early_stop.ready_reported = false;
        assert!(validate_expected_durability_failure(early_stop).is_err());

        let mut normal_stop = valid_evidence();
        normal_stop.stop_requested = true;
        assert!(validate_expected_durability_failure(normal_stop).is_err());

        let mut completed_session = valid_evidence();
        completed_session.completed_sessions = 1;
        assert!(validate_expected_durability_failure(completed_session).is_err());

        let mut missing_snapshot = valid_evidence();
        missing_snapshot.world_snapshot_sequence = 0;
        assert!(validate_expected_durability_failure(missing_snapshot).is_err());

        let mut wrong_receipt_count = valid_evidence();
        wrong_receipt_count.accepted_action_receipts = 0;
        assert!(validate_expected_durability_failure(wrong_receipt_count).is_err());

        let mut tick_failure = valid_evidence();
        tick_failure.tick_failure_mismatch = true;
        assert!(validate_expected_durability_failure(tick_failure).is_err());

        let mut incomplete_tick_window = valid_evidence();
        incomplete_tick_window.acknowledged_ticks = 39;
        assert!(validate_expected_durability_failure(incomplete_tick_window).is_err());

        let mut short_interval = valid_evidence();
        short_interval.minimum_grant_interval_micros = Some(49_999);
        assert!(validate_expected_durability_failure(short_interval).is_err());
    }
}

#[cfg(test)]
mod long_running_session_tests {
    use super::{
        client_admission, record_completed_session, tick_window_valid_for_profile,
        AuthenticatedProfile, ClientAdmission, CompletedSession, M3PlayerTransportState,
    };
    use std::net::{IpAddr, Ipv4Addr};
    use uuid::Uuid;

    fn completed_session(generation: u64) -> CompletedSession {
        CompletedSession {
            generation,
            profile: AuthenticatedProfile {
                uuid: Uuid::from_u128(u128::from(generation) + 1),
                username: format!("player-{generation}"),
                properties: Vec::new(),
                remote_address: IpAddr::V4(Ipv4Addr::LOCALHOST),
            },
            rust_packets_to_java: 2,
            java_packets_to_rust: 3,
            java_outbound_bytes: 64,
        }
    }

    #[test]
    fn persistent_admission_allows_reconnects_but_keeps_the_active_session_bound() {
        assert_eq!(
            client_admission(None, 0, 10_000, None, 1),
            ClientAdmission::Admit
        );
        assert_eq!(
            client_admission(Some(10_000), 1, 10_001, None, 1),
            ClientAdmission::QueueBehind(10_000)
        );
    }

    #[test]
    fn persistent_profile_counts_completed_sessions_without_retaining_history() {
        let mut state = M3PlayerTransportState::new(None, 1, false, None, false, false);
        for generation in 1..=10_000 {
            record_completed_session(&mut state, completed_session(generation)).unwrap();
        }
        assert_eq!(state.completed_session_count, 10_000);
        assert!(state.completed_sessions.is_empty());
    }

    #[test]
    fn bounded_profiles_retain_session_details_for_exact_end_assertions() {
        let mut state = M3PlayerTransportState::new(Some(2), 1, false, None, false, false);
        record_completed_session(&mut state, completed_session(1)).unwrap();
        record_completed_session(&mut state, completed_session(2)).unwrap();
        assert_eq!(state.completed_session_count, 2);
        assert_eq!(
            state
                .completed_sessions
                .iter()
                .map(|session| session.generation)
                .collect::<Vec<_>>(),
            [1, 2]
        );
    }

    #[test]
    fn persistent_runtime_can_stop_cleanly_before_the_smoke_readiness_window() {
        assert!(tick_window_valid_for_profile(false, false, 0, None));
        assert!(tick_window_valid_for_profile(false, false, 1, None));
    }

    #[test]
    fn persistent_runtime_rejects_only_an_observed_tick_interval_below_target() {
        assert!(tick_window_valid_for_profile(false, false, 1, Some(50_000)));
        assert!(!tick_window_valid_for_profile(
            false,
            false,
            2,
            Some(49_999)
        ));
    }

    #[test]
    fn bounded_verification_profiles_keep_the_full_readiness_window() {
        assert!(tick_window_valid_for_profile(true, true, 40, Some(50_000)));
        assert!(!tick_window_valid_for_profile(
            true,
            false,
            40,
            Some(50_000)
        ));
        assert!(!tick_window_valid_for_profile(true, true, 39, Some(50_000)));
        assert!(!tick_window_valid_for_profile(true, true, 40, None));
    }
}

#[cfg(test)]
mod failure_injection_tests {
    use super::{
        aggregate_outbound_queue_bytes, client_admission, configure_network_session_capacity,
        ensure_transport_profile_can_be_added, parse_failure_injection, ClientAdmission,
        FailureInjection, MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES, MAX_REQUIRED_SESSIONS,
    };
    use bevy_app::App;
    use valence::{network::NetworkSettings, ServerPlugin};

    #[test]
    fn transport_profile_rejects_an_app_with_an_existing_valence_server() {
        let empty = App::new();
        assert!(ensure_transport_profile_can_be_added(&empty).is_ok());

        let mut app_with_valence_server = App::new();
        app_with_valence_server.add_plugins(ServerPlugin);
        assert!(ensure_transport_profile_can_be_added(&app_with_valence_server).is_err());
    }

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

    #[test]
    fn distinct_clients_can_be_admitted_concurrently_within_the_required_limit() {
        assert_eq!(
            client_admission(None, 0, 0, Some(2), 2),
            ClientAdmission::Admit
        );
        assert_eq!(
            client_admission(Some(1), 1, 1, Some(2), 2),
            ClientAdmission::Admit
        );
        assert_eq!(
            client_admission(Some(1), 2, 2, Some(2), 2),
            ClientAdmission::RejectRequiredLimit
        );
        assert_eq!(
            client_admission(None, 0, 2, Some(2), 2),
            ClientAdmission::RejectRequiredLimit
        );
    }

    #[test]
    fn sequential_reconnect_profile_queues_until_the_previous_generation_retires() {
        assert_eq!(
            client_admission(None, 0, 0, Some(2), 1),
            ClientAdmission::Admit
        );
        assert_eq!(
            client_admission(Some(1), 1, 1, Some(2), 1),
            ClientAdmission::QueueBehind(1)
        );
        assert_eq!(
            client_admission(None, 0, 1, Some(2), 1),
            ClientAdmission::Admit,
            "the reconnect is admitted after the previous generation retires"
        );
        assert_eq!(
            client_admission(Some(2), 1, 2, Some(2), 1),
            ClientAdmission::RejectRequiredLimit
        );
    }

    #[test]
    fn network_admits_only_the_bounded_number_of_required_concurrent_clients() {
        let mut network = NetworkSettings::default();
        configure_network_session_capacity(&mut network, 2).unwrap();
        assert_eq!(network.max_players, 2);
        assert_eq!(network.max_connections, 2);

        assert!(configure_network_session_capacity(&mut network, 0).is_err());
        assert!(configure_network_session_capacity(
            &mut network,
            MAX_REQUIRED_SESSIONS as usize + 1
        )
        .is_err());
    }

    #[test]
    fn aggregate_java_output_queue_is_bounded_across_sessions() {
        assert_eq!(
            aggregate_outbound_queue_bytes(0, MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES).unwrap(),
            MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES
        );
        assert_eq!(
            aggregate_outbound_queue_bytes(MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES - 1, 1).unwrap(),
            MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES
        );
        let error =
            aggregate_outbound_queue_bytes(MAX_AGGREGATE_OUTBOUND_QUEUE_BYTES, 1).unwrap_err();
        assert!(error.contains("aggregate Java packet output queue capacity exceeded"));
        assert!(aggregate_outbound_queue_bytes(usize::MAX, 1)
            .unwrap_err()
            .contains("byte count overflowed"));
    }
}

fn capture_new_clients(world: &mut World) {
    let clients = {
        let mut query = world.query_filtered::<
            (Entity, &UniqueId, &Username, &Properties, &Ip),
            (With<ClientMarker>, With<Client>),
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
        let (
            active_generation,
            active_sessions,
            next_generation,
            session_limit,
            max_active_sessions,
        ) = {
            let state = world.resource::<M3PlayerTransportState>();
            (
                state.active.keys().next().copied(),
                state.active.len(),
                state.next_generation,
                state.session_limit,
                state.max_active_sessions,
            )
        };
        match client_admission(
            active_generation,
            active_sessions,
            next_generation,
            session_limit,
            max_active_sessions,
        ) {
            ClientAdmission::RejectRequiredLimit => {
                eprintln!(
                    "RS_FABRIC_M3_RUST_TRANSPORT_REJECTED reason=required-session-limit session_limit={:?} uuid={}",
                    session_limit,
                    profile.uuid
                );
                let _ = world.despawn(entity);
                continue;
            }
            ClientAdmission::QueueBehind(generation) => {
                let already_queued = world
                    .entity(entity)
                    .get::<M3QueuedClient>()
                    .is_some_and(|queued| queued.waiting_for_generation == generation);
                if !already_queued {
                    world.entity_mut(entity).insert(M3QueuedClient {
                        waiting_for_generation: generation,
                    });
                    println!(
                        "RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUED waiting_for_generation={generation} uuid={} username={}",
                        profile.uuid, profile.username
                    );
                }
                continue;
            }
            ClientAdmission::Admit => {}
        }

        let queued_behind = world
            .entity_mut(entity)
            .take::<M3QueuedClient>()
            .map(|queued| queued.waiting_for_generation);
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
        if let Some(queued_behind) = queued_behind {
            println!(
                "RS_FABRIC_M3_RUST_PLAYER_SESSION_DEQUEUED queued_behind_generation={queued_behind} generation={generation} uuid={} username={}",
                profile.uuid, profile.username
            );
        }
        let client_entity = world.spawn((client, M3SessionRoute { generation })).id();
        let mut state = world.resource_mut::<M3PlayerTransportState>();
        state.active.insert(
            generation,
            ActiveSession {
                generation,
                client_entity,
                profile: profile.clone(),
                java_opened: false,
                rust_disconnected: false,
                inbound_to_java: VecDeque::new(),
                outbound_to_rust: VecDeque::new(),
                inbound_bytes: 0,
                outbound_pending_bytes: 0,
                inbound_packet_count: 0,
                outbound_packet_count: 0,
                outbound_bytes: 0,
            },
        );
        println!(
            "RS_FABRIC_M3_RUST_TRANSPORT_AUTHENTICATED generation={generation} uuid={} username={} remote={}",
            profile.uuid, profile.username, profile.remote_address
        );
    }
}

fn cleanup_disconnected_queued_clients(world: &mut World) {
    let disconnected = {
        let mut query = world.query_filtered::<
            (Entity, &M3QueuedClient, &UniqueId, &Username),
            (With<ClientMarker>, Without<Client>),
        >();
        query
            .iter(world)
            .map(|(entity, queued, uuid, username)| {
                (
                    entity,
                    queued.waiting_for_generation,
                    uuid.0,
                    username.0.clone(),
                )
            })
            .collect::<Vec<_>>()
    };

    for (entity, waiting_for_generation, uuid, username) in disconnected {
        println!(
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_QUEUE_CLEANED waiting_for_generation={waiting_for_generation} uuid={uuid} username={username} reason=client_disconnected"
        );
        let _ = world.despawn(entity);
    }
}

#[cfg(test)]
fn observe_deferred_action(
    state: &mut M3PlayerTransportState,
    generation: u64,
    player_uuid: Uuid,
    action: Option<DeferredAction>,
) -> Result<Option<ActionDispatch>, String> {
    observe_deferred_action_at(state, generation, player_uuid, action, Instant::now())
}

fn player_action_transaction_rejection(
    generation: u64,
    player_uuid: Uuid,
    error: String,
) -> String {
    format!(
        "M3 Rust player-action transaction rejected generation={generation} uuid={player_uuid}: {error}"
    )
}

fn observe_deferred_action_at(
    state: &mut M3PlayerTransportState,
    generation: u64,
    player_uuid: Uuid,
    action: Option<DeferredAction>,
    observed_at: Instant,
) -> Result<Option<ActionDispatch>, String> {
    let Some(action) = action else {
        return Ok(None);
    };
    if matches!(action, DeferredAction::BlockAction(_)) {
        // An unmatched START past its age bound is rejected for its own session only, here as
        // on the replay and tick paths. A late completion of that session is dropped with it,
        // so it cannot fail the whole transport. The tracker stays usable for other sessions.
        let expired = state
            .player_action_tracker
            .as_mut()
            .and_then(|tracker| tracker.expire_pending_start(observed_at));
        if let Some(expired_generation) = expired {
            discard_rejected_session_queues(state, expired_generation);
            state
                .session_rejections
                .push_back((expired_generation, "unmatched-start-expired"));
            if expired_generation == generation {
                return Ok(None);
            }
        }
    }
    let Some(tracker) = state.player_action_tracker.as_mut() else {
        return Ok(None);
    };
    if state.repeat_action_route.as_ref().is_some_and(|route| {
        !route
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
            .reserve_rust_action()
    }) {
        // Java's server thread holds dispatch while it persists and verifies the handoff.
        // Preserve this frame in order, but do not associate it with a Rust operation.
        return Ok(None);
    }
    let require_action_receipt = state.require_player_action_world_receipt;
    let permit = match action {
        DeferredAction::BlockAction(action) => {
            tracker.observe(generation, player_uuid, action, observed_at)
        }
        DeferredAction::BlockPlacement(interaction) => {
            tracker.observe_placement(generation, player_uuid, interaction, observed_at)
        }
    }
    .map_err(|error| player_action_transaction_rejection(generation, player_uuid, error))?;
    let Some(permit) = permit else {
        return Ok(None);
    };
    let abort_consumption_acknowledgement_required =
        state.require_abort_consumption_acknowledgement;

    let encoded = permit.encode();
    let (x, y, z) = permit.position();
    println!(
        "RS_FABRIC_M3_PLAYER_ACTION_INTENT world_id={} epoch={} operation_sequence={} idempotency_key={} generation={} uuid={} phase={} position={x},{y},{z} packet_sequence={}",
        permit.world_id(),
        permit.epoch(),
        permit.operation_sequence(),
        permit.idempotency_key(),
        permit.session_generation(),
        permit.player_uuid(),
        permit.phase(),
        permit.packet_sequence(),
    );
    let expectation = if require_action_receipt {
        permit.world_commit_expectation()
    } else {
        None
    };

    if require_action_receipt {
        match permit.phase() {
            "start" => match state.action_owner_generation {
                None => {
                    state.action_owner_generation = Some(generation);
                    println!(
                        "RS_FABRIC_M3_ACTION_BACKPRESSURE_OWNER generation={generation} uuid={player_uuid} phase={}",
                        permit.phase(),
                    );
                }
                Some(owner) if owner == generation => {}
                Some(owner) => {
                    return Err(format!(
                        "M3 action backpressure admitted generation {generation} while world commit owner {owner} is active"
                    ));
                }
            },
            "place" => {
                match state.action_owner_generation {
                    None => {
                        state.action_owner_generation = Some(generation);
                        println!(
                            "RS_FABRIC_M3_ACTION_BACKPRESSURE_OWNER generation={generation} uuid={player_uuid} phase=place"
                        );
                    }
                    Some(owner) if owner == generation => {}
                    Some(owner) => {
                        return Err(format!(
                            "M3 action backpressure admitted generation {generation} while world commit owner {owner} is active"
                        ));
                    }
                }
                state.action_owner_awaiting_receipt = true;
                state.action_owner_commit_dispatched = false;
            }
            "stop" if state.action_owner_generation == Some(generation) => {
                state.action_owner_awaiting_receipt = true;
                state.action_owner_commit_dispatched = false;
            }
            "abort" if state.action_owner_generation == Some(generation) => {
                // Keep packets that follow the abort behind the abort's Java
                // dispatch. The slot is released only after Java has consumed
                // the abort, then the next action can acquire it in queue order.
                state.action_owner_awaiting_receipt = true;
            }
            _ => {}
        }
    }

    let abort_acknowledgement = (abort_consumption_acknowledgement_required
        && permit.phase() == "abort"
        && state.action_owner_generation == Some(generation))
    .then_some(PlayerActionAbortAcknowledgement {
        generation,
        operation_sequence: permit.operation_sequence(),
        idempotency_key: permit.idempotency_key(),
    });

    Ok(Some(ActionDispatch {
        permit: encoded,
        world_expectation: expectation,
        abort_acknowledgement,
    }))
}

fn ensure_backpressured_start_tracker_available(
    state: &M3PlayerTransportState,
    generation: u64,
    player_uuid: Uuid,
    action: Option<&DeferredAction>,
) -> Result<(), String> {
    let Some(DeferredAction::BlockAction(packet)) = action else {
        return Ok(());
    };
    if packet.action != PlayerAction::StartDestroyBlock {
        return Ok(());
    }
    if !state.require_player_action_world_receipt {
        return Ok(());
    }
    let Some(_tracker) = state.player_action_tracker.as_ref() else {
        return Err(player_action_transaction_rejection(
            generation,
            player_uuid,
            "M3 player-action tracker is unavailable during world-receipt backpressure".into(),
        ));
    };
    Ok(())
}

fn mark_action_abort_dispatched(
    state: &mut M3PlayerTransportState,
    acknowledgement: PlayerActionAbortAcknowledgement,
) -> Result<(), String> {
    if !state.require_abort_consumption_acknowledgement
        || state.action_owner_generation != Some(acknowledgement.generation)
        || !state.action_owner_awaiting_receipt
        || state.action_owner_commit_dispatched
        || state.pending_action_abort_acknowledgement.is_some()
    {
        return Err(format!(
            "M3 Java abort-consumption acknowledgement does not match the active Rust action owner: generation={} owner={:?}",
            acknowledgement.generation,
            state.action_owner_generation,
        ));
    }
    state.pending_action_abort_acknowledgement = Some(PendingActionAbortAcknowledgement {
        expected: acknowledgement,
        deadline: Instant::now() + Duration::from_secs(2),
        disconnect_close_deadline: None,
    });
    println!(
        "RS_FABRIC_M3_ACTION_ABORT_ENQUEUED_AWAITING_JAVA_CONSUMPTION generation={} operation_sequence={} idempotency_key={}",
        acknowledgement.generation,
        acknowledgement.operation_sequence,
        acknowledgement.idempotency_key,
    );
    Ok(())
}

fn confirm_action_abort_consumed(
    state: &mut M3PlayerTransportState,
    acknowledgement: PlayerActionAbortAcknowledgement,
) -> Result<(), String> {
    let Some(pending) = state.pending_action_abort_acknowledgement else {
        return Err(format!(
            "unexpected M3 Java ABORT-consumed acknowledgement for generation {}",
            acknowledgement.generation
        ));
    };
    if pending.expected != acknowledgement {
        return Err(format!(
            "M3 Java ABORT-consumed acknowledgement does not match pending transaction: expected={:?} actual={acknowledgement:?}",
            pending.expected
        ));
    }
    if Instant::now() >= pending.effective_deadline() {
        return Err(format!(
            "{}: generation={} operation_sequence={}",
            pending.deadline_failure_reason(),
            acknowledgement.generation,
            acknowledgement.operation_sequence
        ));
    }
    state.pending_action_abort_acknowledgement = None;
    release_action_owner_after_dispatch(state, acknowledgement.generation, "java-abort-consumed")?;
    println!(
        "RS_FABRIC_M3_ACTION_ABORT_CONSUMED_BY_JAVA generation={} operation_sequence={} idempotency_key={}",
        acknowledgement.generation,
        acknowledgement.operation_sequence,
        acknowledgement.idempotency_key,
    );
    Ok(())
}

fn release_action_owner_after_dispatch(
    state: &mut M3PlayerTransportState,
    generation: u64,
    reason: &'static str,
) -> Result<(), String> {
    if !state.require_player_action_world_receipt {
        return Ok(());
    }
    if state.action_owner_generation != Some(generation) {
        return Err(format!(
            "M3 action owner release for generation {generation} did not match active owner {:?}",
            state.action_owner_generation,
        ));
    }
    if state
        .pending_action_abort_acknowledgement
        .is_some_and(|pending| pending.expected.generation == generation)
    {
        return Err(format!(
            "M3 action owner generation {generation} cannot be released before Java consumes its ABORT"
        ));
    }
    state.action_owner_generation = None;
    state.action_owner_awaiting_receipt = false;
    state.action_owner_commit_dispatched = false;
    state.inbound_replay_clocks.remove(&generation);
    println!("RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation={generation} reason={reason}");
    if let Err(error) = promote_deferred_inbound(state) {
        state.failure = Some(error.clone());
        clear_inbound_queues(state);
        return Err(error);
    }
    Ok(())
}

fn release_uncommitted_action_owner_after_session_close(
    state: &mut M3PlayerTransportState,
    generation: u64,
) -> Result<bool, String> {
    if state.action_owner_generation != Some(generation) {
        return Ok(false);
    }
    if let Some(pending) = state.pending_action_abort_acknowledgement {
        if pending.expected.generation != generation {
            return Err(format!(
                "M3 disconnected generation {generation} while ABORT acknowledgement for generation {} remained pending",
                pending.expected.generation,
            ));
        }
        // This function is called only after the Java mailbox confirms this exact
        // generation is closed. Its generation-scoped queues are gone, so an
        // unconsumed non-mutating ABORT can no longer be applied later.
        state.pending_action_abort_acknowledgement = None;
        println!(
            "RS_FABRIC_M3_ACTION_ABORT_ACK_CANCELLED generation={generation} reason=java-generation-closed"
        );
    }
    if state.action_owner_commit_dispatched {
        return Err(format!(
            "M3 disconnected generation {generation} retained world-action ownership after Java dispatch without a durable receipt"
        ));
    }
    if let Some(tracker) = state.player_action_tracker.as_mut() {
        tracker.cancel_uncommitted_session(generation)?;
    }
    state.action_owner_generation = None;
    state.action_owner_awaiting_receipt = false;
    state.action_owner_commit_dispatched = false;
    state.inbound_replay_clocks.remove(&generation);
    println!(
        "RS_FABRIC_M3_ACTION_BACKPRESSURE_RELEASED generation={generation} reason=session-closed-before-commit-dispatch"
    );
    Ok(true)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum ClosedActionOwnerDisposition {
    None,
    ReleasedBeforeCommitDispatch,
    PreservedPendingDurability,
}

fn finish_action_owner_after_session_close(
    state: &mut M3PlayerTransportState,
    generation: u64,
    terminal_server_stopped: bool,
) -> Result<ClosedActionOwnerDisposition, String> {
    if state.action_owner_generation != Some(generation) {
        return Ok(ClosedActionOwnerDisposition::None);
    }
    if terminal_server_stopped && state.action_owner_commit_dispatched {
        if !state.action_owner_awaiting_receipt {
            return Err(format!(
                "terminal M3 generation {generation} dispatched a commit without a pending world-action receipt"
            ));
        }
        let snapshot = state
            .pending_durable_action_snapshot
            .as_ref()
            .filter(|snapshot| snapshot.session_generation() == generation)
            .ok_or_else(|| {
                format!(
                    "terminal M3 generation {generation} lost the world snapshot for its pending durable action"
                )
            })?;
        let receipt = snapshot.player_action_receipt().ok_or_else(|| {
            format!(
                "terminal M3 generation {generation} lost the action receipt for its pending durable action"
            )
        })?;
        // The session and its sockets can retire after the terminal Java stop,
        // while this plain-data world gate remains held for restart reconciliation.
        // Keep the generation token and snapshot; never accept or release the action.
        println!(
            "RS_FABRIC_M3_WORLD_ACTION_GATE_PRESERVED generation={generation} world_id={} epoch={} world_sequence={} operation_sequence={} idempotency_key={} receipt_pending=true packet_gate_released=false restart_reconciliation_required=true",
            snapshot.world_id(),
            snapshot.epoch(),
            snapshot.sequence(),
            receipt.operation_sequence(),
            receipt.idempotency_key(),
        );
        return Ok(ClosedActionOwnerDisposition::PreservedPendingDurability);
    }
    if release_uncommitted_action_owner_after_session_close(state, generation)? {
        Ok(ClosedActionOwnerDisposition::ReleasedBeforeCommitDispatch)
    } else {
        Ok(ClosedActionOwnerDisposition::None)
    }
}

fn confirm_player_action_world_snapshot(
    state: &mut M3PlayerTransportState,
    snapshot: &M3WorldSnapshot,
) -> Result<bool, String> {
    let accepted_before = state
        .player_action_tracker
        .as_ref()
        .map(M3PlayerActionTracker::accepted_world_receipts)
        .unwrap_or(0);
    if let Some(error) = state
        .player_action_tracker
        .as_mut()
        .and_then(|tracker| tracker.confirm_world_snapshot(snapshot).err())
    {
        return Err(error);
    }
    let accepted_after = state
        .player_action_tracker
        .as_ref()
        .map(M3PlayerActionTracker::accepted_world_receipts)
        .unwrap_or(0);
    let receipt_accepted = accepted_before.checked_add(1) == Some(accepted_after);
    if receipt_accepted && state.require_player_action_world_receipt {
        if state.pending_durable_action_snapshot.is_some() {
            return Err(
                "M3 live player-action receipt arrived while another action awaits durability"
                    .into(),
            );
        }
        if state.action_owner_generation != Some(snapshot.session_generation())
            || !state.action_owner_awaiting_receipt
            || !state.action_owner_commit_dispatched
        {
            return Err(format!(
                "M3 live action receipt for generation {} does not match its dispatched transport backpressure owner {:?}",
                snapshot.session_generation(),
                state.action_owner_generation,
            ));
        }
        let action_receipt = snapshot
            .player_action_receipt()
            .ok_or_else(|| "accepted M3 action snapshot lost its action receipt".to_string())?;
        println!(
            "RS_FABRIC_M3_PLAYER_ACTION_LIVE_WORLD_RECEIPT_ACCEPTED generation={} operation_sequence={} idempotency_key={} world_sequence={} durable_receipt=false packet_gate_released=false",
            snapshot.session_generation(),
            action_receipt.operation_sequence(),
            action_receipt.idempotency_key(),
            snapshot.sequence(),
        );
        if state.durable_world_commit {
            state.pending_durable_action_snapshot = Some(snapshot.clone());
        } else {
            release_action_owner_after_dispatch(
                state,
                snapshot.session_generation(),
                "live-world-receipt",
            )?;
        }
    }
    Ok(receipt_accepted)
}

fn durable_world_commit_matches_snapshot(
    receipt: &M3WorldCommitReceipt,
    snapshot: &M3WorldSnapshot,
) -> bool {
    let Some(action_receipt) = snapshot.player_action_receipt() else {
        return false;
    };
    receipt.world_id() == snapshot.world_id()
        && receipt.epoch() == snapshot.epoch()
        && receipt.idempotency_key() == snapshot.idempotency_key()
        && receipt.sequence() == snapshot.sequence()
        && receipt.dimension() == snapshot.dimension()
        && receipt.position() == snapshot.position()
        && receipt.before_block()
            == (
                action_receipt.before_block_id(),
                action_receipt.before_block_state_id(),
            )
        && receipt.after_block() == (snapshot.block_id(), snapshot.block_state_id())
}

fn confirm_player_action_durable_world_receipt(
    state: &mut M3PlayerTransportState,
    receipt: &M3WorldCommitReceipt,
) -> Result<bool, String> {
    let Some(snapshot) = state.pending_durable_action_snapshot.as_ref() else {
        return Ok(false);
    };
    // The gate retains the previous durable receipt across world epochs as its
    // persistence baseline. It cannot acknowledge this action, even if its
    // tick sequence happens to be equal or larger after a server restart.
    if receipt.world_id() != snapshot.world_id()
        || receipt.epoch() != snapshot.epoch()
        || receipt.sequence() < snapshot.sequence()
    {
        return Ok(false);
    }
    if !durable_world_commit_matches_snapshot(receipt, snapshot) {
        return Err(format!(
            "M3 durable world commit receipt sequence={} does not match pending live action snapshot sequence={} generation={}",
            receipt.sequence(),
            snapshot.sequence(),
            snapshot.session_generation(),
        ));
    }
    let generation = snapshot.session_generation();
    let action_receipt = snapshot
        .player_action_receipt()
        .ok_or_else(|| "pending M3 durable action snapshot lost its action receipt".to_string())?;
    if state.action_owner_generation != Some(generation)
        || !state.action_owner_awaiting_receipt
        || !state.action_owner_commit_dispatched
    {
        return Err(format!(
            "M3 durable action receipt for generation {generation} does not match its dispatched transport backpressure owner {:?}",
            state.action_owner_generation,
        ));
    }
    let operation_sequence = action_receipt.operation_sequence();
    let idempotency_key = action_receipt.idempotency_key();
    let world_sequence = snapshot.sequence();
    state.pending_durable_action_snapshot = None;
    release_action_owner_after_dispatch(state, generation, "durable-world-receipt")?;
    println!(
        "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_WORLD_RECEIPT_ACCEPTED generation={generation} operation_sequence={operation_sequence} idempotency_key={idempotency_key} world_sequence={world_sequence} durable_revision={} durable_receipt=true packet_gate_released=true",
        receipt.revision(),
    );
    Ok(true)
}

fn defer_inbound_packet(
    state: &mut M3PlayerTransportState,
    generation: u64,
    frame: Vec<u8>,
    action: Option<DeferredAction>,
    received_at: Instant,
) -> Result<(), String> {
    let Some(owner) = state.action_owner_generation else {
        return Err("M3 deferred player packet arrived without a world-action owner".into());
    };
    if !state.require_player_action_world_receipt
        || (owner == generation && !state.action_owner_awaiting_receipt)
    {
        return Err(format!(
            "M3 deferred player packet for generation {generation} is not blocked behind an active receipt"
        ));
    }
    let Some(session) = state.active.get(&generation) else {
        return Err(format!(
            "M3 deferred player packet routed to inactive generation {generation}"
        ));
    };
    let frame_count = session.inbound_to_java.len().saturating_add(
        state
            .deferred_inbound
            .get(&generation)
            .map_or(0, VecDeque::len),
    );
    let queued_bytes = session.inbound_bytes;
    let frame_bytes = frame.len();
    let overflow_reason = if frame_count >= MAX_SESSION_QUEUE_FRAMES {
        Some("frame-limit")
    } else if frame_bytes > MAX_SESSION_QUEUE_BYTES.saturating_sub(queued_bytes) {
        Some("session-byte-limit")
    } else if frame_bytes > MAX_AGGREGATE_INBOUND_QUEUE_BYTES.saturating_sub(state.inbound_bytes) {
        Some("aggregate-byte-limit")
    } else {
        None
    };
    if let Some(reason) = overflow_reason {
        return Err(format!(
            "RS_FABRIC_M3_RUST_PLAYER_PACKET_QUEUE_OVERFLOW generation={generation} reason={reason} queued_frames={frame_count} queued_bytes={queued_bytes} incoming_frame_bytes={frame_bytes} max_frames={MAX_SESSION_QUEUE_FRAMES} max_bytes={MAX_SESSION_QUEUE_BYTES}"
        ));
    }
    if !valid_frame(&frame) {
        return Err(format!(
            "invalid deferred Rust-to-Java player-session frame for generation {generation}"
        ));
    }
    let deferred_start_packet_sequence = match action.as_ref() {
        Some(DeferredAction::BlockAction(packet))
            if packet.action == PlayerAction::StartDestroyBlock =>
        {
            Some(packet.sequence.0)
        }
        _ => None,
    };

    let is_first_deferred_packet = !state.deferred_inbound.contains_key(&generation);
    let queue = state.deferred_inbound.entry(generation).or_default();
    if queue.is_empty() && !state.deferred_generation_order.contains(&generation) {
        state.deferred_generation_order.push_back(generation);
    }
    queue.push_back(DeferredInboundPacket {
        generation,
        frame,
        received_at,
        action,
    });
    let frame_bytes = queue
        .back()
        .expect("deferred frame was just queued")
        .frame
        .len();
    let session = state
        .active
        .get_mut(&generation)
        .expect("session checked above");
    session.inbound_bytes += frame_bytes;
    session.inbound_packet_count = session.inbound_packet_count.saturating_add(1);
    state.inbound_bytes += frame_bytes;
    state.inbound_packet_count = state.inbound_packet_count.saturating_add(1);
    if is_first_deferred_packet {
        println!(
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_DEFERRED generation={generation} owner={owner} frame_bytes={frame_bytes}"
        );
    }
    if let Some(packet_sequence) = deferred_start_packet_sequence {
        println!(
            "RS_FABRIC_M3_ACTION_BACKPRESSURE_START_DEFERRED generation={generation} owner={owner} packet_sequence={packet_sequence} frame_bytes={frame_bytes}"
        );
    }
    Ok(())
}

fn discard_deferred_generation(state: &mut M3PlayerTransportState, generation: u64) -> usize {
    let dropped_frames = state
        .deferred_inbound
        .remove(&generation)
        .map_or(0, |queue| queue.len());
    state
        .deferred_generation_order
        .retain(|queued_generation| *queued_generation != generation);
    state.inbound_replay_clocks.remove(&generation);
    dropped_frames
}

/// Drops every queued frame of a session that is being rejected before dispatch: its deferred
/// frames (so promotion can never hand them out) and its frames already queued for Java.
/// Returns the number of frames dropped.
fn discard_rejected_session_queues(state: &mut M3PlayerTransportState, generation: u64) -> usize {
    let deferred_frames = discard_deferred_generation(state, generation);
    let Some(active) = state.active.get_mut(&generation) else {
        return deferred_frames;
    };
    let dropped_frames = active.inbound_to_java.len() + deferred_frames;
    let dropped_bytes = active.inbound_bytes;
    active.inbound_to_java.clear();
    active.inbound_bytes = 0;
    state.inbound_bytes = state.inbound_bytes.saturating_sub(dropped_bytes);
    dropped_frames
}

fn promote_deferred_inbound(state: &mut M3PlayerTransportState) -> Result<(), String> {
    promote_deferred_inbound_at(state, Instant::now())
}

fn promote_deferred_inbound_at(
    state: &mut M3PlayerTransportState,
    replay_origin: Instant,
) -> Result<(), String> {
    while state.action_owner_generation.is_none() {
        let Some(generation) = state.deferred_generation_order.pop_front() else {
            break;
        };
        let Some(mut deferred) = state.deferred_inbound.remove(&generation) else {
            continue;
        };
        let Some(ingress_origin) = deferred.front().map(|packet| packet.received_at) else {
            continue;
        };
        let replay_clock = DeferredPacketReplayClock {
            ingress_origin,
            replay_origin,
        };
        state.inbound_replay_clocks.insert(generation, replay_clock);
        let Some(profile) = state
            .active
            .get(&generation)
            .map(|session| session.profile.clone())
        else {
            return Err(format!(
                "M3 deferred packets retained for inactive generation {generation}"
            ));
        };
        while let Some(packet) = deferred.pop_front() {
            if packet.generation != generation {
                return Err(format!(
                    "M3 deferred packet generation {} crossed queue {generation}",
                    packet.generation
                ));
            }
            let DeferredInboundPacket {
                frame,
                action,
                received_at,
                ..
            } = packet;
            let replay_at = replay_clock.dispatch_at(received_at);
            if deferred_completion_outlived_start(state, &action, replay_at) {
                // The START waited behind a durable commit and its client pair now exceeds the
                // action age bound. Reject only this session; its remaining deferred frames are
                // dropped with it, and the disconnect path restores queue accounting.
                if let Some(tracker) = state.player_action_tracker.as_mut() {
                    tracker.cancel_uncommitted_session(generation)?;
                }
                // The START replayed before this completion is already queued with its permit.
                // It must not reach Java once its session is rejected.
                discard_rejected_session_queues(state, generation);
                state
                    .session_rejections
                    .push_back((generation, "start-to-completion-exceeded-age"));
                println!(
                    "RS_FABRIC_M3_ACTION_BACKPRESSURE_REPLAY_EXPIRED generation={generation} reason=start-to-completion-exceeded-age"
                );
                break;
            }
            let action_permit =
                observe_deferred_action_at(state, generation, profile.uuid, action, replay_at)?;
            let awaits_receipt = action_permit
                .as_ref()
                .is_some_and(|action| action.world_expectation.is_some());
            let await_abort_consumption = action_permit
                .as_ref()
                .is_some_and(|action| action.abort_acknowledgement.is_some());
            enqueue_promoted_inbound_packet(
                state,
                generation,
                frame,
                action_permit,
                Some(replay_at),
            )?;
            if awaits_receipt || await_abort_consumption {
                if !deferred.is_empty() {
                    // Preserve session FIFO, but let Java dispatch a durable action
                    // or ABORT before observing any later packet in this batch.
                    state.deferred_generation_order.push_back(generation);
                    state.deferred_inbound.insert(generation, deferred);
                }
                return Ok(());
            }
        }
    }
    Ok(())
}

/// A deferred STOP or ABORT whose replayed time is past its START's age bound.
fn deferred_completion_outlived_start(
    state: &M3PlayerTransportState,
    action: &Option<DeferredAction>,
    replay_at: Instant,
) -> bool {
    let Some(DeferredAction::BlockAction(packet)) = action else {
        return false;
    };
    if !matches!(
        packet.action,
        PlayerAction::StopDestroyBlock | PlayerAction::AbortDestroyBlock
    ) {
        return false;
    }
    state
        .player_action_tracker
        .as_ref()
        .and_then(|tracker| tracker.pending_start_expired_at(replay_at))
        .is_some()
}

fn enqueue_promoted_inbound_packet(
    state: &mut M3PlayerTransportState,
    generation: u64,
    frame: Vec<u8>,
    action_dispatch: Option<ActionDispatch>,
    not_before: Option<Instant>,
) -> Result<(), String> {
    let Some(session) = state.active.get_mut(&generation) else {
        return Err(format!(
            "M3 deferred player packet routed to inactive generation {generation}"
        ));
    };
    if let Some(action) = action_dispatch {
        if action.permit.is_empty()
            || action.permit.len() > MAX_PLAYER_ACTION_PERMIT_BYTES
            || action
                .permit
                .bytes()
                .any(|byte| !(0x20..=0x7e).contains(&byte))
        {
            return Err(format!(
                "invalid or oversized deferred M3 player-action permit for generation {generation}"
            ));
        }
        session.inbound_to_java.push_back(InboundPacket {
            generation,
            frame,
            not_before,
            action_permit: Some(action.permit),
            action_world_expectation: action.world_expectation,
            abort_acknowledgement: action.abort_acknowledgement,
        });
    } else {
        session.inbound_to_java.push_back(InboundPacket {
            generation,
            frame,
            not_before,
            action_permit: None,
            action_world_expectation: None,
            abort_acknowledgement: None,
        });
    }
    Ok(())
}

fn collect_player_packets(
    mut packets: EventReader<PacketEvent>,
    routes: Query<&M3SessionRoute>,
    mut state: ResMut<M3PlayerTransportState>,
) {
    for packet in packets.read() {
        let Ok(route) = routes.get(packet.client) else {
            continue;
        };
        let generation = route.generation;
        // PacketEvent carries Valence's socket-reader timestamp. Preserve it
        // across a durability backpressure queue: sampling here would make
        // every packet collected after the world-tick fence appear to have
        // arrived at the same time, collapsing START/STOP ordering on replay.
        let received_at = packet.timestamp;
        let Some((entity, player_uuid, disconnected)) =
            state.active.get(&generation).map(|active| {
                (
                    active.client_entity,
                    active.profile.uuid,
                    active.rust_disconnected,
                )
            })
        else {
            continue;
        };
        if packet.client != entity || disconnected {
            continue;
        }
        if state.packet_drain_paused && packet.decode::<BookUpdateC2s>().is_some() {
            println!(
                "RS_FABRIC_M3_TEST_BOOK_UPDATE_PACKET generation={generation} payload_bytes={}",
                packet.data.len()
            );
        }
        let action = packet
            .decode::<PlayerActionC2s>()
            .map(DeferredAction::BlockAction)
            .or_else(|| {
                packet
                    .decode::<PlayerInteractBlockC2s>()
                    .map(DeferredAction::BlockPlacement)
            });
        let keep_alive = packet.decode::<KeepAliveC2s>().is_some();
        if state.pause_packet_drain_after_player_action
            && !state.packet_drain_paused
            && action.is_some()
        {
            state.packet_drain_paused = true;
            println!(
                "RS_FABRIC_M3_TEST_PACKET_DRAIN_PAUSED generation={generation} trigger=valid-player-action"
            );
        }
        let frame = match encode_frame(packet.id, &packet.data) {
            Ok(frame) => frame,
            Err(error) => {
                state.failure = Some(format!(
                    "invalid Rust transport packet for generation {generation}: {error}"
                ));
                clear_inbound_queues(&mut state);
                return;
            }
        };
        if state.require_player_action_world_receipt
            && (state
                .action_owner_generation
                .is_some_and(|owner| owner != generation)
                || (state.action_owner_generation == Some(generation)
                    && state.action_owner_awaiting_receipt))
        {
            if let Err(error) = ensure_backpressured_start_tracker_available(
                &state,
                generation,
                player_uuid,
                action.as_ref(),
            ) {
                eprintln!("{error}");
                state.failure = Some(error);
                clear_inbound_queues(&mut state);
                return;
            }
            if keep_alive {
                if enqueue_inbound_packet(&mut state, generation, frame, None, None).is_err() {
                    return;
                }
                continue;
            }
            if let Err(error) =
                defer_inbound_packet(&mut state, generation, frame, action, received_at)
            {
                eprintln!("{error}");
                state.failure = Some(error);
                clear_inbound_queues(&mut state);
                return;
            }
            continue;
        }
        let (action_observed_at, not_before) =
            live_packet_replay_timing(&mut state, generation, received_at);
        let action_dispatch = match observe_deferred_action_at(
            &mut state,
            generation,
            player_uuid,
            action,
            action_observed_at,
        ) {
            Ok(permit) => permit,
            Err(error) => {
                eprintln!("{error}");
                state.failure = Some(error);
                clear_inbound_queues(&mut state);
                return;
            }
        };
        let queued =
            enqueue_inbound_packet(&mut state, generation, frame, action_dispatch, not_before);
        if queued.is_err() {
            return;
        }
        if state.require_player_action_world_receipt && state.action_owner_generation.is_none() {
            if let Err(error) = promote_deferred_inbound(&mut state) {
                eprintln!("{error}");
                state.failure = Some(error);
                clear_inbound_queues(&mut state);
                return;
            }
        }
    }
}

#[cfg(test)]
fn enqueue_inbound_frame(
    state: &mut M3PlayerTransportState,
    generation: u64,
    frame: Vec<u8>,
) -> Result<(), String> {
    enqueue_inbound_packet(state, generation, frame, None, None)
}

fn enqueue_inbound_packet(
    state: &mut M3PlayerTransportState,
    generation: u64,
    frame: Vec<u8>,
    action_dispatch: Option<ActionDispatch>,
    not_before: Option<Instant>,
) -> Result<(), String> {
    let Some(session) = state.active.get(&generation) else {
        let failure = format!("M3 Rust player packet routed to inactive generation {generation}");
        state.failure = Some(failure.clone());
        clear_inbound_queues(state);
        return Err(failure);
    };
    let frame_count = session.inbound_to_java.len().saturating_add(
        state
            .deferred_inbound
            .get(&generation)
            .map_or(0, VecDeque::len),
    );
    let queued_bytes = session.inbound_bytes;
    let frame_bytes = frame.len();
    let overflow_reason = if frame_count >= MAX_SESSION_QUEUE_FRAMES {
        Some("frame-limit")
    } else if frame_bytes > MAX_SESSION_QUEUE_BYTES.saturating_sub(queued_bytes) {
        Some("session-byte-limit")
    } else if frame_bytes > MAX_AGGREGATE_INBOUND_QUEUE_BYTES.saturating_sub(state.inbound_bytes) {
        Some("aggregate-byte-limit")
    } else {
        None
    };
    if let Some(reason) = overflow_reason {
        let failure = format!(
            "RS_FABRIC_M3_RUST_PLAYER_PACKET_QUEUE_OVERFLOW generation={generation} reason={reason} queued_frames={frame_count} queued_bytes={queued_bytes} incoming_frame_bytes={frame_bytes} max_frames={MAX_SESSION_QUEUE_FRAMES} max_bytes={MAX_SESSION_QUEUE_BYTES}"
        );
        eprintln!("{failure}");
        state.failure = Some(failure.clone());
        // No prefix of an over-capacity batch may reach Java. Once the bound is
        // crossed, discard the pending batch and fail the whole player session.
        clear_inbound_queues(state);
        return Err(failure);
    }
    if !valid_frame(&frame) {
        let failure =
            format!("invalid Rust-to-Java player-session frame for generation {generation}");
        state.failure = Some(failure.clone());
        clear_inbound_queues(state);
        return Err(failure);
    }
    if action_dispatch.as_ref().is_some_and(|action| {
        action.permit.is_empty()
            || action.permit.len() > MAX_PLAYER_ACTION_PERMIT_BYTES
            || action
                .permit
                .bytes()
                .any(|byte| !(0x20..=0x7e).contains(&byte))
    }) {
        let failure = format!(
            "invalid or oversized M3 Rust player-action permit for generation {generation}"
        );
        state.failure = Some(failure.clone());
        clear_inbound_queues(state);
        return Err(failure);
    }

    let (action_permit, action_world_expectation, abort_acknowledgement) =
        action_dispatch.map_or((None, None, None), |action| {
            (
                Some(action.permit),
                action.world_expectation,
                action.abort_acknowledgement,
            )
        });
    let session = state
        .active
        .get_mut(&generation)
        .expect("session checked above");
    session.inbound_bytes += frame_bytes;
    session.inbound_packet_count = session.inbound_packet_count.saturating_add(1);
    session.inbound_to_java.push_back(InboundPacket {
        generation,
        frame,
        not_before,
        action_permit,
        action_world_expectation,
        abort_acknowledgement,
    });
    state.inbound_bytes += frame_bytes;
    state.inbound_packet_count = state.inbound_packet_count.saturating_add(1);
    Ok(())
}

fn take_next_inbound_keepalive(
    state: &mut M3PlayerTransportState,
    generation: u64,
) -> Option<InboundPacket> {
    let session = state.active.get_mut(&generation)?;
    let index = session.inbound_to_java.iter().position(|packet| {
        packet.generation == generation
            && packet.action_permit.is_none()
            && packet.action_world_expectation.is_none()
            && packet.abort_acknowledgement.is_none()
            && is_serverbound_play_keepalive(&packet.frame)
    })?;
    let packet = session.inbound_to_java.remove(index)?;
    let frame_bytes = packet.frame.len();
    session.inbound_bytes = session.inbound_bytes.saturating_sub(frame_bytes);
    state.inbound_bytes = state.inbound_bytes.saturating_sub(frame_bytes);
    Some(packet)
}

fn clear_inbound_queues(state: &mut M3PlayerTransportState) {
    for session in state.active.values_mut() {
        session.inbound_to_java.clear();
        session.inbound_bytes = 0;
    }
    state.deferred_inbound.clear();
    state.deferred_generation_order.clear();
    state.inbound_replay_clocks.clear();
    state.action_owner_generation = None;
    state.action_owner_awaiting_receipt = false;
    state.action_owner_commit_dispatched = false;
    state.pending_durable_action_snapshot = None;
    state.pending_action_abort_acknowledgement = None;
    state.inbound_bytes = 0;
}

fn open_java_session_if_needed(app: &mut App, runtime: &JavaCallbackRuntime) -> Result<(), String> {
    let pending = {
        let state = app.world().resource::<M3PlayerTransportState>();
        state
            .active
            .values()
            .filter(|active| !active.java_opened)
            .map(|active| (active.generation, active.profile.clone()))
            .collect::<Vec<_>>()
    };
    for (generation, profile) in pending {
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
        let active = state.active.get_mut(&generation).ok_or_else(|| {
            "authenticated Rust player session changed during Java admission".to_string()
        })?;
        active.java_opened = true;
        println!(
            "RS_FABRIC_M3_RUST_PLAYER_SESSION_OPENED generation={generation} uuid={} username={}",
            profile.uuid, profile.username
        );
    }
    Ok(())
}

fn transfer_rust_packets_to_java(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
) -> Result<(), String> {
    let generations = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .values()
        .filter(|active| active.java_opened)
        .map(|active| active.generation)
        .collect::<Vec<_>>();
    for generation in generations {
        transfer_rust_packets_to_java_generation(app, runtime, generation)?;
    }
    Ok(())
}

fn transfer_rust_packets_to_java_generation(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    generation: u64,
) -> Result<(), String> {
    let rust_disconnected = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .get(&generation)
        .is_some_and(|active| active.rust_disconnected);
    if !app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .get(&generation)
        .is_some_and(|active| active.java_opened)
    {
        return Ok(());
    }
    if rust_disconnected {
        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
        let dropped_deferred_frames = discard_deferred_generation(&mut state, generation);
        let Some(active) = state.active.get_mut(&generation) else {
            if dropped_deferred_frames != 0 {
                return Err(format!(
                    "M3 deferred packets outlived inactive generation {generation}"
                ));
            }
            return Ok(());
        };
        let dropped_frames = active.inbound_to_java.len() + dropped_deferred_frames;
        let dropped_bytes = active.inbound_bytes;
        active.inbound_to_java.clear();
        active.inbound_bytes = 0;
        state.inbound_bytes = state.inbound_bytes.saturating_sub(dropped_bytes);
        if dropped_frames != 0 {
            println!(
                "RS_FABRIC_M3_RUST_PLAYER_PACKETS_DROPPED generation={generation} frames={dropped_frames} bytes={dropped_bytes} reason=rust-transport-closed"
            );
        }
        return Ok(());
    }
    if app
        .world()
        .resource::<M3PlayerTransportState>()
        .packet_drain_paused
    {
        return Ok(());
    }
    let (requires_world_receipt, action_owner_generation, owner_commit_dispatched) = {
        let state = app.world().resource::<M3PlayerTransportState>();
        (
            state.require_player_action_world_receipt,
            state.action_owner_generation,
            state.action_owner_commit_dispatched,
        )
    };
    let keepalive_only = requires_world_receipt
        && (action_owner_generation.is_some_and(|owner| owner != generation)
            || (action_owner_generation == Some(generation) && owner_commit_dispatched));
    if keepalive_only {
        for _ in 0..MAX_PACKETS_PER_TICK {
            let packet = {
                let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                take_next_inbound_keepalive(&mut state, generation)
            };
            let Some(packet) = packet else {
                break;
            };
            if !runtime.m3_send_player_packet_with_action_permit(generation, &packet.frame, None)? {
                if let Some(failure) = java_player_session_failure(runtime, generation)? {
                    return Err(format!("M3 Java player session failed: {failure}"));
                }
                return Err(format!(
                    "Java rejected Rust KeepAlive reply for player-session generation {generation}"
                ));
            }
            println!(
                "RS_FABRIC_M3_KEEPALIVE_BYPASS_FORWARDED generation={generation} owner={} frame_bytes={}",
                action_owner_generation.expect("keepalive-only dispatch requires an active owner"),
                packet.frame.len()
            );
        }
        return Ok(());
    }
    for _ in 0..MAX_PACKETS_PER_TICK {
        let packet = {
            let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
            let Some(active) = state.active.get_mut(&generation) else {
                return Err(format!(
                    "M3 active player-session generation {generation} disappeared"
                ));
            };
            let packet = if active.inbound_to_java.front().is_some_and(|packet| {
                packet
                    .not_before
                    .is_some_and(|not_before| Instant::now() < not_before)
            }) {
                None
            } else {
                active.inbound_to_java.pop_front()
            };
            if let Some(packet) = &packet {
                if packet.generation != generation {
                    return Err(format!(
                        "M3 inbound packet generation {} crossed session queue {generation}",
                        packet.generation
                    ));
                }
                active.inbound_bytes = active.inbound_bytes.saturating_sub(packet.frame.len());
                state.inbound_bytes = state.inbound_bytes.saturating_sub(packet.frame.len());
            }
            packet
        };
        let Some(packet) = packet else {
            break;
        };
        if let Some(expectation) = packet.action_world_expectation.as_ref() {
            match runtime.m3_register_player_action_world_expectation(expectation)? {
                M3PlayerActionRegistration::Registered => {}
                M3PlayerActionRegistration::Backpressured => {
                    let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
                    let active = state.active.get_mut(&generation).ok_or_else(|| {
                        format!(
                            "M3 backpressured player-session generation {generation} disappeared"
                        )
                    })?;
                    let frame_bytes = packet.frame.len();
                    active.inbound_bytes += frame_bytes;
                    active.inbound_to_java.push_front(packet);
                    state.inbound_bytes += frame_bytes;
                    break;
                }
                M3PlayerActionRegistration::SessionRejected => {
                    // The waiting action outlived its age bound. No commit was dispatched, so
                    // only this client is disconnected; the gate and the other sessions keep running.
                    reject_player_action_session_before_dispatch(
                        app,
                        generation,
                        "expectation-expired-before-dispatch",
                    )?;
                    break;
                }
            }
        }
        if !runtime.m3_send_player_packet_with_action_permit(
            generation,
            &packet.frame,
            packet.action_permit.as_deref(),
        )? {
            if let Some(failure) = java_player_session_failure(runtime, generation)? {
                return Err(format!("M3 Java player session failed: {failure}"));
            }
            return Err(format!(
                "Java rejected Rust packet for player-session generation {generation}"
            ));
        }
        if let Some(acknowledgement) = packet.abort_acknowledgement {
            let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
            mark_action_abort_dispatched(&mut state, acknowledgement)?;
            break;
        }
        if packet.action_world_expectation.is_some() && requires_world_receipt {
            let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
            if state.action_owner_generation != Some(generation)
                || !state.action_owner_awaiting_receipt
            {
                return Err(format!(
                    "M3 durable action packet for generation {generation} reached Java without pending world backpressure"
                ));
            }
            state.action_owner_commit_dispatched = true;
            println!("RS_FABRIC_M3_ACTION_BACKPRESSURE_COMMIT_DISPATCHED generation={generation}");
            break;
        }
    }
    Ok(())
}

fn drain_session_rejections(app: &mut App) -> Result<(), String> {
    loop {
        let next = app
            .world_mut()
            .resource_mut::<M3PlayerTransportState>()
            .session_rejections
            .pop_front();
        let Some((generation, reason)) = next else {
            return Ok(());
        };
        reject_player_action_session_before_dispatch(app, generation, reason)?;
    }
}

/// Disconnects only the session whose waiting world expectation expired before dispatch.
/// The normal disconnect path then closes its Java session and releases any uncommitted owner.
fn reject_player_action_session_before_dispatch(
    app: &mut App,
    generation: u64,
    reason: &'static str,
) -> Result<(), String> {
    let client_entity = {
        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
        if state.action_owner_generation == Some(generation) && state.action_owner_commit_dispatched
        {
            return Err(format!(
                "M3 player-session generation {generation} expired after its world commit was dispatched"
            ));
        }
        let client_entity = state
            .active
            .get(&generation)
            .map(|active| active.client_entity)
            .ok_or_else(|| {
                format!("M3 rejected player-session generation {generation} is not active")
            })?;
        // No commit was dispatched for this session, so its tracker state (an unmatched START or
        // an unread STOP receipt) is dropped here. Otherwise the next deadline check would report
        // it as a failed transaction and halt the transport for every other session.
        if let Some(tracker) = state.player_action_tracker.as_mut() {
            tracker.cancel_uncommitted_session(generation)?;
        }
        // Frames of the rejected session are dropped before transfer can forward any of them,
        // including a START that was queued with its permit.
        discard_rejected_session_queues(&mut state, generation);
        client_entity
    };
    println!(
        "RS_FABRIC_M3_PLAYER_ACTION_SESSION_REJECTED generation={generation} reason={reason} runtime=running"
    );
    let mut world = app.world_mut();
    if world.get::<Client>(client_entity).is_some() {
        DisconnectClient {
            client: client_entity,
            reason: "The waiting block action expired before its world commit was dispatched."
                .into_text(),
        }
        .apply(&mut world);
    }
    let _ = world.despawn(client_entity);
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
    let generations = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .values()
        .map(|active| active.generation)
        .collect::<Vec<_>>();
    for generation in generations {
        transfer_java_packets_to_rust_generation(app, runtime, generation)?;
    }
    Ok(())
}

fn transfer_java_packets_to_rust_generation(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    generation: u64,
) -> Result<(), String> {
    let Some((entity, java_opened, rust_disconnected)) = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .get(&generation)
        .map(|active| {
            (
                active.client_entity,
                active.java_opened,
                active.rust_disconnected,
            )
        })
    else {
        return Ok(());
    };
    if !java_opened || rust_disconnected {
        return Ok(());
    }
    // A session whose Valence client was removed during this pass is already rejected or
    // disconnected. Leave its Java output queued: the next pass's handle_rust_disconnect closes the
    // generation, which clears that queue. Writing toward a removed client would halt the transport.
    if app.world().get::<Client>(entity).is_none() {
        return Ok(());
    }

    let queue_is_empty = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .get(&generation)
        .expect("active generation was checked")
        .outbound_to_rust
        .is_empty();
    let (frames, staged_bytes, poll_elapsed) = if queue_is_empty {
        let mut staged_bytes = 0usize;
        let mut frames = Vec::with_capacity(MAX_OUTBOUND_PACKETS_PER_LOOP);
        let trace_block_updates = *TRACE_OUTBOUND_BLOCK_UPDATES.get_or_init(|| {
            env::var_os(TRACE_OUTBOUND_BLOCK_UPDATES_ENV).is_some_and(|value| value == "1")
        });
        let poll_started = Instant::now();
        // Keep the local FIFO bounded to the queue target plus at most one
        // validated frame; send it later in byte-budgeted TCP stream chunks.
        loop {
            if frames.len() >= MAX_OUTBOUND_PACKETS_PER_LOOP
                || staged_bytes >= MAX_SESSION_QUEUE_BYTES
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
            let block_update_trace = trace_block_updates
                .then(|| protocol_763_block_update_trace(&frame))
                .flatten();
            if let Some(trace) = block_update_trace {
                println!(
                    "RS_FABRIC_M3_OUTBOUND_BLOCK_UPDATE_TRACE stage=rust-polled generation={generation} position={},{},{} state_id={} frame_bytes={}",
                    trace.x,
                    trace.y,
                    trace.z,
                    trace.state_id,
                    frame.len(),
                );
            }
            frames.push(PendingJavaPacket {
                frame,
                offset: 0,
                block_update_trace,
            });
        }
        (frames, staged_bytes, poll_started.elapsed())
    } else {
        (Vec::new(), 0, Duration::ZERO)
    };
    let polled_frames = frames.len();
    let polled_bytes = staged_bytes;
    let (chunk, completed_packets, completed_block_updates, pending_frames, pending_bytes) = {
        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
        let staged_new_frames = !frames.is_empty();
        let aggregate_pending_bytes = if staged_new_frames {
            aggregate_outbound_queue_bytes(state.outbound_pending_bytes, staged_bytes)?
        } else {
            state.outbound_pending_bytes
        };
        let (chunk, completed_packets, completed_block_updates, pending_frames, pending_bytes) = {
            let active = state.active.get_mut(&generation).ok_or_else(|| {
                format!("M3 active player-session generation {generation} disappeared")
            })?;
            if staged_new_frames {
                if !active.outbound_to_rust.is_empty() {
                    return Err(
                        "M3 Java packet staging encountered an occupied Rust output queue".into(),
                    );
                }
                active.outbound_pending_bytes = staged_bytes;
                active.outbound_to_rust.extend(frames);
            }
            let (chunk, completed_packets, completed_block_updates) = take_outbound_stream_chunk(
                &mut active.outbound_to_rust,
                MAX_OUTBOUND_BYTES_PER_LOOP,
            );
            active.outbound_pending_bytes = active
                .outbound_pending_bytes
                .checked_sub(chunk.len())
                .ok_or_else(|| "M3 Java packet output queue byte count underflowed".to_string())?;
            (
                chunk,
                completed_packets,
                completed_block_updates,
                active.outbound_to_rust.len(),
                active.outbound_pending_bytes,
            )
        };
        state.outbound_pending_bytes = aggregate_pending_bytes
            .checked_sub(chunk.len())
            .ok_or_else(|| "M3 aggregate Java packet output byte count underflowed".to_string())?;
        (
            chunk,
            completed_packets,
            completed_block_updates,
            pending_frames,
            pending_bytes,
        )
    };
    if chunk.is_empty() {
        return Ok(());
    }

    let mut client = app
        .world_mut()
        .get_mut::<Client>(entity)
        .ok_or_else(|| "Java sent a packet after its Rust transport closed".to_string())?;
    let write_started = Instant::now();
    // The connection carries an ordered TCP byte stream; a frame may span
    // flushes without changing its encoded Protocol 763 bytes or ordering.
    client.write_packet_bytes(&chunk);
    let write_elapsed = write_started.elapsed();
    let flush_started = Instant::now();
    client
        .flush_packets()
        .map_err(|error| format!("cannot flush Java player packet through Valence: {error:#}"))?;
    let flush_elapsed = flush_started.elapsed();
    // Valence's flush accepts bytes into its asynchronous writer queue; it
    // does not wait for the socket write to complete.
    for trace in completed_block_updates {
        println!(
            "RS_FABRIC_M3_OUTBOUND_BLOCK_UPDATE_TRACE stage=valence-writer-queue-accepted generation={generation} position={},{},{} state_id={}",
            trace.x,
            trace.y,
            trace.z,
            trace.state_id,
        );
    }
    let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
    let active = state
        .active
        .get_mut(&generation)
        .ok_or_else(|| format!("M3 active player-session generation {generation} disappeared"))?;
    active.outbound_packet_count = active
        .outbound_packet_count
        .saturating_add(completed_packets as u64);
    active.outbound_bytes = active.outbound_bytes.saturating_add(chunk.len() as u64);
    state.outbound_packet_count = state
        .outbound_packet_count
        .saturating_add(completed_packets as u64);
    state.outbound_bytes = state.outbound_bytes.saturating_add(chunk.len() as u64);

    let total_elapsed = poll_elapsed + write_elapsed + flush_elapsed;
    if total_elapsed >= Duration::from_millis(250) {
        println!(
            "RS_FABRIC_M3_JAVA_PACKET_BATCH generation={generation} polled_frames={polled_frames} polled_bytes={polled_bytes} queued_frames={pending_frames} queued_bytes={pending_bytes} chunk_bytes={} completed_frames={completed_packets} poll_micros={} write_micros={} flush_micros={} total_micros={}",
            chunk.len(),
            poll_elapsed.as_micros(),
            write_elapsed.as_micros(),
            flush_elapsed.as_micros(),
            total_elapsed.as_micros(),
        );
    }
    Ok(())
}

fn take_outbound_stream_chunk(
    packets: &mut VecDeque<PendingJavaPacket>,
    max_bytes: usize,
) -> (Vec<u8>, usize, Vec<BlockUpdateTrace>) {
    if packets.is_empty() || max_bytes == 0 {
        return (Vec::new(), 0, Vec::new());
    }
    let mut chunk = Vec::with_capacity(max_bytes);
    let mut completed_packets = 0;
    let mut completed_block_updates = Vec::new();
    while chunk.len() < max_bytes {
        let Some(packet) = packets.front_mut() else {
            break;
        };
        let remaining = packet.frame.len().saturating_sub(packet.offset);
        if remaining == 0 {
            if let Some(trace) = packets
                .pop_front()
                .and_then(|packet| packet.block_update_trace)
            {
                completed_block_updates.push(trace);
            }
            completed_packets += 1;
            continue;
        }
        let copied = remaining.min(max_bytes - chunk.len());
        let end = packet.offset + copied;
        chunk.extend_from_slice(&packet.frame[packet.offset..end]);
        packet.offset = end;
        if packet.offset == packet.frame.len() {
            if let Some(trace) = packets
                .pop_front()
                .and_then(|packet| packet.block_update_trace)
            {
                completed_block_updates.push(trace);
            }
            completed_packets += 1;
        }
    }
    (chunk, completed_packets, completed_block_updates)
}

fn handle_rust_disconnect(app: &mut App, runtime: &JavaCallbackRuntime) -> Result<(), String> {
    let disconnected = {
        let world = app.world_mut();
        let state = world.resource::<M3PlayerTransportState>();
        state
            .active
            .values()
            .filter(|active| {
                !active.rust_disconnected && world.get::<Client>(active.client_entity).is_none()
            })
            .map(|active| active.generation)
            .collect::<Vec<_>>()
    };
    for generation in disconnected {
        if !runtime.m3_close_player_session(generation)? {
            return Err(format!(
                "Java rejected close for disconnected Rust player-session generation {generation}"
            ));
        }
        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
        if let Some(pending) = state.pending_action_abort_acknowledgement.as_mut() {
            if pending.expected.generation == generation {
                pending.disconnect_close_deadline =
                    Some(Instant::now() + ACTION_ABORT_CLOSE_CONFIRMATION_TIMEOUT);
            }
        }
        let dropped_deferred_frames = discard_deferred_generation(&mut state, generation);
        let Some(active) = state.active.get_mut(&generation) else {
            if dropped_deferred_frames != 0 {
                return Err(format!(
                    "M3 deferred packets outlived disconnected generation {generation}"
                ));
            }
            continue;
        };
        let dropped_outbound_frames = active.outbound_to_rust.len();
        let dropped_outbound_bytes = active.outbound_pending_bytes;
        let dropped_inbound_frames = active.inbound_to_java.len() + dropped_deferred_frames;
        let dropped_inbound_bytes = active.inbound_bytes;
        active.outbound_to_rust.clear();
        active.outbound_pending_bytes = 0;
        active.inbound_to_java.clear();
        active.inbound_bytes = 0;
        active.rust_disconnected = true;
        state.outbound_pending_bytes = state
            .outbound_pending_bytes
            .saturating_sub(dropped_outbound_bytes);
        state.inbound_bytes = state.inbound_bytes.saturating_sub(dropped_inbound_bytes);
        println!(
            "RS_FABRIC_M3_RUST_TRANSPORT_DISCONNECTED generation={generation} dropped_java_frames={dropped_outbound_frames} dropped_java_bytes={dropped_outbound_bytes} dropped_rust_frames={dropped_inbound_frames} dropped_rust_bytes={dropped_inbound_bytes}"
        );
    }
    Ok(())
}

fn close_persistent_sessions_after_java_stop(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
) -> Result<(), String> {
    let (sessions, unopened_generations) = {
        let state = app.world().resource::<M3PlayerTransportState>();
        (
            state
                .active
                .values()
                .map(|active| (active.generation, active.client_entity, active.java_opened))
                .collect::<Vec<_>>(),
            state
                .active
                .values()
                .filter(|active| !active.java_opened)
                .map(|active| active.generation)
                .collect::<Vec<_>>(),
        )
    };
    let retired_sessions = sessions.len();

    for (generation, client_entity, java_opened) in &sessions {
        let mut world = app.world_mut();
        if world.get::<Client>(*client_entity).is_some() {
            DisconnectClient {
                client: *client_entity,
                reason: "The backing Fabric server stopped.".into_text(),
            }
            .apply(&mut world);
        }
        if world.despawn(*client_entity) {
            println!(
                "RS_FABRIC_M3_RUST_TRANSPORT_STOP_CLIENT_DISCONNECTED generation={generation} java_opened={java_opened}"
            );
        }
    }

    for generation in unopened_generations {
        retire_unopened_session_after_java_stop(app, generation)?;
    }

    // The Java server's SERVER_STOPPED callback has already closed every bound
    // embedded player session. Dropping each Valence Client above flushes a
    // Disconnect packet and closes the Rust-side connection; this existing
    // path then observes that removal and verifies Java's matching close.
    handle_rust_disconnect(app, runtime)?;
    retire_closed_session(app, runtime, true)?;

    let (active_sessions_after_stop, completed_sessions_after_stop) = {
        let state = app.world().resource::<M3PlayerTransportState>();
        (state.active.len(), state.completed_session_count)
    };
    if active_sessions_after_stop != 0 {
        return Err(format!(
            "M3 Java server stopped with {active_sessions_after_stop} Rust player sessions not retired"
        ));
    }
    for (generation, _, java_opened) in sessions {
        if java_opened {
            println!(
                "RS_FABRIC_M3_RUST_TRANSPORT_STOP_SESSION_RETIRED generation={generation} java_opened=true rust_disconnect=true java_close=true"
            );
        }
    }
    println!(
        "RS_FABRIC_M3_RUST_TRANSPORT_STOP_DRAIN_COMPLETE retired_sessions={retired_sessions} completed_sessions={completed_sessions_after_stop}"
    );
    Ok(())
}

fn retire_unopened_session_after_java_stop(app: &mut App, generation: u64) -> Result<(), String> {
    let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
    let Some(active) = state.active.get(&generation) else {
        return Err(format!(
            "unopened M3 Rust generation {generation} disappeared during Java shutdown"
        ));
    };
    if active.java_opened || active.rust_disconnected {
        return Err(format!(
            "M3 Rust generation {generation} changed lifecycle while retiring an unopened session"
        ));
    }
    if state.action_owner_generation == Some(generation)
        || state
            .pending_action_abort_acknowledgement
            .is_some_and(|pending| pending.expected.generation == generation)
    {
        return Err(format!(
            "unopened M3 Rust generation {generation} retained an action barrier during Java shutdown"
        ));
    }

    let active = state
        .active
        .get(&generation)
        .expect("unopened M3 generation was checked above");
    let remaining_inbound_bytes = state
        .inbound_bytes
        .checked_sub(active.inbound_bytes)
        .ok_or_else(|| {
            "M3 inbound byte count underflowed while closing an unopened session".to_string()
        })?;
    let remaining_outbound_bytes = state
        .outbound_pending_bytes
        .checked_sub(active.outbound_pending_bytes)
        .ok_or_else(|| {
            "M3 outbound byte count underflowed while closing an unopened session".to_string()
        })?;

    state.active.remove(&generation);
    let deferred_frames = discard_deferred_generation(&mut state, generation);
    state.inbound_bytes = remaining_inbound_bytes;
    state.outbound_pending_bytes = remaining_outbound_bytes;
    println!(
        "RS_FABRIC_M3_RUST_TRANSPORT_STOP_UNOPENED_SESSION_RETIRED generation={generation} deferred_frames={deferred_frames}"
    );
    Ok(())
}

fn retire_closed_session(
    app: &mut App,
    runtime: &JavaCallbackRuntime,
    terminal_server_stopped: bool,
) -> Result<(), String> {
    let generations = app
        .world()
        .resource::<M3PlayerTransportState>()
        .active
        .values()
        .filter(|active| active.java_opened && active.rust_disconnected)
        .map(|active| active.generation)
        .collect::<Vec<_>>();
    for generation in generations {
        if let Some(failure) = java_player_session_failure(runtime, generation)? {
            return Err(format!("M3 Java player session failed: {failure}"));
        }
        let Some(player_count) = runtime.m3_player_session_closed_player_count(generation)? else {
            continue;
        };
        println!(
            "RS_FABRIC_M3_RUST_PLAYER_CLOSED generation={generation} players={player_count} reason=Rust_transport_closed"
        );

        let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
        let Some(active) = state.active.get(&generation) else {
            return Err(format!(
                "M3 active player-session generation {generation} disappeared before retirement"
            ));
        };
        if !active.outbound_to_rust.is_empty() || active.outbound_pending_bytes != 0 {
            return Err(format!(
                "M3 Java player-session generation {generation} retained {} outbound frames and {} bytes at retirement",
                active.outbound_to_rust.len(),
                active.outbound_pending_bytes,
            ));
        }
        if active.generation != generation || !active.rust_disconnected || !active.java_opened {
            return Err(format!(
                "M3 player-session state changed while retiring generation {generation}"
            ));
        }
        if state.deferred_inbound.contains_key(&generation)
            || state.deferred_generation_order.contains(&generation)
        {
            return Err(format!(
                "M3 disconnected generation {generation} retained deferred inbound packets at retirement"
            ));
        }
        let action_owner_disposition = finish_action_owner_after_session_close(
            &mut state,
            generation,
            terminal_server_stopped,
        )?;
        let active = state
            .active
            .remove(&generation)
            .expect("active session was validated above");
        state.inbound_bytes = state.inbound_bytes.saturating_sub(active.inbound_bytes);
        let completed = CompletedSession {
            generation,
            profile: active.profile,
            rust_packets_to_java: active.inbound_packet_count,
            java_packets_to_rust: active.outbound_packet_count,
            java_outbound_bytes: active.outbound_bytes,
        };
        record_completed_session(&mut state, completed)?;
        if action_owner_disposition == ClosedActionOwnerDisposition::ReleasedBeforeCommitDispatch {
            if let Err(error) = promote_deferred_inbound(&mut state) {
                state.failure = Some(error.clone());
                clear_inbound_queues(&mut state);
                return Err(error);
            }
        }
    }
    Ok(())
}

fn record_completed_session(
    state: &mut M3PlayerTransportState,
    completed: CompletedSession,
) -> Result<(), String> {
    state.completed_session_count = state
        .completed_session_count
        .checked_add(1)
        .ok_or_else(|| "M3 completed player-session counter overflowed".to_string())?;
    if state.retain_completed_session_details {
        state.completed_sessions.push(completed);
        let receipt = state
            .completed_sessions
            .last()
            .expect("the completed M3 session was just appended");
        print_completed_session(receipt);
    }
    Ok(())
}

fn print_completed_session(receipt: &CompletedSession) {
    println!(
        "RS_FABRIC_M3_RUST_PLAYER_SESSION_RETIRED generation={} uuid={} username={} rust_packets_to_java={} java_packets_to_rust={} java_outbound_bytes={} rust_disconnect=true java_close=true",
        receipt.generation,
        receipt.profile.uuid,
        receipt.profile.username,
        receipt.rust_packets_to_java,
        receipt.java_packets_to_rust,
        receipt.java_outbound_bytes,
    );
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

fn is_serverbound_play_keepalive(frame: &[u8]) -> bool {
    if !valid_frame(frame) {
        return false;
    }
    let Some((frame_length, payload_offset)) = decode_nonnegative_varint(frame, 0) else {
        return false;
    };
    let Some((packet_id, body_offset)) = decode_nonnegative_varint(frame, payload_offset) else {
        return false;
    };
    packet_id == KeepAliveC2s::ID as usize
        && payload_offset.saturating_add(frame_length) == frame.len()
        && frame.len().saturating_sub(body_offset) == std::mem::size_of::<u64>()
}

fn protocol_763_block_update_trace(frame: &[u8]) -> Option<BlockUpdateTrace> {
    if !valid_frame(frame) {
        return None;
    }
    let (_, payload_offset) = decode_nonnegative_varint(frame, 0)?;
    let (packet_id, mut offset) = decode_nonnegative_varint(frame, payload_offset)?;
    if packet_id != 10 || offset.checked_add(i64::BITS as usize / 8)? > frame.len() {
        return None;
    }
    let packed_position = i64::from_be_bytes(frame.get(offset..offset + 8)?.try_into().ok()?);
    offset += 8;
    let (state_id, end) = decode_nonnegative_varint(frame, offset)?;
    if end != frame.len() {
        return None;
    }
    Some(BlockUpdateTrace {
        x: (packed_position >> 38) as i32,
        y: (packed_position << 52 >> 52) as i32,
        z: (packed_position << 26 >> 38) as i32,
        state_id,
    })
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
    use super::{
        close_persistent_sessions_after_java_stop, confirm_action_abort_consumed,
        confirm_player_action_durable_world_receipt, confirm_player_action_world_snapshot,
        decode_nonnegative_varint, defer_inbound_packet, drain_session_rejections, encode_frame,
        encode_varint, enqueue_inbound_frame, enqueue_inbound_packet,
        ensure_backpressured_start_tracker_available, finish_action_owner_after_session_close,
        is_serverbound_play_keepalive, live_packet_replay_timing, mark_action_abort_dispatched,
        observe_deferred_action, observe_deferred_action_at, parse_max_active_sessions,
        parse_queue_drain_pause, parse_required_sessions, participant_force_failure_session_limit,
        player_session_tick_counts_match, poll_world_snapshot_before_action_deadline,
        promote_deferred_inbound, promote_deferred_inbound_at, protocol_763_block_update_trace,
        reject_player_action_session_before_dispatch, release_action_owner_after_dispatch,
        release_uncommitted_action_owner_after_session_close, require_player_action_world_receipt,
        take_next_inbound_keepalive, take_outbound_stream_chunk, valid_frame,
        world_snapshot_expectation, ActiveSession, AuthenticatedProfile, BlockUpdateTrace,
        ClosedActionOwnerDisposition, DeferredAction, M3PlayerActionObservation,
        M3PlayerTransportState, M3WorldCommitReceipt, M3WorldSnapshotExpectation,
        PendingJavaPacket, PlayerActionAbortAcknowledgement, MAX_OUTBOUND_BYTES_PER_LOOP,
        MAX_PROTOCOL_FRAME_BYTES, MAX_SESSION_QUEUE_BYTES, MAX_SESSION_QUEUE_FRAMES,
    };
    use super::{handle_rust_disconnect, transfer_java_packets_to_rust};
    use crate::java_bridge::JavaCallbackRuntime;
    use crate::m3_player_action::{
        M3PlayerActionResult, M3PlayerActionTracker, MAX_PLAYER_ACTION_AGE,
    };
    use crate::m3_world_snapshot::{M3PlayerActionWorldReceipt, M3WorldSnapshot};
    use bevy_app::App;
    use bevy_ecs::prelude::Entity;
    use std::{
        cell::RefCell,
        collections::VecDeque,
        net::{IpAddr, Ipv4Addr},
        time::{Duration, Instant},
    };
    use uuid::Uuid;
    use valence::client::Client;
    use valence::protocol::{
        packets::play::{
            keep_alive_c2s::KeepAliveC2s, player_action_c2s::PlayerAction, PlayerActionC2s,
        },
        BlockPos, Direction, Packet, VarInt,
    };

    fn transport_state_with_sessions(count: u64) -> M3PlayerTransportState {
        let mut state =
            M3PlayerTransportState::new(Some(count), count as usize, false, None, false, false);
        for generation in 1..=count {
            state.active.insert(
                generation,
                ActiveSession {
                    generation,
                    client_entity: Entity::PLACEHOLDER,
                    profile: AuthenticatedProfile {
                        uuid: Uuid::from_u128(generation as u128),
                        username: format!("Player{generation}"),
                        properties: Vec::new(),
                        remote_address: IpAddr::V4(Ipv4Addr::LOCALHOST),
                    },
                    java_opened: false,
                    rust_disconnected: false,
                    inbound_to_java: VecDeque::new(),
                    outbound_to_rust: VecDeque::new(),
                    inbound_bytes: 0,
                    outbound_pending_bytes: 0,
                    inbound_packet_count: 0,
                    outbound_packet_count: 0,
                    outbound_bytes: 0,
                },
            );
        }
        state
    }

    fn receipt_backpressure_state() -> M3PlayerTransportState {
        let mut state = transport_state_with_sessions(2);
        state.require_player_action_world_receipt = true;
        state.require_abort_consumption_acknowledgement = true;
        state.player_action_tracker = Some(
            M3PlayerActionTracker::new_with_world_receipt(
                Uuid::from_u128(101),
                Uuid::from_u128(102),
                M3PlayerActionResult::Air,
                true,
            )
            .unwrap(),
        );
        state
    }

    fn state_with_pending_abort_acknowledgement(
    ) -> (M3PlayerTransportState, PlayerActionAbortAcknowledgement) {
        let mut state = receipt_backpressure_state();
        let position = BlockPos::new(1, 70, 1);
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                10,
            ))),
        )
        .unwrap();
        let abort = observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::AbortDestroyBlock,
                position,
                11,
            ))),
        )
        .unwrap()
        .unwrap();
        let acknowledgement = abort.abort_acknowledgement.unwrap();
        mark_action_abort_dispatched(&mut state, acknowledgement).unwrap();
        (state, acknowledgement)
    }

    fn player_action_packet(
        action: PlayerAction,
        position: BlockPos,
        sequence: i32,
    ) -> PlayerActionC2s {
        PlayerActionC2s {
            action,
            position,
            direction: Direction::Up,
            sequence: VarInt(sequence),
        }
    }

    fn opened_java_session(generation: u64, client_entity: Entity) -> ActiveSession {
        ActiveSession {
            generation,
            client_entity,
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

    #[test]
    #[ignore = "requires the freshly built production bridge jar and JDK 17"]
    fn terminal_java_bridge_close_keeps_world_gate_then_rust_stop_drain_retires_sessions() {
        let bridge_jar = std::env::var_os("RS_FABRIC_TEST_BRIDGE_JAR")
            .map(std::path::PathBuf::from)
            .expect("RS_FABRIC_TEST_BRIDGE_JAR must name the exact freshly built bridge jar");
        let runtime = JavaCallbackRuntime::start_m3_session_bridge_for_test(&bridge_jar).unwrap();
        let owner_generation = 1_u64;
        let sibling_generation = 2_u64;
        let world_sequence = 77_u64;
        let owner_uuid = Uuid::from_u128(u128::from(owner_generation));
        let sibling_uuid = Uuid::from_u128(u128::from(sibling_generation));

        assert!(runtime
            .m3_open_player_session(
                owner_generation,
                &owner_uuid.to_string(),
                "Owner",
                "[]",
                "127.0.0.1",
            )
            .unwrap());
        assert!(runtime
            .m3_open_player_session(
                sibling_generation,
                &sibling_uuid.to_string(),
                "Sibling",
                "[]",
                "127.0.0.1",
            )
            .unwrap());
        assert!(runtime
            .test_begin_m3_player_action_durability_gate(owner_generation, world_sequence)
            .unwrap());
        assert!(runtime
            .test_publish_m3_player_packet(sibling_generation, &[2, 1, 2])
            .unwrap());

        // Mirror M3PlayerSessionBridge.close's ordered close request and terminal selector.
        assert!(runtime.m3_close_player_session(owner_generation).unwrap());
        assert!(runtime
            .test_finish_m3_player_session_after_server_stop(owner_generation, 0)
            .unwrap());
        assert_eq!(
            runtime.test_m3_player_session_generation().unwrap(),
            sibling_generation,
            "terminal close must retire only its Java generation"
        );
        assert!(
            runtime
                .m3_poll_player_packet(sibling_generation)
                .unwrap()
                .is_none(),
            "the sibling remains behind the unresolved world durability gate"
        );
        assert!(!runtime
            .test_release_m3_player_action_durability_gate(owner_generation, world_sequence + 1)
            .unwrap());

        // SERVER_STOPPED terminally closes every generation, not just the gate owner.
        assert!(runtime.m3_close_player_session(sibling_generation).unwrap());
        assert!(runtime
            .test_finish_m3_player_session_after_server_stop(sibling_generation, 0)
            .unwrap());
        assert_eq!(runtime.test_m3_player_session_generation().unwrap(), 0);
        assert!(runtime
            .m3_poll_player_packet(sibling_generation)
            .unwrap()
            .is_none());
        assert!(!runtime
            .test_release_m3_player_action_durability_gate(owner_generation, world_sequence + 1)
            .unwrap());

        let mut app = App::new();
        let (owner_client_bundle, mut owner_client) =
            valence::testing::create_mock_client("M3StopDrainOwner");
        let owner_client_entity = app.world_mut().spawn(owner_client_bundle).id();
        let (sibling_client_bundle, mut sibling_client) =
            valence::testing::create_mock_client("M3StopDrainSibling");
        let sibling_client_entity = app.world_mut().spawn(sibling_client_bundle).id();
        let mut transport = M3PlayerTransportState::new(None, 2, false, None, false, false);
        transport.active.insert(
            owner_generation,
            opened_java_session(owner_generation, owner_client_entity),
        );
        transport.active.insert(
            sibling_generation,
            opened_java_session(sibling_generation, sibling_client_entity),
        );
        app.insert_resource(transport);

        close_persistent_sessions_after_java_stop(&mut app, &runtime).unwrap();

        assert!(app.world().get::<Client>(owner_client_entity).is_none());
        assert!(app.world().get::<Client>(sibling_client_entity).is_none());
        let owner_disconnect = owner_client.collect_received();
        let sibling_disconnect = sibling_client.collect_received();
        owner_disconnect.assert_count::<valence::protocol::packets::play::DisconnectS2c>(1);
        sibling_disconnect.assert_count::<valence::protocol::packets::play::DisconnectS2c>(1);
        assert_eq!(owner_disconnect.0.len(), 1);
        assert_eq!(sibling_disconnect.0.len(), 1);
        println!(
            "RS_FABRIC_M3_TERMINAL_STOP_DRAIN_RUST_CLIENTS_DISCONNECTED clients=2 disconnect_packets=2"
        );
        let state = app.world().resource::<M3PlayerTransportState>();
        assert!(
            state.active.is_empty(),
            "Rust stop-drain must leave no active session handles"
        );
        assert_eq!(state.completed_session_count, 2);
        assert_eq!(state.outbound_pending_bytes, 0);
        assert_eq!(state.inbound_bytes, 0);
        assert_eq!(
            runtime
                .m3_player_session_closed_player_count(owner_generation)
                .unwrap(),
            None
        );
        assert_eq!(
            runtime
                .m3_player_session_closed_player_count(sibling_generation)
                .unwrap(),
            None
        );
        assert!(
            runtime
                .test_release_m3_player_action_durability_gate(owner_generation, world_sequence)
                .unwrap(),
            "only the exact world receipt may release the retained gate"
        );
        println!(
            "RS_FABRIC_M3_TERMINAL_STOP_DRAIN_JNI_TEST_PASS owner_generation={owner_generation} sibling_generation={sibling_generation} rust_completed_sessions={} exact_receipt_required=true",
            state.completed_session_count
        );
    }

    #[test]
    fn competing_start_is_queued_without_mutating_the_unresolved_owner_tracker() {
        let mut state = receipt_backpressure_state();
        let first_position = BlockPos::new(2, 70, 2);
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                first_position,
                10,
            ))),
        )
        .unwrap();
        state.action_owner_awaiting_receipt = true;

        ensure_backpressured_start_tracker_available(
            &state,
            2,
            Uuid::from_u128(2),
            Some(&DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                first_position,
                20,
            ))),
        )
        .unwrap();
        let frame = encode_frame(1, &[0x11]).unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            frame.clone(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                first_position,
                20,
            ))),
            Instant::now(),
        )
        .unwrap();

        assert_eq!(state.action_owner_generation, Some(1));
        assert_eq!(state.deferred_inbound[&2].len(), 1);
        assert!(state.active[&2].inbound_to_java.is_empty());
        assert!(state
            .player_action_tracker
            .as_ref()
            .unwrap()
            .has_unresolved_action());
    }

    #[test]
    fn backpressured_start_fails_closed_when_action_tracker_is_missing() {
        let mut state = transport_state_with_sessions(2);
        state.require_player_action_world_receipt = true;
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;

        let error = ensure_backpressured_start_tracker_available(
            &state,
            2,
            Uuid::from_u128(2),
            Some(&DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(2, 70, 2),
                20,
            ))),
        )
        .unwrap_err();

        assert_eq!(
            error,
            "M3 Rust player-action transaction rejected generation=2 uuid=00000000-0000-0000-0000-000000000002: M3 player-action tracker is unavailable during world-receipt backpressure"
        );
    }

    #[test]
    fn start_while_abort_consumption_is_pending_keeps_existing_generation_ordering() {
        let (state, _) = state_with_pending_abort_acknowledgement();
        assert!(!state
            .player_action_tracker
            .as_ref()
            .unwrap()
            .has_unresolved_action());

        ensure_backpressured_start_tracker_available(
            &state,
            2,
            Uuid::from_u128(2),
            Some(&DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(2, 70, 2),
                20,
            ))),
        )
        .unwrap();
    }

    fn durable_commit_receipt_for_snapshot(
        snapshot: &M3WorldSnapshot,
        revision: u64,
    ) -> M3WorldCommitReceipt {
        let action_receipt = snapshot.player_action_receipt().unwrap();
        let position = snapshot.position();
        M3WorldCommitReceipt::new(
            snapshot.world_id(),
            snapshot.epoch(),
            snapshot.idempotency_key(),
            snapshot.sequence(),
            revision,
            snapshot.dimension().to_owned(),
            position.0,
            position.1,
            position.2,
            action_receipt.before_block_id().to_owned(),
            action_receipt.before_block_state_id(),
            snapshot.block_id().to_owned(),
            snapshot.block_state_id(),
        )
        .unwrap()
    }

    #[test]
    fn simultaneous_sessions_stay_serialized_until_the_exact_durable_receipt_is_accepted() {
        let world_id = Uuid::from_u128(101);
        let epoch = Uuid::from_u128(102);
        let player_one = Uuid::from_u128(1);
        let position_one = BlockPos::new(1, 70, 2);
        let position_two = BlockPos::new(2, 70, 2);
        let mut state = receipt_backpressure_state();

        let start_one = observe_deferred_action(
            &mut state,
            1,
            player_one,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position_one,
                10,
            ))),
        )
        .unwrap()
        .unwrap();
        assert_eq!(state.action_owner_generation, Some(1));
        assert!(start_one.abort_acknowledgement.is_none());

        let first_frame = encode_frame(1, &[0x11]).unwrap();
        let second_frame = encode_frame(2, &[0x22]).unwrap();
        ensure_backpressured_start_tracker_available(
            &state,
            2,
            Uuid::from_u128(2),
            Some(&DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position_two,
                20,
            ))),
        )
        .unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            first_frame.clone(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position_two,
                20,
            ))),
            Instant::now(),
        )
        .unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            second_frame.clone(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position_two,
                21,
            ))),
            Instant::now(),
        )
        .unwrap();
        promote_deferred_inbound(&mut state).unwrap();
        assert_eq!(state.action_owner_generation, Some(1));
        assert_eq!(state.deferred_inbound[&2].len(), 2);
        assert!(state.active[&2].inbound_to_java.is_empty());

        let stop_one = observe_deferred_action(
            &mut state,
            1,
            player_one,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position_one,
                11,
            ))),
        )
        .unwrap()
        .unwrap();
        let expectation = stop_one.world_expectation.as_ref().unwrap();
        let same_owner_next_start = encode_frame(3, &[0x33]).unwrap();
        defer_inbound_packet(
            &mut state,
            1,
            same_owner_next_start.clone(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position_one,
                12,
            ))),
            Instant::now(),
        )
        .unwrap();
        assert!(state.action_owner_awaiting_receipt);
        assert!(!state.action_owner_commit_dispatched);
        assert_eq!(state.deferred_inbound[&1].len(), 1);
        let receipt = M3PlayerActionWorldReceipt::new(
            1,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
            "minecraft:glass".into(),
            21,
        )
        .unwrap();
        let snapshot = M3WorldSnapshot::new_at(
            world_id,
            epoch,
            Uuid::from_u128(103),
            1,
            1,
            player_one,
            "minecraft:overworld".into(),
            1,
            70,
            2,
            "minecraft:air".into(),
            0,
            receipt,
            Instant::now(),
        )
        .unwrap();

        state.action_owner_commit_dispatched = true;
        assert!(confirm_player_action_world_snapshot(&mut state, &snapshot).unwrap());
        assert_eq!(state.action_owner_generation, Some(1));
        assert_eq!(
            state.pending_durable_action_snapshot.as_ref(),
            Some(&snapshot)
        );
        assert_eq!(state.deferred_inbound[&2].len(), 2);
        assert!(state.active[&2].inbound_to_java.is_empty());

        let prior_epoch_receipt = M3WorldCommitReceipt::new(
            snapshot.world_id(),
            Uuid::from_u128(998),
            snapshot.idempotency_key(),
            snapshot.sequence().saturating_add(10),
            10,
            snapshot.dimension().to_owned(),
            snapshot.position().0,
            snapshot.position().1,
            snapshot.position().2,
            "minecraft:glass".to_owned(),
            21,
            snapshot.block_id().to_owned(),
            snapshot.block_state_id(),
        )
        .unwrap();
        assert!(
            !confirm_player_action_durable_world_receipt(&mut state, &prior_epoch_receipt).unwrap()
        );
        assert_eq!(state.action_owner_generation, Some(1));

        let mismatched = M3WorldCommitReceipt::new(
            snapshot.world_id(),
            snapshot.epoch(),
            Uuid::from_u128(999),
            snapshot.sequence(),
            1,
            snapshot.dimension().to_owned(),
            snapshot.position().0,
            snapshot.position().1,
            snapshot.position().2,
            "minecraft:glass".to_owned(),
            21,
            snapshot.block_id().to_owned(),
            snapshot.block_state_id(),
        )
        .unwrap();
        assert!(confirm_player_action_durable_world_receipt(&mut state, &mismatched).is_err());
        assert_eq!(state.action_owner_generation, Some(1));

        let first_durable_receipt = durable_commit_receipt_for_snapshot(&snapshot, 1);
        assert!(
            confirm_player_action_durable_world_receipt(&mut state, &first_durable_receipt)
                .unwrap()
        );
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(state.active[&2].inbound_to_java.len(), 2);
        assert_eq!(state.active[&2].inbound_to_java[0].frame, first_frame);
        assert_eq!(state.active[&2].inbound_to_java[1].frame, second_frame);
        assert!(state.active[&2].inbound_to_java[0]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|start|")));
        assert!(state.active[&2].inbound_to_java[1]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|stop|")));
        assert!(state.active[&2].inbound_to_java[1]
            .action_world_expectation
            .is_some());
        assert_eq!(state.deferred_inbound[&1].len(), 1);
        assert_eq!(state.deferred_generation_order.front(), Some(&1));
        assert_eq!(
            state.active[&2].inbound_bytes,
            first_frame.len() + second_frame.len()
        );
        assert_eq!(
            state.inbound_bytes,
            first_frame.len() + second_frame.len() + same_owner_next_start.len()
        );

        let second_expectation = state.active[&2].inbound_to_java[1]
            .action_world_expectation
            .as_ref()
            .unwrap();
        let second_receipt = M3PlayerActionWorldReceipt::new(
            1,
            second_expectation.operation_sequence(),
            second_expectation.idempotency_key(),
            second_expectation.start_packet_sequence(),
            second_expectation.completion_packet_sequence(),
            "minecraft:glass".into(),
            22,
        )
        .unwrap();
        let second_snapshot = M3WorldSnapshot::new_at(
            world_id,
            epoch,
            Uuid::from_u128(104),
            2,
            2,
            Uuid::from_u128(2),
            "minecraft:overworld".into(),
            2,
            70,
            2,
            "minecraft:air".into(),
            0,
            second_receipt,
            Instant::now(),
        )
        .unwrap();
        state.action_owner_commit_dispatched = true;
        assert!(confirm_player_action_world_snapshot(&mut state, &second_snapshot).unwrap());
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(
            state.pending_durable_action_snapshot.as_ref(),
            Some(&second_snapshot)
        );
        let second_durable_receipt = durable_commit_receipt_for_snapshot(&second_snapshot, 2);
        assert!(
            confirm_player_action_durable_world_receipt(&mut state, &second_durable_receipt)
                .unwrap()
        );
        assert_eq!(state.action_owner_generation, Some(1));
        assert!(state.deferred_inbound.is_empty());
        assert_eq!(state.active[&1].inbound_to_java.len(), 1);
        assert_eq!(
            state.active[&1].inbound_to_java[0].frame,
            same_owner_next_start
        );
        assert_eq!(state.active[&1].inbound_bytes, same_owner_next_start.len());
        assert_eq!(
            state.inbound_bytes,
            first_frame.len() + second_frame.len() + same_owner_next_start.len()
        );
    }

    #[test]
    fn receipt_promotion_preserves_inter_packet_spacing_for_deferred_frames() {
        let mut state = receipt_backpressure_state();
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(1, 70, 2),
                10,
            ))),
        )
        .unwrap();

        let ingress_origin = Instant::now();
        let later_ingress = ingress_origin + Duration::from_millis(1_750);
        let first_frame = encode_frame(1, &[0x11]).unwrap();
        let second_frame = encode_frame(2, &[0x22]).unwrap();
        defer_inbound_packet(&mut state, 2, first_frame.clone(), None, ingress_origin).unwrap();
        defer_inbound_packet(&mut state, 2, second_frame.clone(), None, later_ingress).unwrap();

        release_action_owner_after_dispatch(&mut state, 1, "test-receipt-release").unwrap();

        let promoted = &state.active[&2].inbound_to_java;
        assert_eq!(promoted.len(), 2);
        assert_eq!(promoted[0].frame, first_frame);
        assert_eq!(promoted[1].frame, second_frame);
        let first_dispatch = promoted[0].not_before.unwrap();
        let second_dispatch = promoted[1].not_before.unwrap();
        assert_eq!(
            second_dispatch.duration_since(first_dispatch),
            Duration::from_millis(1_750)
        );
    }

    #[test]
    fn deferred_start_then_live_stop_uses_the_live_ingress_time_after_release() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;
        let position = BlockPos::new(4, 70, 2);
        let ingress_origin = Instant::now();
        defer_inbound_packet(
            &mut state,
            2,
            encode_frame(1, &[0x11]).unwrap(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                40,
            ))),
            ingress_origin,
        )
        .unwrap();

        let replay_origin = ingress_origin + Duration::from_secs(30);
        state.action_owner_generation = None;
        state.action_owner_awaiting_receipt = false;
        promote_deferred_inbound_at(&mut state, replay_origin).unwrap();
        assert_eq!(state.action_owner_generation, Some(2));
        assert!(state.inbound_replay_clocks.contains_key(&2));

        let stop_received_at = replay_origin + Duration::from_millis(25);
        let (stop_observed_at, stop_not_before) =
            live_packet_replay_timing(&mut state, 2, stop_received_at);
        assert_eq!(stop_observed_at, stop_received_at);
        assert_eq!(stop_not_before, None);
        assert!(!state.inbound_replay_clocks.contains_key(&2));

        let stop = observe_deferred_action_at(
            &mut state,
            2,
            Uuid::from_u128(2),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position,
                41,
            ))),
            stop_observed_at,
        )
        .unwrap()
        .unwrap();
        assert!(stop.world_expectation.is_some());
        assert!(state.action_owner_awaiting_receipt);
        assert_eq!(stop_not_before, None);
    }

    #[test]
    fn ordinary_deferred_batch_does_not_shift_a_later_live_packet_into_the_future() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(1);
        let ingress_origin = Instant::now();
        defer_inbound_packet(
            &mut state,
            2,
            encode_frame(1, &[0x11]).unwrap(),
            None,
            ingress_origin,
        )
        .unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            encode_frame(2, &[0x22]).unwrap(),
            None,
            ingress_origin + Duration::from_millis(1_750),
        )
        .unwrap();

        let replay_origin = ingress_origin + Duration::from_secs(30);
        state.action_owner_generation = None;
        promote_deferred_inbound_at(&mut state, replay_origin).unwrap();
        let promoted = &state.active[&2].inbound_to_java;
        assert_eq!(promoted.len(), 2);
        assert_eq!(promoted[0].not_before, Some(replay_origin));
        assert_eq!(
            promoted[1]
                .not_before
                .unwrap()
                .duration_since(replay_origin),
            Duration::from_millis(1_750)
        );

        let live_received_at = replay_origin + Duration::from_millis(100);
        let (observed_at, not_before) = live_packet_replay_timing(&mut state, 2, live_received_at);
        assert_eq!(observed_at, live_received_at);
        assert_eq!(not_before, None);
        assert!(!state.inbound_replay_clocks.contains_key(&2));
        enqueue_inbound_frame(&mut state, 2, encode_frame(3, &[0x33]).unwrap()).unwrap();
        assert_eq!(state.active[&2].inbound_to_java[2].not_before, None);
    }

    #[test]
    fn deferred_action_age_excludes_receipt_queue_wait_and_preserves_client_spacing() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;
        let position = BlockPos::new(2, 70, 2);
        let ingress_origin = Instant::now();
        let stop_ingress = ingress_origin + Duration::from_millis(1_750);
        let first_frame = encode_frame(1, &[0x11]).unwrap();
        let second_frame = encode_frame(2, &[0x22]).unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            first_frame,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                20,
            ))),
            ingress_origin,
        )
        .unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            second_frame,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position,
                21,
            ))),
            stop_ingress,
        )
        .unwrap();

        // Simulate a 30-second durable receipt wait. The tracker uses the replay
        // origin plus the original client interval, not the time spent queued.
        let replay_origin = ingress_origin + Duration::from_secs(30);
        state.action_owner_generation = None;
        state.action_owner_awaiting_receipt = false;
        promote_deferred_inbound_at(&mut state, replay_origin).unwrap();

        assert_eq!(state.action_owner_generation, Some(2));
        let promoted = &state.active[&2].inbound_to_java;
        assert_eq!(promoted.len(), 2);
        assert!(promoted[0].action_world_expectation.is_none());
        assert!(promoted[1].action_world_expectation.is_some());
        assert_eq!(promoted[0].not_before, Some(replay_origin));
        assert_eq!(
            promoted[1]
                .not_before
                .unwrap()
                .duration_since(promoted[0].not_before.unwrap()),
            Duration::from_millis(1_750)
        );
    }

    #[test]
    fn deferred_expectation_age_restarts_at_replay_for_short_and_long_receipt_waits() {
        for receipt_wait in [Duration::from_millis(200), Duration::from_secs(7)] {
            let mut state = receipt_backpressure_state();
            state.action_owner_generation = Some(1);
            state.action_owner_awaiting_receipt = true;
            let position = BlockPos::new(2, 70, 2);
            let ingress_origin = Instant::now();
            defer_inbound_packet(
                &mut state,
                2,
                encode_frame(1, &[0x11]).unwrap(),
                Some(DeferredAction::BlockAction(player_action_packet(
                    PlayerAction::StartDestroyBlock,
                    position,
                    20,
                ))),
                ingress_origin,
            )
            .unwrap();
            defer_inbound_packet(
                &mut state,
                2,
                encode_frame(2, &[0x22]).unwrap(),
                Some(DeferredAction::BlockAction(player_action_packet(
                    PlayerAction::StopDestroyBlock,
                    position,
                    21,
                ))),
                ingress_origin + Duration::from_millis(100),
            )
            .unwrap();

            let replay_origin = ingress_origin + receipt_wait;
            state.action_owner_generation = None;
            state.action_owner_awaiting_receipt = false;
            promote_deferred_inbound_at(&mut state, replay_origin).unwrap();

            assert!(state.failure.is_none());
            let promoted = &state.active[&2].inbound_to_java;
            let expectation = promoted[1]
                .action_world_expectation
                .as_ref()
                .expect("STOP carries its world expectation");
            // The START-to-STOP pair is replayed at its client spacing from the replay origin, and the
            // STOP's world-receipt window starts when that replayed STOP is observed. The durable wait
            // is never charged against either window.
            let replayed_stop = replay_origin + Duration::from_millis(100);
            assert_eq!(
                expectation.deadline(),
                replayed_stop + crate::m3_player_action::MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE,
                "receipt wait {receipt_wait:?} must not age the replayed action"
            );
        }
    }

    #[test]
    fn deferred_actions_of_a_session_disconnected_during_the_wait_are_discarded() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;
        let position = BlockPos::new(2, 70, 2);
        let ingress_origin = Instant::now();
        defer_inbound_packet(
            &mut state,
            2,
            encode_frame(1, &[0x11]).unwrap(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                20,
            ))),
            ingress_origin,
        )
        .unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            encode_frame(2, &[0x22]).unwrap(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position,
                21,
            ))),
            ingress_origin + Duration::from_millis(100),
        )
        .unwrap();

        // The disconnect path discards the generation's deferred frames before the owner is released.
        assert_eq!(super::discard_deferred_generation(&mut state, 2), 2);
        state.action_owner_generation = None;
        state.action_owner_awaiting_receipt = false;
        promote_deferred_inbound_at(&mut state, ingress_origin + Duration::from_secs(7)).unwrap();

        assert!(state.failure.is_none());
        assert_eq!(state.action_owner_generation, None);
        assert!(state.active[&2].inbound_to_java.is_empty());
        assert!(state.deferred_inbound.is_empty());
    }

    #[test]
    fn deferred_action_replay_still_rejects_a_client_pair_older_than_its_deadline() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;
        let position = BlockPos::new(2, 70, 2);
        let ingress_origin = Instant::now();
        let start_frame = encode_frame(1, &[0x11]).unwrap();
        let stop_frame = encode_frame(2, &[0x22]).unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            start_frame,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                20,
            ))),
            ingress_origin,
        )
        .unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            stop_frame,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position,
                21,
            ))),
            ingress_origin + MAX_PLAYER_ACTION_AGE + Duration::from_nanos(1),
        )
        .unwrap();

        state.action_owner_generation = None;
        state.action_owner_awaiting_receipt = false;
        promote_deferred_inbound_at(&mut state, ingress_origin + Duration::from_secs(30)).unwrap();

        // The transport no longer halts for a waiting pair that outlived its age bound. It rejects
        // only that session; its replayed START and deferred completion are not dispatched.
        assert!(state.failure.is_none());
        assert_eq!(
            state.session_rejections,
            VecDeque::from([(2, "start-to-completion-exceeded-age")])
        );
        assert!(state.deferred_inbound.is_empty());
        // The rejected session's replayed START was already queued with its permit. No START of a
        // rejected session may remain queued for transfer to Java.
        assert!(state.active[&2].inbound_to_java.is_empty());
        assert_eq!(state.active[&2].inbound_bytes, 0);
    }

    /// Spawns one mock Valence client per generation and binds its entity into that session.
    /// The returned handles keep each mock connection alive for the test.
    fn bind_mock_clients(
        app: &mut App,
        state: &mut M3PlayerTransportState,
        generations: &[u64],
    ) -> Vec<valence::testing::MockClientHelper> {
        generations
            .iter()
            .map(|generation| {
                let (bundle, helper) =
                    valence::testing::create_mock_client(format!("M3Expiry{generation}"));
                let entity = app.world_mut().spawn(bundle).id();
                state
                    .active
                    .get_mut(generation)
                    .expect("test session must exist")
                    .client_entity = entity;
                helper
            })
            .collect()
    }

    fn block_action(
        action: PlayerAction,
        position: BlockPos,
        sequence: i32,
    ) -> Option<DeferredAction> {
        Some(DeferredAction::BlockAction(player_action_packet(
            action, position, sequence,
        )))
    }

    #[test]
    fn durable_rejection_of_an_expired_stop_cancels_its_receipt_before_the_deadline_check() {
        // In the durable configuration the STOP's expectation deadline is its world-receipt
        // deadline. Rejecting the session at registration must drop that receipt; otherwise the
        // next deadline check reports an unread result and halts the whole transport.
        let mut app = App::new();
        let mut state = receipt_backpressure_state();
        let _clients = bind_mock_clients(&mut app, &mut state, &[1]);
        let position = BlockPos::new(2, 70, 2);
        let started_at = Instant::now();
        observe_deferred_action_at(
            &mut state,
            1,
            Uuid::from_u128(1),
            block_action(PlayerAction::StartDestroyBlock, position, 10),
            started_at,
        )
        .unwrap();
        let stop = observe_deferred_action_at(
            &mut state,
            1,
            Uuid::from_u128(1),
            block_action(PlayerAction::StopDestroyBlock, position, 11),
            started_at + Duration::from_millis(10),
        )
        .unwrap()
        .expect("durable STOP is dispatched with a world expectation");
        let receipt_deadline = stop
            .world_expectation
            .as_ref()
            .expect("durable STOP registers a world expectation")
            .deadline();
        app.insert_resource(state);

        // The tick gate reports SessionRejected once the expectation's deadline has passed.
        reject_player_action_session_before_dispatch(
            &mut app,
            1,
            "expectation-expired-before-dispatch",
        )
        .unwrap();

        let deadline_check = app
            .world_mut()
            .resource_mut::<M3PlayerTransportState>()
            .player_action_tracker
            .as_mut()
            .expect("durable tracker")
            .check_deadline(receipt_deadline + Duration::from_millis(1));
        assert!(
            deadline_check.is_ok(),
            "a rejected session's expired receipt must not halt the transport: {deadline_check:?}"
        );
    }

    #[test]
    fn stop_or_abort_past_its_start_bound_rejects_only_its_session() {
        for completion in [
            PlayerAction::StopDestroyBlock,
            PlayerAction::AbortDestroyBlock,
        ] {
            let mut state = receipt_backpressure_state();
            let position = BlockPos::new(4, 70, 4);
            let started_at = Instant::now();
            observe_deferred_action_at(
                &mut state,
                1,
                Uuid::from_u128(1),
                block_action(PlayerAction::StartDestroyBlock, position, 10),
                started_at,
            )
            .unwrap();
            let late = started_at + MAX_PLAYER_ACTION_AGE + Duration::from_nanos(1);

            let outcome = observe_deferred_action_at(
                &mut state,
                1,
                Uuid::from_u128(1),
                block_action(completion, position, 11),
                late,
            );

            let outcome_error = outcome.as_ref().err().cloned();
            assert!(
                outcome.is_ok(),
                "{completion:?} past the START bound must not fail the transport: {outcome_error:?}"
            );
            assert!(
                outcome.unwrap().is_none(),
                "the late completion must not be dispatched"
            );
            assert!(state.failure.is_none());
            assert_eq!(
                state.session_rejections,
                VecDeque::from([(1, "unmatched-start-expired")])
            );
            assert!(
                state
                    .player_action_tracker
                    .as_mut()
                    .expect("durable tracker")
                    .check_deadline(late)
                    .is_ok(),
                "the expired START must leave the tracker usable"
            );
        }
    }

    #[test]
    fn rejected_session_drops_its_queued_start_before_transfer_can_forward_it() {
        let mut app = App::new();
        let mut state = receipt_backpressure_state();
        let _clients = bind_mock_clients(&mut app, &mut state, &[1]);
        let position = BlockPos::new(5, 70, 5);
        let started_at = Instant::now();
        let start = observe_deferred_action_at(
            &mut state,
            1,
            Uuid::from_u128(1),
            block_action(PlayerAction::StartDestroyBlock, position, 10),
            started_at,
        )
        .unwrap();
        enqueue_inbound_packet(
            &mut state,
            1,
            encode_frame(10, &[0x11]).unwrap(),
            start,
            None,
        )
        .unwrap();
        assert_eq!(state.active[&1].inbound_to_java.len(), 1);
        app.insert_resource(state);
        app.world_mut()
            .resource_mut::<M3PlayerTransportState>()
            .session_rejections
            .push_back((1, "unmatched-start-expired"));

        drain_session_rejections(&mut app).unwrap();

        let state = app.world().resource::<M3PlayerTransportState>();
        assert!(
            state.active[&1].inbound_to_java.is_empty(),
            "no START of a rejected session may stay queued for transfer to Java"
        );
        assert_eq!(state.active[&1].inbound_bytes, 0);
        assert_eq!(state.inbound_bytes, 0);
        assert!(state.failure.is_none());
    }

    #[test]
    fn other_session_keeps_running_after_a_durable_stop_is_rejected() {
        let mut app = App::new();
        let mut state = receipt_backpressure_state();
        let clients = bind_mock_clients(&mut app, &mut state, &[1, 2]);
        let rejected_entity = state.active[&1].client_entity;
        let sibling_entity = state.active[&2].client_entity;
        let position = BlockPos::new(6, 70, 6);
        let sibling_position = BlockPos::new(7, 70, 7);
        let started_at = Instant::now();
        // Session 1 owns the world action through a durable STOP whose receipt is pending.
        observe_deferred_action_at(
            &mut state,
            1,
            Uuid::from_u128(1),
            block_action(PlayerAction::StartDestroyBlock, position, 10),
            started_at,
        )
        .unwrap();
        let stop = observe_deferred_action_at(
            &mut state,
            1,
            Uuid::from_u128(1),
            block_action(PlayerAction::StopDestroyBlock, position, 11),
            started_at + Duration::from_millis(10),
        )
        .unwrap()
        .expect("durable STOP is dispatched with a world expectation");
        let receipt_deadline = stop
            .world_expectation
            .as_ref()
            .expect("durable STOP registers a world expectation")
            .deadline();
        // Session 2's START waits behind session 1's receipt.
        defer_inbound_packet(
            &mut state,
            2,
            encode_frame(20, &[0x22]).unwrap(),
            block_action(PlayerAction::StartDestroyBlock, sibling_position, 20),
            started_at + Duration::from_millis(20),
        )
        .unwrap();
        app.insert_resource(state);

        reject_player_action_session_before_dispatch(
            &mut app,
            1,
            "expectation-expired-before-dispatch",
        )
        .unwrap();
        {
            let mut state = app.world_mut().resource_mut::<M3PlayerTransportState>();
            assert!(
                state
                    .player_action_tracker
                    .as_mut()
                    .expect("durable tracker")
                    .check_deadline(receipt_deadline + Duration::from_millis(1))
                    .is_ok(),
                "rejecting session 1 must not leave its receipt to halt the transport"
            );
            release_uncommitted_action_owner_after_session_close(&mut state, 1).unwrap();
            promote_deferred_inbound(&mut state).unwrap();
        }

        let state = app.world().resource::<M3PlayerTransportState>();
        assert!(state.failure.is_none());
        assert!(app.world().get::<Client>(rejected_entity).is_none());
        assert!(app.world().get::<Client>(sibling_entity).is_some());
        assert!(state.active.contains_key(&2));
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(state.active[&2].inbound_to_java.len(), 1);
        drop(clients);
    }

    #[test]
    #[ignore = "requires the freshly built production bridge jar and JDK 17"]
    fn registration_rejection_mid_pass_does_not_halt_java_output_or_the_unaffected_session() {
        let bridge_jar = std::env::var_os("RS_FABRIC_TEST_BRIDGE_JAR")
            .map(std::path::PathBuf::from)
            .expect("RS_FABRIC_TEST_BRIDGE_JAR must name the exact freshly built bridge jar");
        let runtime = JavaCallbackRuntime::start_m3_session_bridge_for_test(&bridge_jar).unwrap();
        let rejected_generation = 1_u64;
        let sibling_generation = 2_u64;
        let rejected_uuid = Uuid::from_u128(u128::from(rejected_generation));
        let sibling_uuid = Uuid::from_u128(u128::from(sibling_generation));
        assert!(runtime
            .m3_open_player_session(
                rejected_generation,
                &rejected_uuid.to_string(),
                "Rejected",
                "[]",
                "127.0.0.1",
            )
            .unwrap());
        assert!(runtime
            .m3_open_player_session(
                sibling_generation,
                &sibling_uuid.to_string(),
                "Sibling",
                "[]",
                "127.0.0.1",
            )
            .unwrap());
        // Java output is pending for both sessions in the pass that rejects the first one.
        assert!(runtime
            .test_publish_m3_player_packet(rejected_generation, &[2, 1, 2])
            .unwrap());
        assert!(runtime
            .test_publish_m3_player_packet(sibling_generation, &[2, 1, 2])
            .unwrap());

        let mut app = App::new();
        let (rejected_bundle, _rejected_client) =
            valence::testing::create_mock_client("M3RegistrationRejected");
        let rejected_entity = app.world_mut().spawn(rejected_bundle).id();
        let (sibling_bundle, _sibling_client) =
            valence::testing::create_mock_client("M3RegistrationSibling");
        let sibling_entity = app.world_mut().spawn(sibling_bundle).id();
        let mut transport = M3PlayerTransportState::new(None, 2, false, None, false, false);
        transport.active.insert(
            rejected_generation,
            opened_java_session(rejected_generation, rejected_entity),
        );
        transport.active.insert(
            sibling_generation,
            opened_java_session(sibling_generation, sibling_entity),
        );
        app.insert_resource(transport);

        // This is the SessionRejected arm of transfer_rust_packets_to_java: the client is removed
        // during the transfer, after the disconnect sweep has already run in this pass.
        reject_player_action_session_before_dispatch(
            &mut app,
            rejected_generation,
            "expectation-expired-before-dispatch",
        )
        .unwrap();
        // The same pass then transfers Java output. The rejected client is gone, so this must not
        // write to it or halt the transport.
        transfer_java_packets_to_rust(&mut app, &runtime).expect(
            "a session rejected during transfer must not halt Java output in the same pass",
        );
        // The next pass closes the rejected generation. The unaffected sibling keeps running.
        handle_rust_disconnect(&mut app, &runtime).unwrap();
        transfer_java_packets_to_rust(&mut app, &runtime).unwrap();

        let state = app.world().resource::<M3PlayerTransportState>();
        assert!(state.failure.is_none());
        assert!(state.active[&rejected_generation].rust_disconnected);
        assert!(!state.active[&sibling_generation].rust_disconnected);
        assert!(app.world().get::<Client>(sibling_entity).is_some());
        assert!(
            runtime
                .m3_poll_player_packet(sibling_generation)
                .unwrap()
                .is_none(),
            "the unaffected session's pending Java output was transferred"
        );
    }

    #[test]
    fn earlier_generation_waits_until_later_generation_abort_is_consumed_by_java() {
        let mut state = receipt_backpressure_state();
        let generation_two_player = Uuid::from_u128(2);
        let generation_two_position = BlockPos::new(6, 70, 2);
        observe_deferred_action(
            &mut state,
            2,
            generation_two_player,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                generation_two_position,
                20,
            ))),
        )
        .unwrap();
        assert_eq!(state.action_owner_generation, Some(2));

        let earlier_generation_frame = encode_frame(1, &[0x11]).unwrap();
        defer_inbound_packet(
            &mut state,
            1,
            earlier_generation_frame.clone(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(5, 70, 2),
                10,
            ))),
            Instant::now(),
        )
        .unwrap();

        let abort = observe_deferred_action(
            &mut state,
            2,
            generation_two_player,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::AbortDestroyBlock,
                generation_two_position,
                21,
            ))),
        )
        .unwrap()
        .unwrap();
        let acknowledgement = abort.abort_acknowledgement.unwrap();
        assert_eq!(acknowledgement.generation, 2);

        mark_action_abort_dispatched(&mut state, acknowledgement).unwrap();
        assert_eq!(state.action_owner_generation, Some(2));
        assert!(state.active[&1].inbound_to_java.is_empty());
        assert_eq!(state.deferred_inbound[&1].len(), 1);
        assert!(state.pending_action_abort_acknowledgement.is_some());

        let mismatched_acknowledgement = PlayerActionAbortAcknowledgement {
            operation_sequence: acknowledgement.operation_sequence + 1,
            ..acknowledgement
        };
        assert!(confirm_action_abort_consumed(&mut state, mismatched_acknowledgement).is_err());
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(state.deferred_inbound[&1].len(), 1);

        confirm_action_abort_consumed(&mut state, acknowledgement).unwrap();
        assert_eq!(state.action_owner_generation, Some(1));
        assert!(state.deferred_inbound.is_empty());
        assert_eq!(state.active[&1].inbound_to_java.len(), 1);
        assert_eq!(
            state.active[&1].inbound_to_java[0].frame,
            earlier_generation_frame
        );
        assert!(state.active[&1].inbound_to_java[0]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|start|")));
    }

    #[test]
    fn deferred_abort_batch_waits_for_java_abort_dispatch_before_observing_next_action() {
        let mut state = receipt_backpressure_state();
        // Seed only the transport owner: this test covers batch dispatch order,
        // not a prior action receipt in the shared tracker.
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;
        let position_one = BlockPos::new(2, 70, 2);
        let position_two = BlockPos::new(3, 70, 3);
        let ingress_origin = Instant::now();
        let deferred_actions = [
            (PlayerAction::StartDestroyBlock, position_one, 20),
            (PlayerAction::AbortDestroyBlock, position_one, 21),
            (PlayerAction::StartDestroyBlock, position_two, 22),
            (PlayerAction::StopDestroyBlock, position_two, 23),
        ];
        for (index, (action, position, sequence)) in deferred_actions.into_iter().enumerate() {
            defer_inbound_packet(
                &mut state,
                2,
                encode_frame(index as i32 + 1, &[sequence as u8]).unwrap(),
                Some(DeferredAction::BlockAction(player_action_packet(
                    action, position, sequence,
                ))),
                ingress_origin + Duration::from_millis(index as u64),
            )
            .unwrap();
        }

        release_action_owner_after_dispatch(&mut state, 1, "test-prior-receipt").unwrap();
        let promoted = &state.active[&2].inbound_to_java;
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(promoted.len(), 2);
        assert!(promoted[0]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|start|")));
        let abort_acknowledgement = promoted[1].abort_acknowledgement.unwrap();
        assert_eq!(state.deferred_inbound[&2].len(), 2);

        mark_action_abort_dispatched(&mut state, abort_acknowledgement).unwrap();
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(state.deferred_inbound[&2].len(), 2);
        confirm_action_abort_consumed(&mut state, abort_acknowledgement).unwrap();
        let promoted = &state.active[&2].inbound_to_java;
        assert_eq!(promoted.len(), 4);
        assert!(promoted[2]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|start|")));
        assert!(promoted[3]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|stop|")));
        assert!(promoted[3].action_world_expectation.is_some());
        assert!(state.deferred_inbound.is_empty());
    }

    #[test]
    fn deferred_action_generations_take_turns_after_each_durable_receipt() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(99);
        state.action_owner_awaiting_receipt = true;
        let position_one = BlockPos::new(1, 70, 1);
        let position_two = BlockPos::new(2, 70, 2);
        let position_two_next = BlockPos::new(3, 70, 3);
        for (generation, actions) in [
            (
                2,
                vec![
                    (PlayerAction::StartDestroyBlock, position_two, 20),
                    (PlayerAction::StopDestroyBlock, position_two, 21),
                    (PlayerAction::StartDestroyBlock, position_two_next, 22),
                    (PlayerAction::StopDestroyBlock, position_two_next, 23),
                ],
            ),
            (
                1,
                vec![
                    (PlayerAction::StartDestroyBlock, position_one, 10),
                    (PlayerAction::StopDestroyBlock, position_one, 11),
                ],
            ),
        ] {
            for (index, (action, position, sequence)) in actions.into_iter().enumerate() {
                defer_inbound_packet(
                    &mut state,
                    generation,
                    encode_frame(index as i32 + 1, &[sequence as u8]).unwrap(),
                    Some(DeferredAction::BlockAction(player_action_packet(
                        action, position, sequence,
                    ))),
                    Instant::now(),
                )
                .unwrap();
            }
        }

        release_action_owner_after_dispatch(&mut state, 99, "test-initial-slot").unwrap();
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(
            state
                .deferred_generation_order
                .iter()
                .copied()
                .collect::<Vec<_>>(),
            vec![1, 2]
        );
        let first_expectation = state.active[&2].inbound_to_java[1]
            .action_world_expectation
            .as_ref()
            .unwrap();
        let world_id = Uuid::from_u128(101);
        let epoch = Uuid::from_u128(102);
        let first_receipt = M3PlayerActionWorldReceipt::new(
            1,
            first_expectation.operation_sequence(),
            first_expectation.idempotency_key(),
            first_expectation.start_packet_sequence(),
            first_expectation.completion_packet_sequence(),
            "minecraft:glass".into(),
            21,
        )
        .unwrap();
        let first_snapshot = M3WorldSnapshot::new_at(
            world_id,
            epoch,
            Uuid::from_u128(103),
            1,
            2,
            Uuid::from_u128(2),
            "minecraft:overworld".into(),
            2,
            70,
            2,
            "minecraft:air".into(),
            0,
            first_receipt,
            Instant::now(),
        )
        .unwrap();

        state.action_owner_commit_dispatched = true;
        assert!(confirm_player_action_world_snapshot(&mut state, &first_snapshot).unwrap());
        assert_eq!(state.action_owner_generation, Some(2));
        assert_eq!(
            state.pending_durable_action_snapshot.as_ref(),
            Some(&first_snapshot)
        );
        assert_eq!(state.deferred_inbound[&1].len(), 2);
        assert!(state.active[&1].inbound_to_java.is_empty());
        let first_durable_receipt = durable_commit_receipt_for_snapshot(&first_snapshot, 1);
        assert!(
            confirm_player_action_durable_world_receipt(&mut state, &first_durable_receipt)
                .unwrap()
        );
        assert_eq!(state.action_owner_generation, Some(1));
        assert!(state.active[&1].inbound_to_java[1]
            .action_world_expectation
            .is_some());
        assert_eq!(
            state
                .deferred_generation_order
                .iter()
                .copied()
                .collect::<Vec<_>>(),
            vec![2]
        );
    }

    #[test]
    fn keepalive_bypass_removes_only_exact_replies_and_keeps_queue_accounting_balanced() {
        let mut state = receipt_backpressure_state();
        let first_frame = encode_frame(1, &[0x11]).unwrap();
        let keepalive_frame = encode_frame(KeepAliveC2s::ID, &42_u64.to_be_bytes()).unwrap();
        let last_frame = encode_frame(2, &[0x22]).unwrap();
        assert!(is_serverbound_play_keepalive(&keepalive_frame));
        assert!(!is_serverbound_play_keepalive(
            &encode_frame(KeepAliveC2s::ID, &[0; 7]).unwrap()
        ));
        assert!(!is_serverbound_play_keepalive(
            &encode_frame(1, &[0; 8]).unwrap()
        ));
        enqueue_inbound_frame(&mut state, 2, first_frame.clone()).unwrap();
        enqueue_inbound_frame(&mut state, 2, keepalive_frame.clone()).unwrap();
        enqueue_inbound_frame(&mut state, 2, last_frame.clone()).unwrap();
        let queued_bytes = first_frame.len() + keepalive_frame.len() + last_frame.len();
        assert_eq!(state.inbound_bytes, queued_bytes);

        let keepalive = take_next_inbound_keepalive(&mut state, 2).unwrap();
        assert_eq!(keepalive.frame, keepalive_frame);
        assert_eq!(state.active[&2].inbound_to_java.len(), 2);
        assert_eq!(state.active[&2].inbound_to_java[0].frame, first_frame);
        assert_eq!(state.active[&2].inbound_to_java[1].frame, last_frame);
        assert_eq!(state.active[&2].inbound_bytes, state.inbound_bytes);
        assert_eq!(
            state.inbound_bytes,
            state.active[&2].inbound_to_java[0].frame.len()
                + state.active[&2].inbound_to_java[1].frame.len()
        );
        assert_eq!(state.active[&2].inbound_packet_count, 3);
    }

    #[test]
    fn confirmed_close_cancels_an_owner_that_never_dispatched_its_commit() {
        let mut state = receipt_backpressure_state();
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(1, 70, 1),
                10,
            ))),
        )
        .unwrap();
        assert_eq!(state.action_owner_generation, Some(1));
        assert!(release_uncommitted_action_owner_after_session_close(&mut state, 1).unwrap());
        assert_eq!(state.action_owner_generation, None);

        observe_deferred_action(
            &mut state,
            2,
            Uuid::from_u128(2),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(2, 70, 2),
                20,
            ))),
        )
        .unwrap();
        assert_eq!(state.action_owner_generation, Some(2));
    }

    #[test]
    fn confirmed_close_cancels_a_pending_non_mutating_abort_acknowledgement() {
        let mut state = receipt_backpressure_state();
        let player = Uuid::from_u128(1);
        let position = BlockPos::new(1, 70, 1);
        observe_deferred_action(
            &mut state,
            1,
            player,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                10,
            ))),
        )
        .unwrap();
        let abort = observe_deferred_action(
            &mut state,
            1,
            player,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::AbortDestroyBlock,
                position,
                11,
            ))),
        )
        .unwrap()
        .unwrap();
        let acknowledgement = abort.abort_acknowledgement.unwrap();
        mark_action_abort_dispatched(&mut state, acknowledgement).unwrap();
        assert!(state.pending_action_abort_acknowledgement.is_some());

        // Retirement calls this only after Java confirms this exact generation closed.
        assert!(release_uncommitted_action_owner_after_session_close(&mut state, 1).unwrap());
        assert_eq!(state.action_owner_generation, None);
        assert!(state.pending_action_abort_acknowledgement.is_none());
    }

    #[test]
    fn delayed_exact_abort_ack_after_disconnect_uses_close_confirmation_deadline() {
        let (mut state, acknowledgement) = state_with_pending_abort_acknowledgement();
        let now = Instant::now();
        let pending = state
            .pending_action_abort_acknowledgement
            .as_mut()
            .expect("ABORT dispatch must await Java consumption");
        pending.deadline = now - Duration::from_secs(1);
        pending.disconnect_close_deadline =
            Some(now + super::ACTION_ABORT_CLOSE_CONFIRMATION_TIMEOUT);

        confirm_action_abort_consumed(&mut state, acknowledgement).unwrap();

        assert!(state.pending_action_abort_acknowledgement.is_none());
        assert_eq!(state.action_owner_generation, None);
    }

    #[test]
    fn abort_ack_after_disconnect_close_confirmation_deadline_remains_fail_closed() {
        let (mut state, acknowledgement) = state_with_pending_abort_acknowledgement();
        let now = Instant::now();
        let pending = state
            .pending_action_abort_acknowledgement
            .as_mut()
            .expect("ABORT dispatch must await Java consumption");
        pending.deadline = now - Duration::from_secs(2);
        pending.disconnect_close_deadline = Some(now - Duration::from_secs(1));

        let error = confirm_action_abort_consumed(&mut state, acknowledgement).unwrap_err();

        assert!(error.contains("Java did not confirm the disconnected generation closed"));
        assert_eq!(state.action_owner_generation, Some(1));
        assert_eq!(
            state
                .pending_action_abort_acknowledgement
                .map(|pending| pending.expected),
            Some(acknowledgement)
        );
    }

    #[test]
    fn confirmed_close_keeps_fail_closed_ownership_after_commit_dispatch_without_receipt() {
        let mut state = receipt_backpressure_state();
        let position = BlockPos::new(1, 70, 1);
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                10,
            ))),
        )
        .unwrap();
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StopDestroyBlock,
                position,
                11,
            ))),
        )
        .unwrap();
        state.action_owner_commit_dispatched = true;

        let error =
            release_uncommitted_action_owner_after_session_close(&mut state, 1).unwrap_err();
        assert!(
            error.contains("after Java dispatch without a durable receipt"),
            "{error}"
        );
        assert_eq!(state.action_owner_generation, Some(1));
        let next_start_error = observe_deferred_action(
            &mut state,
            2,
            Uuid::from_u128(2),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(2, 70, 2),
                20,
            ))),
        )
        .err()
        .unwrap();
        assert!(
            next_start_error.contains("before the prior action completed"),
            "{next_start_error}"
        );
    }

    #[test]
    fn the_transport_adopts_the_launched_java_durable_commit_policy() {
        struct Java(bool);
        impl super::M3DurableCommitPolicy for Java {
            fn m3_player_action_durable_commit(&self) -> bool {
                self.0
            }
        }
        for durable in [false, true] {
            let mut state = receipt_backpressure_state();
            state.durable_world_commit = !durable;
            super::adopt_durable_commit_policy(&mut state, &Java(durable));
            assert_eq!(state.durable_world_commit, durable);
        }
    }

    #[test]
    fn non_durable_profile_close_after_its_live_world_receipt_is_not_refused() {
        let mut state = receipt_backpressure_state();
        state.durable_world_commit = false;
        let position = BlockPos::new(1, 70, 2);
        let mut stop = None;
        for (action, sequence) in [
            (PlayerAction::StartDestroyBlock, 10),
            (PlayerAction::StopDestroyBlock, 11),
        ] {
            stop = observe_deferred_action(
                &mut state,
                1,
                Uuid::from_u128(1),
                Some(DeferredAction::BlockAction(player_action_packet(
                    action, position, sequence,
                ))),
            )
            .unwrap();
        }
        let expectation = stop.unwrap().world_expectation.unwrap();
        let snapshot = M3WorldSnapshot::new_at(
            Uuid::from_u128(101),
            Uuid::from_u128(102),
            Uuid::from_u128(103),
            1,
            1,
            Uuid::from_u128(1),
            "minecraft:overworld".into(),
            1,
            70,
            2,
            "minecraft:air".into(),
            0,
            M3PlayerActionWorldReceipt::new(
                1,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
                "minecraft:glass".into(),
                21,
            )
            .unwrap(),
            Instant::now(),
        )
        .unwrap();
        state.action_owner_commit_dispatched = true;
        assert!(confirm_player_action_world_snapshot(&mut state, &snapshot).unwrap());

        assert_eq!(
            finish_action_owner_after_session_close(&mut state, 1, false).unwrap(),
            ClosedActionOwnerDisposition::None
        );
        assert_eq!(state.action_owner_generation, None);
        assert!(state.pending_durable_action_snapshot.is_none());
    }

    #[test]
    fn terminal_server_stop_retires_session_without_releasing_pending_world_action_gate() {
        let mut state = receipt_backpressure_state();
        let generation = 1;
        let receipt = M3PlayerActionWorldReceipt::new(
            1,
            1,
            Uuid::from_u128(104),
            1,
            2,
            "minecraft:glass".into(),
            21,
        )
        .unwrap();
        let snapshot = M3WorldSnapshot::new_at(
            Uuid::from_u128(101),
            Uuid::from_u128(102),
            Uuid::from_u128(103),
            24,
            generation,
            Uuid::from_u128(generation.into()),
            "minecraft:overworld".into(),
            1,
            70,
            2,
            "minecraft:air".into(),
            0,
            receipt,
            Instant::now(),
        )
        .unwrap();
        state.action_owner_generation = Some(generation);
        state.action_owner_awaiting_receipt = true;
        state.action_owner_commit_dispatched = true;
        state.pending_durable_action_snapshot = Some(snapshot.clone());

        assert!(finish_action_owner_after_session_close(&mut state, generation, false).is_err());
        assert_eq!(
            finish_action_owner_after_session_close(&mut state, generation, true).unwrap(),
            ClosedActionOwnerDisposition::PreservedPendingDurability
        );
        assert_eq!(state.action_owner_generation, Some(generation));
        assert!(state.action_owner_awaiting_receipt);
        assert!(state.action_owner_commit_dispatched);
        assert_eq!(
            state.pending_durable_action_snapshot.as_ref(),
            Some(&snapshot)
        );

        state.active.remove(&generation);
        assert!(!state.active.contains_key(&generation));
        assert_eq!(state.action_owner_generation, Some(generation));
        assert_eq!(
            state.pending_durable_action_snapshot.as_ref(),
            Some(&snapshot)
        );
    }

    #[test]
    fn abort_keeps_backpressure_until_java_consumes_its_packet() {
        let mut state = receipt_backpressure_state();
        let player_one = Uuid::from_u128(1);
        let position = BlockPos::new(1, 70, 2);
        observe_deferred_action(
            &mut state,
            1,
            player_one,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                10,
            ))),
        )
        .unwrap();
        let abort = observe_deferred_action(
            &mut state,
            1,
            player_one,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::AbortDestroyBlock,
                position,
                11,
            ))),
        )
        .unwrap()
        .unwrap();
        let abort_acknowledgement = abort.abort_acknowledgement.unwrap();
        assert_eq!(state.action_owner_generation, Some(1));

        let queued = encode_frame(1, &[0x22]).unwrap();
        defer_inbound_packet(
            &mut state,
            2,
            queued,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(2, 70, 2),
                20,
            ))),
            Instant::now(),
        )
        .unwrap();
        mark_action_abort_dispatched(&mut state, abort_acknowledgement).unwrap();
        assert_eq!(state.action_owner_generation, Some(1));
        assert_eq!(state.deferred_inbound[&2].len(), 1);
        confirm_action_abort_consumed(&mut state, abort_acknowledgement).unwrap();
        assert_eq!(state.action_owner_generation, Some(2));
        assert!(state.deferred_inbound.is_empty());
        assert_eq!(state.active[&2].inbound_to_java.len(), 1);
        assert_eq!(
            state.active[&2].inbound_to_java[0]
                .action_permit
                .as_deref()
                .and_then(|permit| permit.split('|').nth(15)),
            Some("start")
        );
    }

    #[test]
    fn abort_defers_following_same_session_packets_until_java_consumes_abort() {
        let mut state = receipt_backpressure_state();
        let player = Uuid::from_u128(1);
        let position = BlockPos::new(1, 70, 2);
        observe_deferred_action(
            &mut state,
            1,
            player,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                position,
                10,
            ))),
        )
        .unwrap();
        let abort = observe_deferred_action(
            &mut state,
            1,
            player,
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::AbortDestroyBlock,
                position,
                11,
            ))),
        )
        .unwrap()
        .unwrap();
        let abort_acknowledgement = abort.abort_acknowledgement.unwrap();
        assert!(state.action_owner_awaiting_receipt);

        let next_position = BlockPos::new(2, 70, 2);
        let next_start_frame = encode_frame(1, &[0x33]).unwrap();
        defer_inbound_packet(
            &mut state,
            1,
            next_start_frame.clone(),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                next_position,
                12,
            ))),
            Instant::now(),
        )
        .unwrap();

        assert!(state.active[&1].inbound_to_java.is_empty());
        assert_eq!(state.deferred_inbound[&1].len(), 1);
        mark_action_abort_dispatched(&mut state, abort_acknowledgement).unwrap();
        assert_eq!(state.action_owner_generation, Some(1));
        assert_eq!(state.deferred_inbound[&1].len(), 1);
        confirm_action_abort_consumed(&mut state, abort_acknowledgement).unwrap();

        assert_eq!(state.action_owner_generation, Some(1));
        assert!(state.deferred_inbound.is_empty());
        assert_eq!(state.active[&1].inbound_to_java.len(), 1);
        assert_eq!(state.active[&1].inbound_to_java[0].frame, next_start_frame);
        assert!(state.active[&1].inbound_to_java[0]
            .action_permit
            .as_deref()
            .is_some_and(|permit| permit.contains("|start|")));
    }

    #[test]
    fn deferred_inbound_queue_uses_the_existing_per_session_frame_bound() {
        let mut state = receipt_backpressure_state();
        observe_deferred_action(
            &mut state,
            1,
            Uuid::from_u128(1),
            Some(DeferredAction::BlockAction(player_action_packet(
                PlayerAction::StartDestroyBlock,
                BlockPos::new(1, 70, 2),
                10,
            ))),
        )
        .unwrap();
        let frame = encode_frame(1, &[]).unwrap();
        for _ in 0..MAX_SESSION_QUEUE_FRAMES {
            defer_inbound_packet(&mut state, 2, frame.clone(), None, Instant::now()).unwrap();
        }

        assert_eq!(state.deferred_inbound[&2].len(), MAX_SESSION_QUEUE_FRAMES);
        assert_eq!(
            state.active[&2].inbound_bytes,
            MAX_SESSION_QUEUE_FRAMES * frame.len()
        );
        assert_eq!(state.inbound_bytes, MAX_SESSION_QUEUE_FRAMES * frame.len());
        let error =
            defer_inbound_packet(&mut state, 2, frame.clone(), None, Instant::now()).unwrap_err();
        assert!(error.contains("reason=frame-limit"), "{error}");
        assert_eq!(state.deferred_inbound[&2].len(), MAX_SESSION_QUEUE_FRAMES);
        assert_eq!(state.inbound_bytes, MAX_SESSION_QUEUE_FRAMES * frame.len());
    }

    #[test]
    fn keepalive_bypass_counts_frames_in_both_active_and_deferred_queues() {
        let mut state = receipt_backpressure_state();
        state.action_owner_generation = Some(1);
        state.action_owner_awaiting_receipt = true;
        let frame = encode_frame(1, &[]).unwrap();
        for _ in 0..MAX_SESSION_QUEUE_FRAMES {
            defer_inbound_packet(&mut state, 2, frame.clone(), None, Instant::now()).unwrap();
        }
        assert_eq!(state.deferred_inbound[&2].len(), MAX_SESSION_QUEUE_FRAMES);

        let keep_alive = encode_frame(18, &[0; 8]).unwrap();
        let error = enqueue_inbound_frame(&mut state, 2, keep_alive).unwrap_err();
        assert!(error.contains("reason=frame-limit"), "{error}");
        assert!(
            error.contains(&format!("queued_frames={MAX_SESSION_QUEUE_FRAMES}")),
            "{error}"
        );
        assert_eq!(state.failure.as_deref(), Some(error.as_str()));
        assert!(state.deferred_inbound.is_empty());
        assert_eq!(state.inbound_bytes, 0);
    }

    #[test]
    fn outbound_stream_chunk_reports_trace_only_after_split_block_update_completes() {
        let filler = encode_frame(0, &vec![0x5a; MAX_OUTBOUND_BYTES_PER_LOOP - 5]).unwrap();
        assert_eq!(filler.len(), MAX_OUTBOUND_BYTES_PER_LOOP - 1);

        let packed_position =
            ((-73i64 & 0x3ffffff) << 38) | ((138i64 & 0x3ffffff) << 12) | (70i64 & 0xfff);
        let mut body = packed_position.to_be_bytes().to_vec();
        body.extend_from_slice(&encode_varint(0));
        let block_update = encode_frame(10, &body).unwrap();
        let mut expected = filler.clone();
        expected.extend_from_slice(&block_update);
        let mut packets = VecDeque::from([
            PendingJavaPacket {
                frame: filler,
                offset: 0,
                block_update_trace: None,
            },
            PendingJavaPacket {
                frame: block_update.clone(),
                offset: 0,
                block_update_trace: Some(BlockUpdateTrace {
                    x: -73,
                    y: 70,
                    z: 138,
                    state_id: 0,
                }),
            },
        ]);
        let (first_chunk, first_completed, first_traces) =
            take_outbound_stream_chunk(&mut packets, MAX_OUTBOUND_BYTES_PER_LOOP);
        assert_eq!(first_chunk.len(), MAX_OUTBOUND_BYTES_PER_LOOP);
        assert_eq!(first_completed, 1);
        assert!(first_traces.is_empty());
        assert_eq!(packets.front().map(|packet| packet.offset), Some(1));

        let (second_chunk, second_completed, second_traces) =
            take_outbound_stream_chunk(&mut packets, MAX_OUTBOUND_BYTES_PER_LOOP);
        assert_eq!(second_chunk, block_update[1..]);
        assert_eq!(second_completed, 1);
        assert_eq!(
            second_traces,
            vec![BlockUpdateTrace {
                x: -73,
                y: 70,
                z: 138,
                state_id: 0,
            }]
        );
        assert!(packets.is_empty());

        let mut actual = first_chunk;
        actual.extend_from_slice(&second_chunk);
        assert_eq!(actual, expected);
    }

    #[test]
    fn outbound_block_update_trace_decodes_protocol_763_signed_position_and_state() {
        let packed_position =
            ((-73i64 & 0x3ffffff) << 38) | ((138i64 & 0x3ffffff) << 12) | (70i64 & 0xfff);
        let mut body = packed_position.to_be_bytes().to_vec();
        body.extend_from_slice(&encode_varint(2091));
        let frame = encode_frame(10, &body).unwrap();

        assert_eq!(
            protocol_763_block_update_trace(&frame),
            Some(BlockUpdateTrace {
                x: -73,
                y: 70,
                z: 138,
                state_id: 2091,
            })
        );
        assert_eq!(
            protocol_763_block_update_trace(&encode_frame(9, &body).unwrap()),
            None
        );

        let mut trailing_body = body;
        trailing_body.push(0);
        let trailing_frame = encode_frame(10, &trailing_body).unwrap();
        assert_eq!(protocol_763_block_update_trace(&trailing_frame), None);
    }

    #[test]
    fn unobserved_world_receipt_is_polled_before_expiring_the_action_tracker() {
        let started_at = Instant::now() - Duration::from_secs(10);
        let world_id = Uuid::from_u128(1);
        let epoch = Uuid::from_u128(2);
        let player = Uuid::from_u128(3);
        let position = BlockPos::new(1, 70, 2);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            world_id,
            epoch,
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        tracker
            .observe(
                7,
                player,
                player_action_packet(PlayerAction::StartDestroyBlock, position, 10),
                started_at,
            )
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player,
                player_action_packet(PlayerAction::StopDestroyBlock, position, 11),
                started_at + Duration::from_millis(10),
            )
            .unwrap()
            .unwrap();
        let receipt = M3PlayerActionWorldReceipt::new(
            1,
            stop.operation_sequence(),
            stop.idempotency_key(),
            stop.start_packet_sequence(),
            stop.packet_sequence(),
            "minecraft:glass".into(),
            21,
        )
        .unwrap();
        let deadline = started_at + MAX_PLAYER_ACTION_AGE;
        let snapshot = M3WorldSnapshot::new_at(
            world_id,
            epoch,
            Uuid::from_u128(4),
            3,
            7,
            player,
            "minecraft:overworld".into(),
            position.x,
            position.y,
            position.z,
            "minecraft:air".into(),
            0,
            receipt,
            deadline - Duration::from_nanos(1),
        )
        .unwrap();
        assert!(Instant::now() >= deadline);

        let calls = RefCell::new(Vec::new());
        let (snapshot, deadline_failure) = poll_world_snapshot_before_action_deadline(
            true,
            2,
            || {
                calls.borrow_mut().push("snapshot");
                Ok(Some(snapshot))
            },
            || {
                calls.borrow_mut().push("deadline");
                tracker.check_deadline(Instant::now()).err()
            },
        )
        .unwrap();

        assert_eq!(*calls.borrow(), ["snapshot"]);
        assert!(deadline_failure.is_none());
        tracker
            .confirm_world_snapshot(&snapshot.unwrap())
            .expect("the on-time snapshot must be confirmed after deadline polling is skipped");
    }

    #[test]
    fn world_snapshot_expectation_requires_the_player_action_probe_and_selects_exact_mode() {
        assert_eq!(world_snapshot_expectation(false, false).unwrap(), None);
        assert_eq!(
            world_snapshot_expectation(true, false).unwrap(),
            Some(M3WorldSnapshotExpectation::Air)
        );
        assert_eq!(
            world_snapshot_expectation(true, true).unwrap(),
            Some(M3WorldSnapshotExpectation::GoldBlock)
        );
        assert!(world_snapshot_expectation(false, true)
            .unwrap_err()
            .contains("requires the Rust player-action world snapshot probe"));
    }

    #[test]
    fn transaction_receipt_mode_requires_the_exact_player_action_probe() {
        assert!(!require_player_action_world_receipt(false, false).unwrap());
        assert!(!require_player_action_world_receipt(true, false).unwrap());
        assert!(require_player_action_world_receipt(true, true).unwrap());
        assert!(require_player_action_world_receipt(false, true)
            .unwrap_err()
            .contains("require the player-action world probe"));
    }

    #[test]
    fn player_action_observation_keeps_receipt_requirements_valid() {
        assert_eq!(
            M3PlayerActionObservation::from_snapshot_probe(None, false).unwrap(),
            M3PlayerActionObservation::disabled()
        );
        let receipt_required = M3PlayerActionObservation::from_snapshot_probe(
            Some(M3WorldSnapshotExpectation::Air),
            true,
        )
        .unwrap();
        assert_eq!(
            receipt_required.expected_world_snapshot(),
            Some(M3WorldSnapshotExpectation::Air)
        );
        assert!(receipt_required.requires_world_receipt());
        assert!(!receipt_required.shutdown_snapshot_requirement_met(0));
        assert!(receipt_required.shutdown_snapshot_requirement_met(1));
        assert!(receipt_required.requires_abort_consumption_acknowledgement());
        assert_eq!(receipt_required.exact_world_receipt_count(), None);

        let exact_receipt_count = M3PlayerActionObservation::with_exact_world_receipt_count(
            M3WorldSnapshotExpectation::Air,
            1,
        )
        .unwrap();
        assert_eq!(
            exact_receipt_count.expected_world_snapshot(),
            Some(M3WorldSnapshotExpectation::Air)
        );
        assert!(exact_receipt_count.requires_world_receipt());
        assert!(!exact_receipt_count.shutdown_snapshot_requirement_met(0));
        assert!(exact_receipt_count.requires_abort_consumption_acknowledgement());
        assert!(!exact_receipt_count.requires_inventory_callback_receipt());
        assert_eq!(exact_receipt_count.exact_world_receipt_count(), Some(1));
        assert_eq!(exact_receipt_count.maximum_operation_count(), Some(1));
        let inventory_receipt_count =
            M3PlayerActionObservation::with_exact_inventory_callback_receipt_count(
                M3WorldSnapshotExpectation::Air,
                1,
            )
            .unwrap();
        assert!(inventory_receipt_count.requires_world_receipt());
        assert!(inventory_receipt_count.requires_abort_consumption_acknowledgement());
        assert!(inventory_receipt_count.requires_inventory_callback_receipt());
        assert_eq!(inventory_receipt_count.exact_world_receipt_count(), Some(1));
        assert_eq!(inventory_receipt_count.maximum_operation_count(), Some(1));
        let overlap_probe = inventory_receipt_count
            .with_maximum_operation_count(2)
            .unwrap();
        assert_eq!(overlap_probe.exact_world_receipt_count(), Some(1));
        assert_eq!(overlap_probe.maximum_operation_count(), Some(2));
        assert!(inventory_receipt_count
            .with_maximum_operation_count(0)
            .is_err());
        assert!(M3PlayerActionObservation::with_exact_world_receipt_count(
            M3WorldSnapshotExpectation::Air,
            2,
        )
        .unwrap()
        .with_maximum_operation_count(1)
        .is_err());
        let placement_receipt_count =
            M3PlayerActionObservation::with_exact_single_stone_placement_receipt_count(1).unwrap();
        assert_eq!(
            placement_receipt_count.expected_world_snapshot(),
            Some(M3WorldSnapshotExpectation::Stone)
        );
        assert!(placement_receipt_count.requires_world_receipt());
        assert!(placement_receipt_count.requires_abort_consumption_acknowledgement());
        assert!(placement_receipt_count.requires_inventory_callback_receipt());
        assert_eq!(placement_receipt_count.exact_world_receipt_count(), Some(1));
        assert_eq!(placement_receipt_count.maximum_operation_count(), Some(1));
        assert!(M3PlayerActionObservation::from_snapshot_probe(None, true)
            .unwrap_err()
            .contains("require the live world snapshot"));
        assert!(M3PlayerActionObservation::with_exact_world_receipt_count(
            M3WorldSnapshotExpectation::Air,
            0,
        )
        .is_err());
    }

    #[test]
    fn repeated_glass_break_policy_has_no_terminal_receipt_or_operation_count() {
        let repeated = M3PlayerActionObservation::repeated_glass_break_receipts();
        assert!(repeated.allow_startup_java_actions);
        assert_eq!(
            repeated.expected_world_snapshot(),
            Some(M3WorldSnapshotExpectation::Air)
        );
        assert!(repeated.requires_world_receipt());
        assert!(repeated.shutdown_snapshot_requirement_met(0));
        assert!(repeated.requires_abort_consumption_acknowledgement());
        assert!(!repeated.requires_inventory_callback_receipt());
        assert_eq!(repeated.exact_world_receipt_count(), None);
        assert_eq!(repeated.maximum_operation_count(), None);

        let once = M3PlayerActionObservation::with_exact_world_receipt_count(
            M3WorldSnapshotExpectation::Air,
            1,
        )
        .unwrap();
        assert!(!once.allow_startup_java_actions);
        assert_eq!(once.exact_world_receipt_count(), Some(1));
        assert_eq!(once.maximum_operation_count(), Some(1));
        assert_ne!(repeated, once);
        assert_ne!(repeated, M3PlayerActionObservation::disabled());
    }

    #[test]
    fn known_fabric_after_policy_requires_gold_world_receipt_without_a_total_count() {
        let known = M3PlayerActionObservation::repeated_known_fabric_after_receipts();
        assert!(known.allow_startup_java_actions);
        assert_eq!(
            known.expected_world_snapshot(),
            Some(M3WorldSnapshotExpectation::GoldBlock)
        );
        assert!(known.requires_world_receipt());
        assert!(known.shutdown_snapshot_requirement_met(0));
        assert!(known.requires_abort_consumption_acknowledgement());
        assert!(!known.requires_inventory_callback_receipt());
        assert_eq!(known.exact_world_receipt_count(), None);
        assert_eq!(known.maximum_operation_count(), None);

        let air = M3PlayerActionObservation::repeated_glass_break_receipts();
        let once = M3PlayerActionObservation::with_exact_world_receipt_count(
            M3WorldSnapshotExpectation::Air,
            1,
        )
        .unwrap();
        assert_ne!(known, air);
        assert_ne!(known, once);
        assert_ne!(known, M3PlayerActionObservation::disabled());
    }

    #[test]
    fn world_snapshot_expectation_is_explicit_and_keeps_exact_block_state_rules() {
        assert!(M3WorldSnapshotExpectation::Air.matches("minecraft:air", 0));
        assert!(!M3WorldSnapshotExpectation::Air.matches("minecraft:gold_block", 2091));
        assert!(M3WorldSnapshotExpectation::GoldBlock.matches("minecraft:gold_block", 2091));
        assert!(!M3WorldSnapshotExpectation::GoldBlock.matches("minecraft:gold_block", 0));
        assert!(!M3WorldSnapshotExpectation::GoldBlock.matches("minecraft:air", 0));
        assert!(M3WorldSnapshotExpectation::Stone.matches("minecraft:stone", 1));
        assert!(!M3WorldSnapshotExpectation::Stone.matches("minecraft:stone", 0));
        assert!(!M3WorldSnapshotExpectation::Stone.matches("minecraft:air", 0));
    }

    #[test]
    fn player_session_tick_clock_requires_exact_opportunity_grant_and_ack_counts() {
        assert!(player_session_tick_counts_match(334, 334, 334, 334));
        assert!(!player_session_tick_counts_match(335, 334, 334, 334));
        assert!(!player_session_tick_counts_match(333, 334, 334, 334));
        assert!(!player_session_tick_counts_match(334, 333, 334, 334));
        assert!(!player_session_tick_counts_match(334, 334, 333, 334));
        assert!(!player_session_tick_counts_match(334, 334, 334, 333));
    }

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

    #[test]
    fn required_player_session_count_is_bounded_and_defaults_to_one() {
        assert_eq!(parse_required_sessions(None).unwrap(), 1);
        assert_eq!(parse_required_sessions(Some("2")).unwrap(), 2);
        assert_eq!(parse_required_sessions(Some("16")).unwrap(), 16);
        assert!(parse_required_sessions(Some("0")).is_err());
        assert!(parse_required_sessions(Some("17")).is_err());
        assert!(parse_required_sessions(Some("many")).is_err());
    }

    #[test]
    fn participant_force_failure_session_capacity_is_bounded() {
        assert_eq!(participant_force_failure_session_limit(1).unwrap(), 1);
        assert_eq!(participant_force_failure_session_limit(2).unwrap(), 2);
        assert_eq!(participant_force_failure_session_limit(16).unwrap(), 16);
        assert!(participant_force_failure_session_limit(0).is_err());
        assert!(participant_force_failure_session_limit(17).is_err());
    }

    #[test]
    fn max_active_player_sessions_default_to_one_and_cannot_exceed_required() {
        assert_eq!(parse_max_active_sessions(None, 1).unwrap(), 1);
        assert_eq!(parse_max_active_sessions(None, 2).unwrap(), 1);
        assert_eq!(parse_max_active_sessions(Some("2"), 2).unwrap(), 2);
        assert_eq!(parse_max_active_sessions(Some("16"), 16).unwrap(), 16);
        assert!(parse_max_active_sessions(Some("2"), 1).is_err());
        assert!(parse_max_active_sessions(Some("0"), 2).is_err());
        assert!(parse_max_active_sessions(Some("17"), 17).is_err());
        assert!(parse_max_active_sessions(Some("many"), 2).is_err());
    }

    #[test]
    fn queue_drain_pause_is_explicit_and_boolean() {
        assert!(!parse_queue_drain_pause(None).unwrap());
        assert!(!parse_queue_drain_pause(Some("0")).unwrap());
        assert!(parse_queue_drain_pause(Some("1")).unwrap());
        assert!(parse_queue_drain_pause(Some("true")).is_err());
    }

    #[test]
    fn inbound_packet_queue_accepts_exact_frame_limit_then_discards_the_batch_on_overflow() {
        let mut state = transport_state_with_sessions(1);
        let frame = encode_frame(0, &[]).unwrap();
        for _ in 0..MAX_SESSION_QUEUE_FRAMES {
            enqueue_inbound_frame(&mut state, 1, frame.clone()).unwrap();
        }

        assert_eq!(
            state.active[&1].inbound_to_java.len(),
            MAX_SESSION_QUEUE_FRAMES
        );
        assert_eq!(state.inbound_bytes, MAX_SESSION_QUEUE_FRAMES * frame.len());
        assert_eq!(state.inbound_packet_count, MAX_SESSION_QUEUE_FRAMES as u64);

        let error = enqueue_inbound_frame(&mut state, 1, frame).unwrap_err();
        assert!(error.contains("reason=frame-limit"), "{error}");
        assert!(
            error.contains(&format!("queued_frames={MAX_SESSION_QUEUE_FRAMES}")),
            "{error}"
        );
        assert_eq!(state.failure.as_deref(), Some(error.as_str()));
        assert!(state.active[&1].inbound_to_java.is_empty());
        assert_eq!(state.inbound_bytes, 0);
    }

    #[test]
    fn inbound_packet_queue_accepts_exact_byte_limit_then_fails_closed() {
        let mut state = transport_state_with_sessions(1);
        let largest_frame = encode_frame(0, &vec![0; MAX_PROTOCOL_FRAME_BYTES - 4]).unwrap();
        assert_eq!(largest_frame.len(), MAX_PROTOCOL_FRAME_BYTES);
        assert_eq!(MAX_SESSION_QUEUE_BYTES, 4 * MAX_PROTOCOL_FRAME_BYTES);

        for _ in 0..4 {
            enqueue_inbound_frame(&mut state, 1, largest_frame.clone()).unwrap();
        }
        assert_eq!(state.active[&1].inbound_to_java.len(), 4);
        assert_eq!(state.inbound_bytes, MAX_SESSION_QUEUE_BYTES);

        let error =
            enqueue_inbound_frame(&mut state, 1, encode_frame(0, &[]).unwrap()).unwrap_err();
        assert!(error.contains("reason=session-byte-limit"), "{error}");
        assert!(error.contains("queued_bytes=8388608"), "{error}");
        assert_eq!(state.failure.as_deref(), Some(error.as_str()));
        assert!(state.active[&1].inbound_to_java.is_empty());
        assert_eq!(state.inbound_bytes, 0);
    }

    #[test]
    fn concurrent_sessions_keep_their_inbound_fifo_and_byte_counters_isolated() {
        let mut state = transport_state_with_sessions(2);
        let first_a = encode_frame(1, &[0xaa]).unwrap();
        let first_b = encode_frame(2, &[0xbb]).unwrap();
        let second_frame = encode_frame(3, &[0xcc]).unwrap();

        enqueue_inbound_frame(&mut state, 1, first_a.clone()).unwrap();
        enqueue_inbound_frame(&mut state, 2, second_frame.clone()).unwrap();
        enqueue_inbound_frame(&mut state, 1, first_b.clone()).unwrap();

        let first = &state.active[&1];
        let second_session = &state.active[&2];
        assert_eq!(first.inbound_to_java.len(), 2);
        assert_eq!(first.inbound_bytes, first_a.len() + first_b.len());
        assert_eq!(first.inbound_to_java[0].generation, 1);
        assert_eq!(first.inbound_to_java[0].frame, first_a);
        assert_eq!(first.inbound_to_java[1].frame, first_b);
        assert_eq!(second_session.inbound_to_java.len(), 1);
        assert_eq!(second_session.inbound_bytes, second_frame.len());
        assert_eq!(second_session.inbound_to_java[0].generation, 2);
        assert_eq!(second_session.inbound_to_java[0].frame, second_frame);
        assert_eq!(
            state.inbound_bytes,
            first.inbound_bytes + second_session.inbound_bytes
        );
        assert_eq!(state.inbound_packet_count, 3);
    }
}

#[cfg(test)]
mod bridge_contract_tests;
