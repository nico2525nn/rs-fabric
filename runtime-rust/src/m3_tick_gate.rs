#[cfg(feature = "jvm-callback")]
use std::sync::Arc;
use std::{
    collections::HashMap,
    sync::{Condvar, Mutex, MutexGuard},
    time::Instant,
};
use uuid::Uuid;

use crate::{
    m3_player_action::M3PlayerActionWorldExpectation,
    m3_playerdata::M3PlayerDataReadbackReceipt,
    m3_receipt_journal::{
        JournalAdmission, JournalFault, JournalLookup, M3ReceiptJournal, M3ReceiptJournalRequest,
        M3ReceiptJournalSummary, PendingDeadline, CROSS_LANGUAGE_CALLBACK_DEADLINE,
        TICK_PERMIT_DEADLINE,
    },
    m3_world_authority_checkpoint::M3WorldAuthorityCheckpoint,
    m3_world_commit::M3WorldCommitReceipt,
    m3_world_mutation::M3WorldBlockAuthority,
    m3_world_owner::{M3LoadedWorldSet, M3WorldOwnerMap, M3_WORLD_TIME_DOMAIN_MASK},
    m3_world_snapshot::{M3PlayerActionWorldReceipt, M3WorldSnapshot},
    m3_world_time::{
        M3WorldTimeCallbackId, M3WorldTimeCallbackTransaction, M3WorldTimeField, M3WorldTimePhase,
        M3WorldTimeTransaction,
    },
    tick_authority::{
        block_marker_batch_for_tick_gate, java_world_empty_batch_for_tick_gate,
        rust_world_time_batch_for_tick_gate, TickCoordinatorError, TickGateFault, TickPermit,
        TickPermitCoordinator, TickRequest,
    },
    world_authority::WorldAuthorityLease,
};

#[cfg(any(test, feature = "jvm-callback"))]
use crate::m3_world_mutation::M3PlayerActionStartObservation;

pub const M3_TICK_GATE_PROTOCOL_VERSION: u32 = 763;
const MAX_TRACKED_RUST_WORLD_TIME_DOMAINS: usize = 256;
// Durable M3 revisions cross JNI as Java `long` and are persisted as signed Java longs.
const MAX_JAVA_WORLD_COMMIT_REVISION: u64 = i64::MAX as u64;

struct GateState<'world> {
    coordinator: TickPermitCoordinator<'world>,
    marker_position: Option<(i32, i32, i32)>,
    pending_request: Option<TickRequest>,
    pending_loaded_worlds: Option<M3LoadedWorldSet>,
    pending_rust_world_time_admitted: bool,
    runtime_rust_world_time_admission: Option<bool>,
    response: Option<Option<u64>>,
    permit: Option<TickPermit<'world>>,
    tick_started: bool,
    transaction_taken: bool,
    granted_ticks: u64,
    acknowledged_ticks: u64,
    last_world_snapshot: Option<M3WorldSnapshot>,
    last_playerdata_readback_receipt: Option<M3PlayerDataReadbackReceipt>,
    last_world_commit_requires_playerdata: bool,
    pending_world_commit_receipt: Option<M3WorldCommitReceipt>,
    pending_world_commit_revision: Option<u64>,
    active_world_owners: Option<M3WorldOwnerMap>,
    world_time_progress: HashMap<String, WorldTimeProgress>,
    world_time_authority: HashMap<String, WorldTimeAuthorityState>,
    pending_world_time_callback_write: Option<M3WorldTimeCallbackTransaction>,
    world_time_callback_write_used: bool,
    last_world_commit_receipt: Option<M3WorldCommitReceipt>,
    last_world_revision: u64,
    initial_world_revision: u64,
    startup_java_owned_world_baseline: bool,
    last_durable_world_commit_receipt: Option<M3WorldCommitReceipt>,
    last_durable_world_revision: u64,
    receipt_journal: Option<M3ReceiptJournal>,
    world_block_authority: M3WorldBlockAuthority,
    registered_player_action: Option<M3PlayerActionWorldExpectation>,
    registered_player_action_after_tick_sequence: Option<u64>,
    active_player_action: Option<ActivePlayerActionWorldExpectation>,
}

struct ActivePlayerActionWorldExpectation {
    tick_sequence: u64,
    expectation: M3PlayerActionWorldExpectation,
    receipt_recorded: bool,
    rust_world_mutation: bool,
}

struct RustPlayerGlassBreakMutationInput {
    before_block_id: String,
    before_block_state_id: i32,
    result_block_state_id: i32,
    main_hand_empty: bool,
    off_hand_empty: bool,
    survival_mode: bool,
}

struct RustPlayerStonePlacementMutationInput {
    before_block_id: String,
    before_block_state_id: i32,
    result_block_state_id: i32,
    main_hand_item_id: String,
    main_hand_count: u8,
    off_hand_item_id: String,
    off_hand_count: u8,
    survival_mode: bool,
}

enum RustPlayerActionWorldMutationInput {
    GlassBreak(RustPlayerGlassBreakMutationInput),
    StonePlacement(RustPlayerStonePlacementMutationInput),
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum DurableReceiptOutcome {
    Accepted,
    Replayed(String),
    SnapshotRefreshRequired { current_revision: u64 },
}

/// Result of offering one Rust-issued player-action expectation to the tick gate.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum M3PlayerActionRegistration {
    /// The expectation is the sole registered action for the next Java tick.
    Registered,
    /// The durable journal is busy. The caller keeps the packet queued and retries it unchanged.
    Backpressured,
    /// The waiting action expired or changed epoch before dispatch. Only its owning player
    /// session is rejected; the gate is not failed and no commit was dispatched.
    SessionRejected,
}

/// Cross-thread mailbox for the opt-in M3 world-authority integration.
///
/// The Minecraft server thread is the only source of tick requests. Rust grants
/// one bounded identity-bound input batch; marker mode is an isolated mutation
/// fixture, while Java-world-authority mode grants a zero-operation batch with
/// an all-Java per-dimension domain map. The live Java owner thread performs all
/// world mutation and acknowledges that exact sequence after the tick returns.
/// This mailbox does not own a world model and is not the production mode selector.
pub struct M3TickGate<'world> {
    input_mode: M3TickInputMode,
    require_player_action_world_commit: bool,
    require_rust_player_action_world_mutation: bool,
    require_runtime_world_time_transform_evidence: bool,
    allow_startup_world_authority_restore: bool,
    state: Mutex<GateState<'world>>,
    wake: Condvar,
    /// The Minecraft server thread that owns world mutation and receipt journaling.
    /// It starts as the constructing thread and is re-captured when the embedded server starts.
    owner_thread: Mutex<std::thread::ThreadId>,
    #[cfg(feature = "jvm-callback")]
    repeat_action_route: Arc<Mutex<M3RepeatActionRoute>>,
}

#[cfg(feature = "jvm-callback")]
#[derive(Clone, Copy, Debug, Default, Eq, PartialEq)]
pub(crate) enum M3RepeatActionRoute {
    #[default]
    RustIdle,
    RustAction,
    TransferringToJava,
    Java,
}

#[cfg(feature = "jvm-callback")]
impl M3RepeatActionRoute {
    pub(crate) fn reserve_rust_action(&mut self) -> bool {
        match self {
            Self::RustIdle | Self::RustAction => {
                *self = Self::RustAction;
                true
            }
            Self::TransferringToJava | Self::Java => false,
        }
    }

    pub(crate) fn release_rust_action(&mut self) {
        if *self == Self::RustAction {
            *self = Self::RustIdle;
        }
    }

    pub(crate) fn begin_java_transfer(&mut self) -> bool {
        if *self != Self::RustIdle {
            return false;
        }
        *self = Self::TransferringToJava;
        true
    }

    fn complete_java_transfer(&mut self) {
        if *self == Self::TransferringToJava {
            *self = Self::Java;
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum M3TickInputMode {
    MarkerFixture,
    JavaWorldEmpty,
    RustWorldTime,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum WorldTimeProgress {
    AwaitingGameTimeCommit { expected_after: i64 },
    AwaitingDayTime,
    AwaitingDayTimeCommit { expected_after: i64 },
    AwaitingSkippedCommit { expected_value: i64 },
    Complete,
    Validated,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct WorldTimeAuthorityState {
    game_time: i64,
    day_time: i64,
}

impl<'world> M3TickGate<'world> {
    pub fn new(world_authority: &'world WorldAuthorityLease) -> Result<Self, TickCoordinatorError> {
        Self::new_with_input_mode(world_authority, M3TickInputMode::MarkerFixture, false)
    }

    /// Creates the M3 gate for a Java-owned world. Rust still controls the
    /// bounded tick permit, while the empty input batch authorizes no world
    /// mutation and requires no fixture marker.
    pub fn new_java_world_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        Self::new_with_input_mode(world_authority, M3TickInputMode::JavaWorldEmpty, false)
    }

    /// Creates an opt-in gate that assigns only the pinned Overworld time transition to Rust.
    pub fn new_rust_world_time_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        Self::new_with_input_mode(world_authority, M3TickInputMode::RustWorldTime, false)
    }

    /// Creates the persistent installed-server profile whose Rust time authority is enabled only
    /// after this JVM reports the exact expected post-Mixin ServerWorld method evidence.
    pub fn new_profiled_rust_world_time_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        let mut gate =
            Self::new_with_input_mode(world_authority, M3TickInputMode::RustWorldTime, false)?;
        gate.require_runtime_world_time_transform_evidence = true;
        Ok(gate)
    }

    /// Creates the persistent combined profile. Both the Overworld time domain and the
    /// bounded Rust player mutation authority require the same post-Mixin evidence decision.
    pub fn new_profiled_rust_world_time_player_mutation_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        let mut gate = Self::new_rust_world_time_player_mutation_authority(world_authority)?;
        gate.require_runtime_world_time_transform_evidence = true;
        Ok(gate)
    }

    /// Creates an opt-in Rust-time gate that requires an applied receipt for each admitted
    /// Rust-bound player action before tick acknowledgement, then accepts durability only after
    /// the Java persistence participant has flushed and read back that exact commit.
    pub fn new_rust_world_time_player_commit_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        Self::new_with_input_mode(world_authority, M3TickInputMode::RustWorldTime, true)
    }

    /// Creates a durable Rust-time gate that may restore the saved Rust-owned
    /// world checkpoint during startup recovery, while keeping live Rust block
    /// mutation authority disabled.
    pub fn new_rust_world_time_player_commit_recovery_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        let mut gate = Self::new_rust_world_time_player_commit_authority(world_authority)?;
        gate.allow_startup_world_authority_restore = true;
        Ok(gate)
    }

    /// Enables the bounded Rust block-authority path for eligible empty-hand Survival Glass
    /// breaks. Other actions retain the existing Java-owned adapter path.
    pub fn new_rust_world_time_player_mutation_authority(
        world_authority: &'world WorldAuthorityLease,
    ) -> Result<Self, TickCoordinatorError> {
        let mut gate = Self::new_rust_world_time_player_commit_authority(world_authority)?;
        gate.require_rust_player_action_world_mutation = true;
        Ok(gate)
    }

    fn new_with_input_mode(
        world_authority: &'world WorldAuthorityLease,
        input_mode: M3TickInputMode,
        require_player_action_world_commit: bool,
    ) -> Result<Self, TickCoordinatorError> {
        let coordinator =
            TickPermitCoordinator::new(world_authority, M3_TICK_GATE_PROTOCOL_VERSION)?;
        let receipt_journal =
            if input_mode == M3TickInputMode::MarkerFixture || require_player_action_world_commit {
                let epoch = coordinator
                    .epoch()
                    .ok_or(TickCoordinatorError::Fault(TickGateFault::InvalidEpoch))?;
                Some(
                    M3ReceiptJournal::new(
                        world_authority.world_id(),
                        epoch,
                        M3_TICK_GATE_PROTOCOL_VERSION,
                    )
                    .map_err(|_| {
                        TickCoordinatorError::Fault(TickGateFault::InvalidWorldCommitReceipt)
                    })?,
                )
            } else {
                None
            };
        Ok(Self {
            input_mode,
            require_player_action_world_commit,
            require_rust_player_action_world_mutation: false,
            require_runtime_world_time_transform_evidence: false,
            allow_startup_world_authority_restore: false,
            state: Mutex::new(GateState {
                coordinator,
                marker_position: None,
                pending_request: None,
                pending_loaded_worlds: None,
                pending_rust_world_time_admitted: false,
                runtime_rust_world_time_admission: None,
                response: None,
                permit: None,
                tick_started: false,
                transaction_taken: false,
                granted_ticks: 0,
                acknowledged_ticks: 0,
                last_world_snapshot: None,
                last_playerdata_readback_receipt: None,
                last_world_commit_requires_playerdata: false,
                pending_world_commit_receipt: None,
                pending_world_commit_revision: None,
                active_world_owners: None,
                world_time_progress: HashMap::new(),
                world_time_authority: HashMap::new(),
                pending_world_time_callback_write: None,
                world_time_callback_write_used: false,
                last_world_commit_receipt: None,
                last_world_revision: 0,
                initial_world_revision: 0,
                startup_java_owned_world_baseline: false,
                last_durable_world_commit_receipt: None,
                last_durable_world_revision: 0,
                receipt_journal,
                world_block_authority: M3WorldBlockAuthority::default(),
                registered_player_action: None,
                registered_player_action_after_tick_sequence: None,
                active_player_action: None,
            }),
            wake: Condvar::new(),
            owner_thread: Mutex::new(std::thread::current().id()),
            #[cfg(feature = "jvm-callback")]
            repeat_action_route: Arc::default(),
        })
    }

    /// Captures the calling thread as the Minecraft server owner. Called from the
    /// server-started lifecycle callback, which Fabric runs on the server thread.
    #[cfg_attr(not(feature = "jvm-callback"), allow(dead_code))]
    pub(crate) fn capture_owner_thread(&self) {
        *self
            .owner_thread
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner) = std::thread::current().id();
    }

    /// True only on the captured Minecraft server thread. Journal admission and
    /// commit fail closed for any other caller.
    fn on_owner_thread(&self) -> bool {
        let owner = *self
            .owner_thread
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        owner == std::thread::current().id()
    }

    /// Binds the prepared live-world marker once, before the first tick request.
    ///
    /// The coordinate comes from Java after it has prepared and verified the
    /// fixture chunk. It becomes part of every serialized transaction, so the
    /// Java applier can validate and use the same position.
    pub fn register_marker_position(&self, x: i32, y: i32, z: i32) -> Result<(), TickGateFault> {
        const MAX_WORLD_COORDINATE: i32 = 29_999_984;
        const MARKER_Y: i32 = 80;

        let mut state = lock_state(&self.state);
        let fault = if !state.coordinator.is_admitted() {
            Some(TickGateFault::Cancelled)
        } else if self.input_mode != M3TickInputMode::MarkerFixture {
            Some(TickGateFault::MarkerPositionNotRequired)
        } else if state.marker_position.is_some() {
            Some(TickGateFault::MarkerPositionAlreadyRegistered)
        } else if state.pending_request.is_some()
            || state.response.is_some()
            || state.permit.is_some()
            || state.tick_started
            || state.transaction_taken
            || state.acknowledged_ticks != 0
        {
            Some(TickGateFault::MarkerPositionRegisteredTooLate)
        } else if y != MARKER_Y
            || !(-MAX_WORLD_COORDINATE..=MAX_WORLD_COORDINATE).contains(&x)
            || !(-MAX_WORLD_COORDINATE..=MAX_WORLD_COORDINATE).contains(&z)
        {
            Some(TickGateFault::InvalidMarkerPosition)
        } else {
            None
        };

        if let Some(fault) = fault {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }

        state.marker_position = Some((x, y, z));
        Ok(())
    }

    /// Called synchronously from `MinecraftServer.tick` at Mixin HEAD.
    /// Returns `None` when the Rust grant misses the coordinator's fixed
    /// monotonic deadline or admission has been closed.
    pub fn request_and_wait(&self, tick_counter_before: u32) -> Option<u64> {
        self.request_and_wait_with_world_snapshot(tick_counter_before, "")
    }

    /// Captures the exact loaded dimensions for the same permit that will carry
    /// their per-domain owner map. Java-world authority rejects a missing or
    /// malformed snapshot before Rust can grant the tick.
    pub fn request_and_wait_with_world_snapshot(
        &self,
        tick_counter_before: u32,
        loaded_world_snapshot: &str,
    ) -> Option<u64> {
        self.request_and_wait_with_transform_evidence(
            tick_counter_before,
            loaded_world_snapshot,
            !self.require_runtime_world_time_transform_evidence,
        )
    }

    /// Requests a tick with the semantic post-Mixin evidence observed by the current JVM.
    /// Only the profiled persistent gate consumes this evidence; other M3 fixtures retain their
    /// existing explicit Rust-time selection.
    pub fn request_and_wait_with_transform_evidence(
        &self,
        tick_counter_before: u32,
        loaded_world_snapshot: &str,
        transform_evidence_verified: bool,
    ) -> Option<u64> {
        let loaded_worlds = match self.input_mode {
            M3TickInputMode::MarkerFixture => None,
            M3TickInputMode::JavaWorldEmpty | M3TickInputMode::RustWorldTime => {
                match M3LoadedWorldSet::decode_snapshot(loaded_world_snapshot) {
                    Ok(worlds) => Some(worlds),
                    Err(_) => {
                        let mut state = lock_state(&self.state);
                        fail_gate(&mut state, TickGateFault::InvalidWorldOwnerMap);
                        self.wake.notify_all();
                        return None;
                    }
                }
            }
        };
        let mut state = lock_state(&self.state);
        self.check_transaction_deadline_locked(&mut state, Instant::now())
            .ok()?;
        self.reject_tick_during_save(&mut state).ok()?;
        let rust_world_time_admitted = if self.input_mode != M3TickInputMode::RustWorldTime {
            false
        } else if !self.require_runtime_world_time_transform_evidence {
            true
        } else {
            match state.runtime_rust_world_time_admission {
                Some(true) if !transform_evidence_verified => {
                    fail_gate(&mut state, TickGateFault::WorldTimeRuntimeEvidenceChanged);
                    self.wake.notify_all();
                    return None;
                }
                Some(admitted) => admitted,
                None => {
                    if !transform_evidence_verified
                        && self.require_rust_player_action_world_mutation
                    {
                        fail_gate(&mut state, TickGateFault::WorldTimeRuntimeEvidenceChanged);
                        self.wake.notify_all();
                        return None;
                    }
                    state.runtime_rust_world_time_admission = Some(transform_evidence_verified);
                    let rust_world_time_admitted = transform_evidence_verified;
                    println!(
                        "RS_FABRIC_M3_RUNTIME_TIME_ADMISSION mode={} evidence_verified={}",
                        if rust_world_time_admitted {
                            "rust"
                        } else {
                            "java_fallback"
                        },
                        transform_evidence_verified
                    );
                    rust_world_time_admitted
                }
            }
        };
        let epoch = state.coordinator.epoch()?;
        let request = match state.coordinator.request_tick(epoch, tick_counter_before) {
            Ok(request) => request,
            Err(_) => return None,
        };
        state.pending_request = Some(request);
        state.pending_loaded_worlds = loaded_worlds;
        state.pending_rust_world_time_admitted = rust_world_time_admitted;
        state.response = None;
        self.wake.notify_all();

        loop {
            if let Some(response) = state.response.take() {
                return response;
            }

            let remaining = request.remaining_until_deadline();
            if remaining.is_zero() {
                state.coordinator.expire_pending();
                state.pending_request = None;
                state.pending_loaded_worlds = None;
                return None;
            }
            let (next_state, timed_out) = self
                .wake
                .wait_timeout(state, remaining)
                .unwrap_or_else(std::sync::PoisonError::into_inner);
            state = next_state;
            if timed_out.timed_out() && state.response.is_none() {
                state.coordinator.expire_pending();
                state.pending_request = None;
                state.pending_loaded_worlds = None;
                return None;
            }
        }
    }

    /// The supervisor checks this even when the Java tick fence has stopped making requests.
    pub fn check_transaction_deadline(&self) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        self.check_transaction_deadline_locked(&mut state, Instant::now())
    }

    #[cfg(test)]
    fn check_transaction_deadline_at(&self, now: Instant) -> Result<(), TickGateFault> {
        self.check_transaction_deadline_locked(&mut lock_state(&self.state), now)
    }

    fn check_transaction_deadline_locked(
        &self,
        state: &mut GateState<'_>,
        now: Instant,
    ) -> Result<(), TickGateFault> {
        let expired = state
            .receipt_journal
            .as_ref()
            .and_then(|journal| journal.expired_pending_deadline(now));
        let Some((deadline, revision)) = expired else {
            return Ok(());
        };
        let fault = match deadline {
            PendingDeadline::Callback => TickGateFault::TransactionCallbackDeadlineExpired,
            PendingDeadline::Save => TickGateFault::TransactionSaveDeadlineExpired,
        };
        fail_gate(state, fault);
        let summary = state.required_receipt_journal().summary();
        eprintln!(
            "RS_FABRIC_M3_TRANSACTION_DEADLINE_EXPIRED fault={fault:?} revision={revision} committed_high_water={} retained_records={} admission_open={} quarantined={}",
            summary.committed_high_water,
            summary.retained_records,
            summary.admission_open,
            summary.quarantined,
        );
        self.wake.notify_all();
        Err(fault)
    }

    fn reject_tick_during_save(&self, state: &mut GateState<'_>) -> Result<(), TickGateFault> {
        if state
            .receipt_journal
            .as_ref()
            .is_some_and(M3ReceiptJournal::save_pending)
        {
            let fault = TickGateFault::TickRequestedDuringTransactionSave;
            fail_gate(state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        Ok(())
    }

    /// Services one real Minecraft request with the selected bounded input
    /// batch, validated against the request identity before it reaches the
    /// coordinator.
    pub fn service_pending_request(&self) -> Result<bool, TickGateFault> {
        let mut state = lock_state(&self.state);
        self.check_transaction_deadline_locked(&mut state, Instant::now())?;
        let Some(request) = state.pending_request else {
            return Ok(false);
        };
        self.reject_tick_during_save(&mut state)?;
        if state.response.is_some() {
            return Ok(false);
        }
        let (batch_result, owners) = match self.input_mode {
            M3TickInputMode::MarkerFixture => (
                state
                    .marker_position
                    .ok_or(TickGateFault::MarkerPositionNotRegistered)
                    .and_then(|position| {
                        let revision = state
                            .last_world_revision
                            .checked_add(1)
                            .ok_or(TickGateFault::WorldCommitRevisionMismatch)?;
                        block_marker_batch_for_tick_gate(request, position, revision)
                    }),
                None,
            ),
            M3TickInputMode::JavaWorldEmpty => (
                state
                    .pending_loaded_worlds
                    .as_ref()
                    .ok_or(TickGateFault::InvalidWorldOwnerMap)
                    .and_then(|worlds| java_world_empty_batch_for_tick_gate(request, worlds)),
                None,
            ),
            M3TickInputMode::RustWorldTime if state.pending_rust_world_time_admitted => {
                let Some(worlds) = state.pending_loaded_worlds.as_ref() else {
                    fail_gate(&mut state, TickGateFault::InvalidWorldOwnerMap);
                    self.wake.notify_all();
                    return Err(TickGateFault::InvalidWorldOwnerMap);
                };
                let owners = match M3WorldOwnerMap::rust_overworld_time(worlds) {
                    Ok(owners) => owners,
                    Err(_) => {
                        fail_gate(&mut state, TickGateFault::InvalidWorldOwnerMap);
                        self.wake.notify_all();
                        return Err(TickGateFault::InvalidWorldOwnerMap);
                    }
                };
                let batch = rust_world_time_batch_for_tick_gate(request, &owners);
                (batch, Some(owners))
            }
            M3TickInputMode::RustWorldTime => {
                let Some(worlds) = state.pending_loaded_worlds.as_ref() else {
                    fail_gate(&mut state, TickGateFault::InvalidWorldOwnerMap);
                    self.wake.notify_all();
                    return Err(TickGateFault::InvalidWorldOwnerMap);
                };
                let owners = M3WorldOwnerMap::java_owned_worlds(worlds);
                let batch = java_world_empty_batch_for_tick_gate(request, worlds);
                (batch, Some(owners))
            }
        };
        let batch = match batch_result {
            Ok(batch) => batch,
            Err(fault) => {
                fail_gate(&mut state, fault);
                self.wake.notify_all();
                return Err(fault);
            }
        };
        let permit = match state.coordinator.grant(batch) {
            Ok(permit) => permit,
            Err(error) => {
                state.pending_request = None;
                state.pending_loaded_worlds = None;
                state.response = Some(None);
                self.wake.notify_all();
                return Err(coordinator_fault(error));
            }
        };
        let sequence = permit.sequence();
        state.granted_ticks = state.granted_ticks.saturating_add(1);
        state.permit = Some(permit);
        state.active_world_owners = owners;
        state.world_time_progress.clear();
        state.pending_world_time_callback_write = None;
        state.world_time_callback_write_used = false;
        state.tick_started = false;
        state.transaction_taken = false;
        state.pending_request = None;
        state.pending_loaded_worlds = None;
        state.pending_rust_world_time_admitted = false;
        state.response = Some(Some(sequence));
        self.wake.notify_all();
        Ok(true)
    }

    /// Called by Mixin immediately before it allows the original Java tick body.
    pub fn begin_tick(&self, sequence: u64) -> bool {
        let mut state = lock_state(&self.state);
        let Some(permit) = state.permit.as_ref() else {
            return false;
        };
        if permit.sequence() != sequence || !permit.try_begin_tick() {
            state.coordinator.close();
            state.permit = None;
            return false;
        }
        state.tick_started = true;
        true
    }

    /// Registers the exact Rust-issued START block observation before Java invokes Vanilla.
    #[cfg(any(test, feature = "jvm-callback"))]
    pub(crate) fn observe_player_action_start(
        &self,
        tick_sequence: u64,
        observation: M3PlayerActionStartObservation,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let active_tick = state.coordinator.is_admitted()
            && state.tick_started
            && state.transaction_taken
            && state
                .permit
                .as_ref()
                .is_some_and(|permit| permit.sequence() == tick_sequence);
        let valid_identity = observation.world_id == state.coordinator.world_id()
            && state.coordinator.epoch() == Some(observation.epoch)
            && matches!(
                observation.result_block_id.as_str(),
                "minecraft:air" | "minecraft:gold_block" | "minecraft:stone"
            );
        let previous_revision_is_durable =
            state.last_world_revision == state.last_durable_world_revision;
        if !self.require_rust_player_action_world_mutation
            || !active_tick
            || !valid_identity
            || !previous_revision_is_durable
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        let durable_revision = state.last_durable_world_revision;
        if state
            .world_block_authority
            .observe_player_action_start(observation.clone(), durable_revision)
            .is_err()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        println!(
            concat!(
                "RS_FABRIC_M3_RUST_WORLD_BLOCK_BASELINE_ACCEPTED sequence={} operation_sequence={} ",
                "idempotency_key={} generation={} player_uuid={} dimension={} position={},{},{} ",
                "block={} state_id={} revision={}"
            ),
            tick_sequence,
            observation.operation_sequence,
            observation.idempotency_key,
            observation.session_generation,
            observation.player_uuid,
            observation.dimension,
            observation.position.0,
            observation.position.1,
            observation.position.2,
            observation.block_id,
            observation.block_state_id,
            state.last_durable_world_revision,
        );
        Ok(())
    }

    /// Clears only the matching uncommitted START observation after Rust admits ABORT.
    #[allow(clippy::too_many_arguments)]
    pub fn cancel_player_action_start(
        &self,
        tick_sequence: u64,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let valid_tick = state.coordinator.is_admitted()
            && state.tick_started
            && state.transaction_taken
            && state
                .permit
                .as_ref()
                .is_some_and(|permit| permit.sequence() == tick_sequence);
        if !self.require_rust_player_action_world_mutation
            || !valid_tick
            || state
                .world_block_authority
                .cancel_player_action_start(
                    operation_sequence,
                    idempotency_key,
                    session_generation,
                    player_uuid,
                    position,
                    start_packet_sequence,
                )
                .is_err()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        Ok(())
    }

    /// Registers the exact Rust-issued STOP operation before its packet is handed to Java.
    ///
    /// `Ok(true)` makes the expectation the sole registered action; `Ok(false)` keeps it
    /// queued behind the durable journal. An expectation whose age or identity expired
    /// while it waited is reported as a per-session rejection, not a gate failure.
    pub fn register_player_action_world_expectation(
        &self,
        expectation: M3PlayerActionWorldExpectation,
    ) -> Result<bool, TickGateFault> {
        match self.register_player_action_world_expectation_outcome(expectation)? {
            M3PlayerActionRegistration::Registered => Ok(true),
            M3PlayerActionRegistration::Backpressured => Ok(false),
            M3PlayerActionRegistration::SessionRejected => Err(TickGateFault::InvalidWorldSnapshot),
        }
    }

    /// Like `register_player_action_world_expectation`, but reports an expired waiting
    /// expectation as `SessionRejected` while the gate stays healthy. Only a world,
    /// admission, or slot invariant violation fails the gate.
    pub fn register_player_action_world_expectation_outcome(
        &self,
        expectation: M3PlayerActionWorldExpectation,
    ) -> Result<M3PlayerActionRegistration, TickGateFault> {
        let mut state = lock_state(&self.state);
        self.check_transaction_deadline_locked(&mut state, Instant::now())?;
        let admitted_world = state.coordinator.is_admitted()
            && expectation.world_id() == state.coordinator.world_id();
        let slot_used =
            state.registered_player_action.is_some() || state.active_player_action.is_some();
        if !admitted_world || (slot_used && !self.require_player_action_world_commit) {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        // The epoch can change only through a coordinator restart, and the expectation deadline is
        // the STOP's world-receipt deadline: MAX_PLAYER_ACTION_WORLD_RECEIPT_AGE from the STOP's
        // observation (the replayed time for a deferred STOP) in the durable configuration. It is
        // not the START's MAX_PLAYER_ACTION_AGE bound, which is enforced before the STOP is observed.
        // Both are properties of the waiting client action, so the owning session is rejected and
        // the gate keeps running. The caller must then cancel the tracker's receipt state for that
        // session, or its expired pending receipt fails the next deadline check.
        // This check precedes the journal capacity check so a held expectation is never retried
        // after it expired.
        let epoch_matches = state.coordinator.epoch() == Some(expectation.epoch());
        if !epoch_matches || Instant::now() >= expectation.deadline() {
            return Ok(M3PlayerActionRegistration::SessionRejected);
        }

        if self.require_player_action_world_commit {
            if slot_used {
                return Ok(M3PlayerActionRegistration::Backpressured);
            }
            match state
                .required_receipt_journal_mut()
                .prepare_next_batch_capacity()
            {
                Ok(true) => {}
                Ok(false) => return Ok(M3PlayerActionRegistration::Backpressured),
                Err(_) => {
                    fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                    self.wake.notify_all();
                    return Err(TickGateFault::InvalidWorldCommitReceipt);
                }
            }
        }
        state.registered_player_action_after_tick_sequence = Some(
            state
                .permit
                .as_ref()
                .map_or(state.acknowledged_ticks, |permit| permit.sequence()),
        );
        state.registered_player_action = Some(expectation);
        Ok(M3PlayerActionRegistration::Registered)
    }

    /// Binds the dispatched STOP operation to the currently active Java tick.
    #[allow(clippy::too_many_arguments)]
    pub fn begin_player_action_world_commit(
        &self,
        tick_sequence: u64,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
    ) -> Result<u64, TickGateFault> {
        self.begin_player_action_world_commit_inner(
            tick_sequence,
            operation_sequence,
            idempotency_key,
            session_generation,
            player_uuid,
            position,
            start_packet_sequence,
            completion_packet_sequence,
            None,
        )
    }

    /// Binds STOP and asks Rust to derive the bounded Glass-to-Air transition from the exact
    /// observed START baseline and the live Survival/hand facts collected before Vanilla runs.
    #[allow(clippy::too_many_arguments)]
    pub fn begin_rust_player_action_world_mutation(
        &self,
        tick_sequence: u64,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
        before_block_id: String,
        before_block_state_id: i32,
        main_hand_empty: bool,
        off_hand_empty: bool,
        survival_mode: bool,
        result_block_state_id: i32,
    ) -> Result<u64, TickGateFault> {
        self.begin_player_action_world_commit_inner(
            tick_sequence,
            operation_sequence,
            idempotency_key,
            session_generation,
            player_uuid,
            position,
            start_packet_sequence,
            completion_packet_sequence,
            Some(RustPlayerActionWorldMutationInput::GlassBreak(
                RustPlayerGlassBreakMutationInput {
                    before_block_id,
                    before_block_state_id,
                    result_block_state_id,
                    main_hand_empty,
                    off_hand_empty,
                    survival_mode,
                },
            )),
        )
    }

    /// Binds one Rust-authorized, single-packet Stone placement to its exact inventory facts.
    #[allow(clippy::too_many_arguments)]
    pub fn begin_rust_player_block_placement_world_mutation(
        &self,
        tick_sequence: u64,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        packet_sequence: u32,
        before_block_id: String,
        before_block_state_id: i32,
        main_hand_item_id: String,
        main_hand_count: u8,
        off_hand_item_id: String,
        off_hand_count: u8,
        survival_mode: bool,
        result_block_state_id: i32,
    ) -> Result<u64, TickGateFault> {
        self.begin_player_action_world_commit_inner(
            tick_sequence,
            operation_sequence,
            idempotency_key,
            session_generation,
            player_uuid,
            position,
            packet_sequence,
            packet_sequence,
            Some(RustPlayerActionWorldMutationInput::StonePlacement(
                RustPlayerStonePlacementMutationInput {
                    before_block_id,
                    before_block_state_id,
                    result_block_state_id,
                    main_hand_item_id,
                    main_hand_count,
                    off_hand_item_id,
                    off_hand_count,
                    survival_mode,
                },
            )),
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn begin_player_action_world_commit_inner(
        &self,
        tick_sequence: u64,
        operation_sequence: u64,
        idempotency_key: Uuid,
        session_generation: u64,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_packet_sequence: u32,
        completion_packet_sequence: u32,
        mutation_input: Option<RustPlayerActionWorldMutationInput>,
    ) -> Result<u64, TickGateFault> {
        let on_owner_thread = self.on_owner_thread();
        let mut state = lock_state(&self.state);
        let valid_tick = state.coordinator.is_admitted()
            && state.tick_started
            && state.transaction_taken
            && state
                .permit
                .as_ref()
                .is_some_and(|permit| permit.sequence() == tick_sequence)
            && state.active_player_action.is_none();
        let Some(expectation) = state.registered_player_action.clone() else {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        };
        if !valid_tick
            || Instant::now() >= expectation.deadline()
            || !expectation.matches_dispatch(
                operation_sequence,
                idempotency_key,
                session_generation,
                player_uuid,
                position,
                start_packet_sequence,
                completion_packet_sequence,
            )
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        let mutation_matches_result = match mutation_input.as_ref() {
            Some(RustPlayerActionWorldMutationInput::GlassBreak(_)) => matches!(
                expectation.result_block_id(),
                "minecraft:air" | "minecraft:gold_block"
            ),
            Some(RustPlayerActionWorldMutationInput::StonePlacement(_)) => {
                expectation.result_block_id() == "minecraft:stone"
            }
            None => true,
        };
        if (!self.require_rust_player_action_world_mutation && mutation_input.is_some())
            || !mutation_matches_result
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        let commit_revision = if self.require_player_action_world_commit {
            if state.pending_world_commit_revision.is_some()
                || state.pending_world_commit_receipt.is_some()
            {
                fail_gate(&mut state, TickGateFault::DuplicateWorldCommitReceipt);
                self.wake.notify_all();
                return Err(TickGateFault::DuplicateWorldCommitReceipt);
            }
            match state.last_world_revision.checked_add(1) {
                Some(revision) if revision > 0 && revision <= MAX_JAVA_WORLD_COMMIT_REVISION => {
                    revision
                }
                _ => {
                    fail_gate(&mut state, TickGateFault::WorldCommitRevisionMismatch);
                    self.wake.notify_all();
                    return Err(TickGateFault::WorldCommitRevisionMismatch);
                }
            }
        } else {
            0
        };
        if commit_revision != 0 {
            let now = Instant::now();
            let (protocol_version, permit_world_id, permit_epoch, permit_key, input_bytes) = {
                let permit = state
                    .permit
                    .as_ref()
                    .expect("valid active tick has a permit");
                (
                    permit.protocol_version(),
                    permit.world_id(),
                    permit.epoch(),
                    permit.idempotency_key(),
                    permit.input_batch().to_vec(),
                )
            };
            let reservation = state
                .required_receipt_journal_mut()
                .admit_or_replay_with_clock(
                    M3ReceiptJournalRequest {
                        protocol_version,
                        world_id: permit_world_id,
                        epoch: permit_epoch,
                        sequence: commit_revision,
                        idempotency_key: permit_key,
                        operation_count: 1,
                        object_handles: &[],
                        encoded_request: &input_bytes,
                        on_owner_thread,
                        permit_deadline: now + TICK_PERMIT_DEADLINE,
                        callback_deadline: now + CROSS_LANGUAGE_CALLBACK_DEADLINE,
                    },
                    // No object handles are passed on this path, so the validator is never
                    // consulted; any handle that ever appears here is rejected.
                    |_| false,
                    Instant::now,
                );
            if !matches!(reservation, Ok(JournalAdmission::Reserved { .. })) {
                fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                self.wake.notify_all();
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
        }
        if let Some(input) = mutation_input.as_ref() {
            let tick_idempotency_key = state
                .permit
                .as_ref()
                .expect("valid active tick has a permit")
                .idempotency_key();
            let prepared = match input {
                RustPlayerActionWorldMutationInput::GlassBreak(input) => {
                    state.world_block_authority.prepare_vanilla_glass_break(
                        tick_sequence,
                        tick_idempotency_key,
                        operation_sequence,
                        idempotency_key,
                        session_generation,
                        player_uuid,
                        position,
                        start_packet_sequence,
                        completion_packet_sequence,
                        &input.before_block_id,
                        input.before_block_state_id,
                        input.main_hand_empty,
                        input.off_hand_empty,
                        input.survival_mode,
                        expectation.result_block_id(),
                        input.result_block_state_id,
                        commit_revision,
                    )
                }
                RustPlayerActionWorldMutationInput::StonePlacement(input) => {
                    state.world_block_authority.prepare_vanilla_stone_placement(
                        tick_sequence,
                        tick_idempotency_key,
                        operation_sequence,
                        idempotency_key,
                        session_generation,
                        player_uuid,
                        position,
                        start_packet_sequence,
                        &input.before_block_id,
                        input.before_block_state_id,
                        &input.main_hand_item_id,
                        input.main_hand_count,
                        &input.off_hand_item_id,
                        input.off_hand_count,
                        input.survival_mode,
                        expectation.result_block_id(),
                        input.result_block_state_id,
                        commit_revision,
                    )
                }
            };
            if prepared.is_err() {
                fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
                self.wake.notify_all();
                return Err(TickGateFault::InvalidWorldSnapshot);
            }
        }
        state
            .registered_player_action
            .take()
            .expect("registered action expectation was checked above");
        state.registered_player_action_after_tick_sequence = None;
        state.active_player_action = Some(ActivePlayerActionWorldExpectation {
            tick_sequence,
            expectation,
            receipt_recorded: false,
            rust_world_mutation: mutation_input.is_some(),
        });
        state.pending_world_commit_revision = (commit_revision != 0).then_some(commit_revision);
        Ok(commit_revision)
    }

    /// Commits one exact Rust mutation, then authorizes its one-shot projection through the
    /// Minecraft setter. The Java receipt acknowledges materialization; it does not choose
    /// or commit the resulting state.
    #[allow(clippy::too_many_arguments)]
    pub fn authorize_rust_player_action_world_write(
        &self,
        tick_sequence: u64,
        world_id: Uuid,
        epoch: Uuid,
        dimension: &str,
        position: (i32, i32, i32),
        before_block_id: &str,
        before_block_state_id: i32,
        after_block_id: &str,
        after_block_state_id: i32,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldCommitReceiptOutsideActiveTick)?;
            let active = state
                .active_player_action
                .as_ref()
                .filter(|active| {
                    active.tick_sequence == tick_sequence && active.rust_world_mutation
                })
                .ok_or(TickGateFault::InvalidWorldCommitReceipt)?;
            if !state.tick_started
                || !state.transaction_taken
                || permit.sequence() != tick_sequence
                || permit.world_id() != world_id
                || permit.epoch() != epoch
                || active.expectation.world_id() != world_id
                || active.expectation.epoch() != epoch
            {
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
            state
                .world_block_authority
                .authorize_pending_write(
                    tick_sequence,
                    world_id,
                    epoch,
                    dimension,
                    position,
                    before_block_id,
                    before_block_state_id,
                    after_block_id,
                    after_block_state_id,
                )
                .map_err(|_| TickGateFault::InvalidWorldCommitReceipt)
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        let Some(committed_state) = state.world_block_authority.current() else {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        };
        let Some(active_action) = state
            .active_player_action
            .as_ref()
            .filter(|active| active.tick_sequence == tick_sequence)
        else {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        };
        println!(
            concat!(
                "RS_FABRIC_M3_RUST_WORLD_MUTATION_COMMITTED sequence={} operation_sequence={} ",
                "idempotency_key={} world_id={} epoch={} ",
                "dimension={} position={},{},{} before={} before_state_id={} ",
                "vanilla_write_after={} vanilla_write_state_id={} rust_committed_after={} ",
                "rust_committed_state_id={} revision={} projection_pending=true authority=rust"
            ),
            tick_sequence,
            active_action.expectation.operation_sequence(),
            active_action.expectation.idempotency_key(),
            world_id,
            epoch,
            dimension,
            position.0,
            position.1,
            position.2,
            before_block_id,
            before_block_state_id,
            after_block_id,
            after_block_state_id,
            committed_state.block_id,
            committed_state.block_state_id,
            committed_state.revision
        );
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    pub fn authorize_rust_player_action_callback_world_write(
        &self,
        tick_sequence: u64,
        world_id: Uuid,
        epoch: Uuid,
        dimension: &str,
        position: (i32, i32, i32),
        callback_id: &str,
        before_block_id: &str,
        before_block_state_id: i32,
        after_block_id: &str,
        after_block_state_id: i32,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldCommitReceiptOutsideActiveTick)?;
            let active = state
                .active_player_action
                .as_ref()
                .filter(|active| {
                    active.tick_sequence == tick_sequence && active.rust_world_mutation
                })
                .ok_or(TickGateFault::InvalidWorldCommitReceipt)?;
            if !state.tick_started
                || !state.transaction_taken
                || permit.sequence() != tick_sequence
                || permit.world_id() != world_id
                || permit.epoch() != epoch
                || active.expectation.world_id() != world_id
                || active.expectation.epoch() != epoch
                || active.expectation.result_block_id() != "minecraft:gold_block"
            {
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
            state
                .world_block_authority
                .authorize_pending_callback_write(
                    tick_sequence,
                    world_id,
                    epoch,
                    dimension,
                    position,
                    callback_id,
                    before_block_id,
                    before_block_state_id,
                    after_block_id,
                    after_block_state_id,
                )
                .map_err(|_| TickGateFault::InvalidWorldCommitReceipt)
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        Ok(())
    }

    /// Transfers the one granted transaction to the live Java tick exactly
    /// once. A completed tick cannot be acknowledged without consuming it.
    pub fn take_started_transaction(&self, sequence: u64) -> Option<Box<[u8]>> {
        let mut state = lock_state(&self.state);
        if !state.tick_started || state.transaction_taken {
            return None;
        }
        let permit = state.permit.as_ref()?;
        if permit.sequence() != sequence {
            state.coordinator.close();
            state.permit = None;
            return None;
        }
        let bytes = permit.input_batch().into();
        state.transaction_taken = true;
        Some(bytes)
    }

    /// Returns the idempotency key only while this exact permit has started
    /// and its transaction has been consumed by the Java server thread.
    pub fn active_transaction_idempotency_key(&self, sequence: u64) -> Option<Uuid> {
        let state = lock_state(&self.state);
        if !state.coordinator.is_admitted() || !state.tick_started || !state.transaction_taken {
            return None;
        }
        let permit = state.permit.as_ref()?;
        (permit.sequence() == sequence).then_some(permit.idempotency_key())
    }

    /// Issues the Rust-computed first half of the exact live Overworld time transition.
    /// Java commits this game-time value, runs Minecraft's scheduled-event callback, then
    /// asks Rust to compute the daylight transition from the resulting live day-time value.
    pub fn begin_world_time_tick(
        &self,
        sequence: u64,
        dimension: String,
        current_game_time: i64,
        current_day_time: i64,
        should_tick_time: bool,
    ) -> Result<M3WorldTimeTransaction, TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            if self.input_mode != M3TickInputMode::RustWorldTime
                || !state.coordinator.is_admitted()
                || !state.tick_started
                || !state.transaction_taken
            {
                return Err(TickGateFault::WorldTimeOutsideActiveTick);
            }
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldTimeOutsideActiveTick)?;
            if permit.sequence() != sequence {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            let identity = (permit.world_id(), permit.epoch(), permit.idempotency_key());
            let assignment = state
                .active_world_owners
                .as_ref()
                .and_then(|owners| {
                    owners
                        .assignments()
                        .iter()
                        .find(|owner| owner.dimension_id() == dimension)
                })
                .ok_or(TickGateFault::InvalidWorldOwnerMap)?;
            if assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0 {
                return Err(TickGateFault::InvalidWorldOwnerMap);
            }
            if state.world_time_progress.contains_key(&dimension) {
                return Err(TickGateFault::DuplicateWorldTimeTransition);
            }
            match state.world_time_authority.get(&dimension).copied() {
                Some(authority)
                    if authority.game_time != current_game_time
                        || authority.day_time != current_day_time =>
                {
                    return Err(TickGateFault::WorldTimeStateDiverged);
                }
                Some(_) => {}
                None if state.world_time_authority.len() >= MAX_TRACKED_RUST_WORLD_TIME_DOMAINS => {
                    return Err(TickGateFault::WorldTimeAuthorityStateLimitExceeded);
                }
                None => {
                    state.world_time_authority.insert(
                        dimension.clone(),
                        WorldTimeAuthorityState {
                            game_time: current_game_time,
                            day_time: current_day_time,
                        },
                    );
                }
            }

            let (phase, after, progress) = if should_tick_time {
                let after = M3WorldTimeTransaction::advance_game_time(current_game_time);
                (
                    M3WorldTimePhase::GameTime,
                    after,
                    WorldTimeProgress::AwaitingGameTimeCommit {
                        expected_after: after,
                    },
                )
            } else {
                (
                    M3WorldTimePhase::Skipped,
                    current_game_time,
                    WorldTimeProgress::AwaitingSkippedCommit {
                        expected_value: current_game_time,
                    },
                )
            };
            let transaction = M3WorldTimeTransaction::new(
                identity.0,
                identity.1,
                identity.2,
                sequence,
                dimension.clone(),
                phase,
                current_game_time,
                after,
            )
            .map_err(|_| TickGateFault::InvalidWorldTimeTransaction)?;
            state.world_time_progress.insert(dimension, progress);
            Ok(transaction)
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        result
    }

    /// Advances the active time phase only after Java read back the value committed to the
    /// canonical live world properties. A missing, repeated, reordered, or mismatched receipt
    /// makes the tick ineligible for acknowledgement.
    pub fn record_world_time_commit(
        &self,
        sequence: u64,
        dimension: String,
        phase: M3WorldTimePhase,
        observed_value: i64,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            if self.input_mode != M3TickInputMode::RustWorldTime
                || !state.coordinator.is_admitted()
                || !state.tick_started
                || !state.transaction_taken
            {
                return Err(TickGateFault::WorldTimeOutsideActiveTick);
            }
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldTimeOutsideActiveTick)?;
            if permit.sequence() != sequence {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            let assignment = state
                .active_world_owners
                .as_ref()
                .and_then(|owners| {
                    owners
                        .assignments()
                        .iter()
                        .find(|owner| owner.dimension_id() == dimension)
                })
                .ok_or(TickGateFault::InvalidWorldOwnerMap)?;
            if assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0 {
                return Err(TickGateFault::InvalidWorldOwnerMap);
            }
            let progress = state
                .world_time_progress
                .get(&dimension)
                .copied()
                .ok_or(TickGateFault::WorldTimePhaseMismatch)?;
            let mut authority = state
                .world_time_authority
                .get(&dimension)
                .copied()
                .ok_or(TickGateFault::WorldTimeStateDiverged)?;
            let next_progress = match (progress, phase) {
                (
                    WorldTimeProgress::AwaitingGameTimeCommit { expected_after },
                    M3WorldTimePhase::GameTime,
                ) if observed_value == expected_after => {
                    authority.game_time = observed_value;
                    WorldTimeProgress::AwaitingDayTime
                }
                (
                    WorldTimeProgress::AwaitingSkippedCommit { expected_value },
                    M3WorldTimePhase::Skipped,
                ) if observed_value == expected_value => {
                    authority.game_time = observed_value;
                    WorldTimeProgress::Complete
                }
                (
                    WorldTimeProgress::AwaitingDayTimeCommit { expected_after },
                    M3WorldTimePhase::DayTime,
                ) if observed_value == expected_after => {
                    authority.day_time = observed_value;
                    WorldTimeProgress::Complete
                }
                _ => return Err(TickGateFault::WorldTimeCommitMismatch),
            };
            state
                .world_time_progress
                .insert(dimension.clone(), next_progress);
            state.world_time_authority.insert(dimension, authority);
            Ok(())
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        self.wake.notify_all();
        result
    }

    /// Authorizes at most one exact time-field mutation during the pinned Java scheduled-event
    /// callback between Rust's game-time and day-time phases.
    #[allow(clippy::too_many_arguments)]
    pub fn authorize_world_time_callback_write(
        &self,
        world_id: Uuid,
        epoch: Uuid,
        sequence: u64,
        operation_sequence: u64,
        dimension: String,
        callback_id: String,
        field: M3WorldTimeField,
        current_game_time: i64,
        current_day_time: i64,
        requested_value: i64,
    ) -> Result<Option<M3WorldTimeCallbackTransaction>, TickGateFault> {
        let Some(callback_id) = M3WorldTimeCallbackId::parse(&callback_id) else {
            return Ok(None);
        };
        let mut state = lock_state(&self.state);
        let result = (|| {
            if self.input_mode != M3TickInputMode::RustWorldTime
                || !state.coordinator.is_admitted()
                || !state.tick_started
                || !state.transaction_taken
            {
                return Err(TickGateFault::WorldTimeOutsideActiveTick);
            }
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldTimeOutsideActiveTick)?;
            if permit.sequence() != sequence {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            if permit.world_id() != world_id || permit.epoch() != epoch {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            if operation_sequence != 1
                || state.world_time_callback_write_used
                || state.pending_world_time_callback_write.is_some()
            {
                return Err(TickGateFault::WorldTimeCommitMismatch);
            }
            if state.world_time_progress.get(&dimension)
                != Some(&WorldTimeProgress::AwaitingDayTime)
            {
                return Err(TickGateFault::WorldTimePhaseMismatch);
            }
            let assignment = state
                .active_world_owners
                .as_ref()
                .and_then(|owners| {
                    owners
                        .assignments()
                        .iter()
                        .find(|owner| owner.dimension_id() == dimension)
                })
                .ok_or(TickGateFault::InvalidWorldOwnerMap)?;
            if assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0 {
                return Err(TickGateFault::InvalidWorldOwnerMap);
            }
            let authority = state
                .world_time_authority
                .get(&dimension)
                .copied()
                .ok_or(TickGateFault::WorldTimeStateDiverged)?;
            if authority.game_time != current_game_time || authority.day_time != current_day_time {
                return Err(TickGateFault::WorldTimeStateDiverged);
            }
            let before = match field {
                M3WorldTimeField::GameTime => current_game_time,
                M3WorldTimeField::DayTime => current_day_time,
            };
            let transaction = M3WorldTimeCallbackTransaction::new(
                world_id,
                epoch,
                Uuid::new_v4(),
                sequence,
                operation_sequence,
                dimension,
                callback_id,
                field,
                before,
                requested_value,
            )
            .map_err(|_| TickGateFault::InvalidWorldTimeTransaction)?;
            state.pending_world_time_callback_write = Some(transaction.clone());
            Ok(transaction)
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        self.wake.notify_all();
        result.map(Some)
    }

    /// Records the exact live setter result before Java can continue to the next world-time phase.
    pub fn record_world_time_callback_write(
        &self,
        transaction: M3WorldTimeCallbackTransaction,
        observed_value: i64,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            if self.input_mode != M3TickInputMode::RustWorldTime
                || !state.coordinator.is_admitted()
                || !state.tick_started
                || !state.transaction_taken
            {
                return Err(TickGateFault::WorldTimeOutsideActiveTick);
            }
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldTimeOutsideActiveTick)?;
            if transaction.world_id() != permit.world_id()
                || transaction.epoch() != permit.epoch()
                || transaction.sequence() != permit.sequence()
            {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            if state.pending_world_time_callback_write.as_ref() != Some(&transaction)
                || state.world_time_callback_write_used
                || transaction.operation_sequence() != 1
                || observed_value != transaction.after()
                || state.world_time_progress.get(transaction.dimension())
                    != Some(&WorldTimeProgress::AwaitingDayTime)
            {
                return Err(TickGateFault::WorldTimeCommitMismatch);
            }
            let authority = state
                .world_time_authority
                .get_mut(transaction.dimension())
                .ok_or(TickGateFault::WorldTimeStateDiverged)?;
            let current = match transaction.field() {
                M3WorldTimeField::GameTime => &mut authority.game_time,
                M3WorldTimeField::DayTime => &mut authority.day_time,
            };
            if *current != transaction.before() {
                return Err(TickGateFault::WorldTimeStateDiverged);
            }
            *current = observed_value;
            state.pending_world_time_callback_write = None;
            state.world_time_callback_write_used = true;
            Ok(())
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        self.wake.notify_all();
        result
    }

    /// Completes Rust's daylight transition after Java has run the exact vanilla scheduled-event callback.
    pub fn finish_world_time_tick(
        &self,
        sequence: u64,
        dimension: String,
        current_game_time: i64,
        current_day_time: i64,
        do_daylight_cycle: bool,
    ) -> Result<M3WorldTimeTransaction, TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            if self.input_mode != M3TickInputMode::RustWorldTime
                || !state.coordinator.is_admitted()
                || !state.tick_started
                || !state.transaction_taken
            {
                return Err(TickGateFault::WorldTimeOutsideActiveTick);
            }
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldTimeOutsideActiveTick)?;
            if permit.sequence() != sequence {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            let identity = (permit.world_id(), permit.epoch(), permit.idempotency_key());
            let progress = state
                .world_time_progress
                .get(&dimension)
                .copied()
                .ok_or(TickGateFault::WorldTimePhaseMismatch)?;
            if progress != WorldTimeProgress::AwaitingDayTime {
                return Err(TickGateFault::WorldTimePhaseMismatch);
            }
            let assignment = state
                .active_world_owners
                .as_ref()
                .and_then(|owners| {
                    owners
                        .assignments()
                        .iter()
                        .find(|owner| owner.dimension_id() == dimension)
                })
                .ok_or(TickGateFault::InvalidWorldOwnerMap)?;
            if assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0 {
                return Err(TickGateFault::InvalidWorldOwnerMap);
            }
            if state.pending_world_time_callback_write.is_some() {
                return Err(TickGateFault::WorldTimeCommitMismatch);
            }
            let authority = state
                .world_time_authority
                .get(&dimension)
                .copied()
                .ok_or(TickGateFault::WorldTimeStateDiverged)?;
            if authority.game_time != current_game_time || authority.day_time != current_day_time {
                return Err(TickGateFault::WorldTimeStateDiverged);
            }
            let after =
                M3WorldTimeTransaction::advance_day_time(current_day_time, do_daylight_cycle);
            let transaction = M3WorldTimeTransaction::new(
                identity.0,
                identity.1,
                identity.2,
                sequence,
                dimension.clone(),
                M3WorldTimePhase::DayTime,
                current_day_time,
                after,
            )
            .map_err(|_| TickGateFault::InvalidWorldTimeTransaction)?;
            state.world_time_progress.insert(
                dimension,
                WorldTimeProgress::AwaitingDayTimeCommit {
                    expected_after: transaction.after(),
                },
            );
            Ok(transaction)
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        result
    }

    /// Requires the exact Rust-owned time values to remain canonical through the
    /// end of the live Java server tick before that tick may be acknowledged.
    pub fn validate_world_time_state(
        &self,
        sequence: u64,
        dimension: String,
        observed_game_time: i64,
        observed_day_time: i64,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            if self.input_mode != M3TickInputMode::RustWorldTime
                || !state.coordinator.is_admitted()
                || !state.tick_started
                || !state.transaction_taken
            {
                return Err(TickGateFault::WorldTimeOutsideActiveTick);
            }
            let permit = state
                .permit
                .as_ref()
                .ok_or(TickGateFault::WorldTimeOutsideActiveTick)?;
            if permit.sequence() != sequence {
                return Err(TickGateFault::WorldTimeSequenceMismatch);
            }
            let assignment = state
                .active_world_owners
                .as_ref()
                .and_then(|owners| {
                    owners
                        .assignments()
                        .iter()
                        .find(|owner| owner.dimension_id() == dimension)
                })
                .ok_or(TickGateFault::InvalidWorldOwnerMap)?;
            if assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0 {
                return Err(TickGateFault::InvalidWorldOwnerMap);
            }
            if state.world_time_progress.get(&dimension) != Some(&WorldTimeProgress::Complete) {
                return Err(TickGateFault::WorldTimePhaseMismatch);
            }
            let authority = state
                .world_time_authority
                .get(&dimension)
                .ok_or(TickGateFault::WorldTimeStateDiverged)?;
            if authority.game_time != observed_game_time || authority.day_time != observed_day_time
            {
                return Err(TickGateFault::WorldTimeStateDiverged);
            }
            state
                .world_time_progress
                .insert(dimension, WorldTimeProgress::Validated);
            Ok(())
        })();
        if let Err(fault) = result {
            fail_gate(&mut state, fault);
            self.wake.notify_all();
            return Err(fault);
        }
        self.wake.notify_all();
        result
    }

    #[allow(clippy::too_many_arguments)]
    pub fn record_world_snapshot(
        &self,
        sequence: u64,
        session_generation: u64,
        player_uuid: Uuid,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        block_id: String,
        block_state_id: i32,
        player_action_receipt: Option<M3PlayerActionWorldReceipt>,
    ) -> Result<(), TickGateFault> {
        self.record_world_snapshot_with_clock(
            sequence,
            session_generation,
            player_uuid,
            dimension,
            x,
            y,
            z,
            block_id,
            block_state_id,
            player_action_receipt,
            Instant::now,
        )
    }

    #[allow(clippy::too_many_arguments)]
    #[cfg(test)]
    fn record_world_snapshot_at(
        &self,
        sequence: u64,
        session_generation: u64,
        player_uuid: Uuid,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        block_id: String,
        block_state_id: i32,
        player_action_receipt: Option<M3PlayerActionWorldReceipt>,
        now: Instant,
    ) -> Result<(), TickGateFault> {
        self.record_world_snapshot_with_clock(
            sequence,
            session_generation,
            player_uuid,
            dimension,
            x,
            y,
            z,
            block_id,
            block_state_id,
            player_action_receipt,
            || now,
        )
    }

    #[allow(clippy::too_many_arguments)]
    fn record_world_snapshot_with_clock(
        &self,
        sequence: u64,
        session_generation: u64,
        player_uuid: Uuid,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        block_id: String,
        block_state_id: i32,
        player_action_receipt: Option<M3PlayerActionWorldReceipt>,
        now: impl FnOnce() -> Instant,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        if state.last_world_commit_requires_playerdata {
            fail_gate(
                &mut state,
                TickGateFault::PreviousPlayerDataCommitNotDurable,
            );
            self.wake.notify_all();
            return Err(TickGateFault::PreviousPlayerDataCommitNotDurable);
        }
        let now = now();
        let Some((permit_sequence, world_id, epoch, idempotency_key)) =
            state.permit.as_ref().map(|permit| {
                (
                    permit.sequence(),
                    permit.world_id(),
                    permit.epoch(),
                    permit.idempotency_key(),
                )
            })
        else {
            fail_gate(&mut state, TickGateFault::WorldSnapshotOutsideActiveTick);
            self.wake.notify_all();
            return Err(TickGateFault::WorldSnapshotOutsideActiveTick);
        };
        if !state.tick_started || !state.transaction_taken {
            fail_gate(&mut state, TickGateFault::WorldSnapshotOutsideActiveTick);
            self.wake.notify_all();
            return Err(TickGateFault::WorldSnapshotOutsideActiveTick);
        }
        if permit_sequence != sequence {
            fail_gate(&mut state, TickGateFault::WorldSnapshotSequenceMismatch);
            self.wake.notify_all();
            return Err(TickGateFault::WorldSnapshotSequenceMismatch);
        }
        if state
            .last_world_snapshot
            .as_ref()
            .is_some_and(|snapshot| sequence <= snapshot.sequence())
        {
            fail_gate(&mut state, TickGateFault::DuplicateWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::DuplicateWorldSnapshot);
        }
        if state
            .active_player_action
            .as_ref()
            .is_some_and(|active| now >= active.expectation.deadline())
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        let snapshot = match M3WorldSnapshot::new_at(
            world_id,
            epoch,
            idempotency_key,
            sequence,
            session_generation,
            player_uuid,
            dimension,
            x,
            y,
            z,
            block_id,
            block_state_id,
            player_action_receipt,
            now,
        ) {
            Ok(snapshot) => snapshot,
            Err(_) => {
                fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
                self.wake.notify_all();
                return Err(TickGateFault::InvalidWorldSnapshot);
            }
        };
        let action_receipt_matches = match (
            state.active_player_action.as_ref(),
            snapshot.player_action_receipt(),
        ) {
            (Some(active), Some(_)) if active.tick_sequence == sequence => {
                active.expectation.matches_snapshot(&snapshot) && !active.receipt_recorded
            }
            (None, None) => true,
            _ => false,
        };
        if !action_receipt_matches {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldSnapshot);
        }
        if let Some(active) = state.active_player_action.as_mut() {
            active.receipt_recorded = true;
        }
        state.last_playerdata_readback_receipt = None;
        state.last_world_snapshot = Some(snapshot);
        Ok(())
    }

    pub fn last_world_snapshot(&self) -> Option<M3WorldSnapshot> {
        lock_state(&self.state).last_world_snapshot.clone()
    }

    /// Records the exact live Java result of one Rust-authorized world mutation.
    /// This only acknowledges application; it is not a durable save receipt.
    #[allow(clippy::too_many_arguments)]
    pub fn record_world_commit_receipt(
        &self,
        sequence: u64,
        revision: u64,
        dimension: String,
        x: i32,
        y: i32,
        z: i32,
        before_block_id: String,
        before_block_state_id: i32,
        after_block_id: String,
        after_block_state_id: i32,
    ) -> Result<(), TickGateFault> {
        let on_owner_thread = self.on_owner_thread();
        let mut state = lock_state(&self.state);
        let result = (|| {
            let marker_fixture = self.input_mode == M3TickInputMode::MarkerFixture;
            if !marker_fixture && !self.require_player_action_world_commit {
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
            let Some(permit) = state.permit.as_ref() else {
                return Err(TickGateFault::WorldCommitReceiptOutsideActiveTick);
            };
            if !state.tick_started || !state.transaction_taken {
                return Err(TickGateFault::WorldCommitReceiptOutsideActiveTick);
            }
            if permit.sequence() != sequence {
                return Err(TickGateFault::WorldCommitSequenceMismatch);
            }
            if state.pending_world_commit_receipt.is_some() {
                return Err(TickGateFault::DuplicateWorldCommitReceipt);
            }
            let next_revision = state
                .last_world_revision
                .checked_add(1)
                .ok_or(TickGateFault::WorldCommitRevisionMismatch)?;
            if revision != next_revision {
                return Err(TickGateFault::WorldCommitRevisionMismatch);
            }
            if marker_fixture {
                if state.pending_world_commit_revision.is_some() {
                    return Err(TickGateFault::InvalidWorldCommitReceipt);
                }
                let marker_position = state
                    .marker_position
                    .ok_or(TickGateFault::InvalidWorldCommitReceipt)?;
                let expected = decode_marker_transaction(permit, state.last_world_revision)?;
                if revision != expected.revision
                    || marker_position != expected.position
                    || dimension != expected.dimension
                    || (x, y, z) != expected.position
                    || after_block_id != expected.after_block_id
                {
                    return Err(TickGateFault::InvalidWorldCommitReceipt);
                }
            } else {
                if state.pending_world_commit_revision != Some(revision) {
                    return Err(TickGateFault::WorldCommitRevisionMismatch);
                }
                let active = state
                    .active_player_action
                    .as_ref()
                    .filter(|active| active.tick_sequence == sequence && active.receipt_recorded)
                    .ok_or(TickGateFault::InvalidWorldCommitReceipt)?;
                let snapshot = state
                    .last_world_snapshot
                    .as_ref()
                    .filter(|snapshot| snapshot.sequence() == sequence)
                    .ok_or(TickGateFault::InvalidWorldCommitReceipt)?;
                let action_receipt = snapshot
                    .player_action_receipt()
                    .ok_or(TickGateFault::InvalidWorldCommitReceipt)?;
                if !active.expectation.matches_snapshot(snapshot)
                    || snapshot.world_id() != permit.world_id()
                    || snapshot.epoch() != permit.epoch()
                    || snapshot.idempotency_key() != permit.idempotency_key()
                    || dimension != snapshot.dimension()
                    || (x, y, z) != snapshot.position()
                    || before_block_id != action_receipt.before_block_id()
                    || before_block_state_id != action_receipt.before_block_state_id()
                    || after_block_id != snapshot.block_id()
                    || after_block_state_id != snapshot.block_state_id()
                {
                    return Err(TickGateFault::InvalidWorldCommitReceipt);
                }
            }
            M3WorldCommitReceipt::new(
                permit.world_id(),
                permit.epoch(),
                permit.idempotency_key(),
                sequence,
                revision,
                dimension,
                x,
                y,
                z,
                before_block_id,
                before_block_state_id,
                after_block_id,
                after_block_state_id,
            )
            .map_err(|_| TickGateFault::InvalidWorldCommitReceipt)
        })();

        match result {
            Ok(receipt) => {
                if self.input_mode == M3TickInputMode::MarkerFixture {
                    let now = Instant::now();
                    let (protocol_version, input_bytes) = {
                        let permit = state
                            .permit
                            .as_ref()
                            .expect("valid active tick has a permit");
                        (permit.protocol_version(), permit.input_batch().to_vec())
                    };
                    let reservation = state
                        .required_receipt_journal_mut()
                        .admit_or_replay_with_clock(
                            M3ReceiptJournalRequest {
                                protocol_version,
                                world_id: receipt.world_id(),
                                epoch: receipt.epoch(),
                                sequence: receipt.revision(),
                                idempotency_key: receipt.idempotency_key(),
                                operation_count: 1,
                                object_handles: &[],
                                encoded_request: &input_bytes,
                                on_owner_thread,
                                permit_deadline: now + TICK_PERMIT_DEADLINE,
                                callback_deadline: now + CROSS_LANGUAGE_CALLBACK_DEADLINE,
                            },
                            |_| false,
                            || now,
                        );
                    if !matches!(reservation, Ok(JournalAdmission::Reserved { .. })) {
                        fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                        self.wake.notify_all();
                        return Err(TickGateFault::InvalidWorldCommitReceipt);
                    }
                } else if !state
                    .required_receipt_journal()
                    .has_pending(receipt.revision(), receipt.idempotency_key())
                {
                    fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                    self.wake.notify_all();
                    return Err(TickGateFault::InvalidWorldCommitReceipt);
                }
                let rust_mutation = state.active_player_action.as_ref().is_some_and(|active| {
                    active.tick_sequence == sequence && active.rust_world_mutation
                });
                if rust_mutation {
                    if let Err(error) = state.world_block_authority.record_applied_receipt(&receipt)
                    {
                        eprintln!(
                            "RS_FABRIC_M3_RUST_WORLD_BLOCK_RECEIPT_REJECTED sequence={} reason={error:?}",
                            sequence
                        );
                        fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                        self.wake.notify_all();
                        return Err(TickGateFault::InvalidWorldCommitReceipt);
                    }
                } else if self.require_rust_player_action_world_mutation {
                    if let Err(error) = state
                        .world_block_authority
                        .record_java_owned_receipt(&receipt)
                    {
                        eprintln!(
                            "RS_FABRIC_M3_JAVA_OWNED_WORLD_RECEIPT_REJECTED sequence={} reason={error:?}",
                            sequence
                        );
                        fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                        self.wake.notify_all();
                        return Err(TickGateFault::InvalidWorldCommitReceipt);
                    }
                }
                state.pending_world_commit_receipt = Some(receipt);
                Ok(())
            }
            Err(fault) => {
                fail_gate(&mut state, fault);
                self.wake.notify_all();
                Err(fault)
            }
        }
    }

    /// Returns the most recent applied fixture receipt. It does not imply a flush.
    pub fn last_world_commit_receipt(&self) -> Option<M3WorldCommitReceipt> {
        lock_state(&self.state).last_world_commit_receipt.clone()
    }

    pub fn world_revision(&self) -> u64 {
        lock_state(&self.state).last_world_revision
    }

    /// Returns the revision restored before this process admitted its first tick.
    pub fn initial_world_revision(&self) -> u64 {
        lock_state(&self.state).initial_world_revision
    }

    /// Restores a checksummed Java persistence participant snapshot before the first marker tick.
    /// The caller must first verify the live chunk matches the snapshot's after-state.
    pub fn restore_world_commit_baseline(
        &self,
        receipt: M3WorldCommitReceipt,
    ) -> Result<(), TickGateFault> {
        self.restore_world_commit_baseline_with_owner(receipt, false)
    }

    /// Restores only the durable revision after Java has taken ownership of world writes.
    /// This keeps the next player-action receipt monotonic without admitting any Java-written
    /// cells into Rust's incomplete authority map.
    pub fn restore_java_owned_world_commit_baseline(
        &self,
        receipt: M3WorldCommitReceipt,
    ) -> Result<(), TickGateFault> {
        self.restore_world_commit_baseline_with_owner(receipt, true)
    }

    #[cfg(any(feature = "jvm-callback", test))]
    pub(crate) fn startup_java_owned_world_baseline(&self) -> bool {
        lock_state(&self.state).startup_java_owned_world_baseline
    }

    #[cfg(feature = "jvm-callback")]
    pub(crate) fn repeat_action_route(&self) -> Arc<Mutex<M3RepeatActionRoute>> {
        Arc::clone(&self.repeat_action_route)
    }

    #[cfg(feature = "jvm-callback")]
    pub(crate) fn begin_repeat_action_java_transfer(&self) -> Option<bool> {
        let state = lock_state(&self.state);
        if !self.require_rust_player_action_world_mutation || !state.coordinator.is_admitted() {
            return None;
        }
        Some(
            state.registered_player_action.is_none()
                && state.active_player_action.is_none()
                && lock_state(&self.repeat_action_route).begin_java_transfer(),
        )
    }

    fn restore_world_commit_baseline_with_owner(
        &self,
        receipt: M3WorldCommitReceipt,
        java_owned: bool,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let valid = self.supports_durable_world_commits()
            && state.coordinator.is_admitted()
            && receipt.world_id() == state.coordinator.world_id()
            && state.granted_ticks == 0
            && state.acknowledged_ticks == 0
            && state.pending_request.is_none()
            && state.permit.is_none()
            && state.pending_world_commit_revision.is_none()
            && state.last_world_revision == 0
            && state.last_world_commit_receipt.is_none();
        if !valid {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        if (self.require_rust_player_action_world_mutation
            || self.allow_startup_world_authority_restore)
            && (if java_owned {
                state
                    .world_block_authority
                    .restore_java_owned_baseline(&receipt)
            } else {
                state
                    .world_block_authority
                    .restore_durable_baseline(&receipt)
            })
            .is_err()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        if state
            .required_receipt_journal_mut()
            .restore_baseline_high_water(receipt.revision())
            .is_err()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        state.last_world_revision = receipt.revision();
        state.initial_world_revision = receipt.revision();
        state.startup_java_owned_world_baseline = java_owned;
        state.last_durable_world_revision = receipt.revision();
        state.last_world_commit_receipt = Some(receipt.clone());
        state.last_durable_world_commit_receipt = Some(receipt);
        Ok(())
    }

    /// Restores the bounded Rust-owned cell map after Java has reconciled its latest durable
    /// receipt and verified the matching live region state.
    pub fn restore_world_authority_checkpoint(
        &self,
        encoded_checkpoint: &str,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let checkpoint = match M3WorldAuthorityCheckpoint::decode_persisted(encoded_checkpoint) {
            Ok(checkpoint) if checkpoint.is_complete() => checkpoint,
            _ => {
                fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                self.wake.notify_all();
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
        };
        let receipt = state.last_durable_world_commit_receipt.clone();
        let valid = (self.require_rust_player_action_world_mutation
            || self.allow_startup_world_authority_restore)
            && self.supports_durable_world_commits()
            && state.coordinator.is_admitted()
            && state.granted_ticks == 0
            && state.acknowledged_ticks == 0
            && state.pending_request.is_none()
            && state.permit.is_none()
            && state.last_world_revision > 0
            && receipt.is_some();
        if !valid {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        let receipt = receipt.expect("receipt presence was checked above");
        if state
            .world_block_authority
            .restore_checkpoint(&checkpoint, &receipt)
            .is_err()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        Ok(())
    }

    /// Rebuilds and returns the complete single-cell checkpoint for a recovered revision-1
    /// receipt. The gate must still be at its pre-tick startup boundary, and the receipt must
    /// be the exact durable baseline already restored by Java after WAL/region reconciliation.
    pub fn reconstruct_initial_world_authority_checkpoint(
        &self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<String, TickGateFault> {
        let mut state = lock_state(&self.state);
        let valid = (self.require_rust_player_action_world_mutation
            || self.allow_startup_world_authority_restore)
            && self.supports_durable_world_commits()
            && state.coordinator.is_admitted()
            && state.granted_ticks == 0
            && state.acknowledged_ticks == 0
            && state.pending_request.is_none()
            && state.permit.is_none()
            && state.last_world_revision == 1
            && state.last_durable_world_revision == 1
            && state.last_world_commit_receipt.as_ref() == Some(receipt)
            && state.last_durable_world_commit_receipt.as_ref() == Some(receipt);
        if !valid {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        match state
            .world_block_authority
            .reconstruct_initial_checkpoint(receipt)
        {
            Ok(encoded) => Ok(encoded),
            Err(_) => {
                fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                self.wake.notify_all();
                Err(TickGateFault::InvalidWorldCommitReceipt)
            }
        }
    }

    /// Drops the in-memory Rust cell map before Java writes. In durable commit-only mode the
    /// map is never Rust-owned, but marking it incomplete keeps the same safe empty-map invariant.
    /// Java persists the matching incomplete checkpoint first, then calls here.
    pub fn can_discard_unrestored_world_authority_checkpoint_at_startup(&self) -> bool {
        let state = lock_state(&self.state);
        self.can_discard_unrestored_world_authority_checkpoint_at_startup_with_state(&state)
    }

    fn can_discard_unrestored_world_authority_checkpoint_at_startup_with_state(
        &self,
        state: &GateState<'_>,
    ) -> bool {
        self.input_mode == M3TickInputMode::RustWorldTime
            && !self.require_player_action_world_commit
            && !self.require_rust_player_action_world_mutation
            && state.coordinator.is_admitted()
            && state.granted_ticks == 0
            && state.acknowledged_ticks == 0
            && !state.tick_started
            && !state.transaction_taken
            && state.pending_request.is_none()
            && state.pending_loaded_worlds.is_none()
            && state.response.is_none()
            && state.permit.is_none()
            && state.last_world_commit_receipt.is_none()
            && state.last_durable_world_commit_receipt.is_none()
            && state.last_world_revision == 0
            && state.initial_world_revision == 0
            && state.last_durable_world_revision == 0
            && state.pending_world_commit_receipt.is_none()
            && state.pending_world_commit_revision.is_none()
            && state.active_world_owners.is_none()
            && state.registered_player_action.is_none()
            && state.active_player_action.is_none()
            && state.world_block_authority.is_pristine_empty()
    }

    pub fn invalidate_world_authority_before_java_write(&self) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let java_world_empty_has_no_rust_cells = self.input_mode == M3TickInputMode::JavaWorldEmpty;
        let non_durable_rust_time_startup =
            self.can_discard_unrestored_world_authority_checkpoint_at_startup_with_state(&state);
        if (!self.require_player_action_world_commit
            && !java_world_empty_has_no_rust_cells
            && !non_durable_rust_time_startup)
            || !state.coordinator.is_admitted()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        if state
            .world_block_authority
            .invalidate_checkpoint_for_java_write()
            .is_err()
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        #[cfg(feature = "jvm-callback")]
        lock_state(&self.repeat_action_route).complete_java_transfer();
        Ok(())
    }

    /// Encodes a checkpoint for the exact applied player-action receipt. Java calls this only
    /// after the region worker and exact region readback completed, before persisting the receipt.
    pub fn encode_world_authority_checkpoint(
        &self,
        receipt: &M3WorldCommitReceipt,
    ) -> Result<String, TickGateFault> {
        let mut state = lock_state(&self.state);
        let valid = self.require_rust_player_action_world_mutation
            && state.coordinator.is_admitted()
            && state.last_world_revision == receipt.revision()
            && state.last_world_commit_receipt.as_ref() == Some(receipt)
            && receipt.revision() > state.last_durable_world_revision;
        if !valid {
            fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
            self.wake.notify_all();
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        match state
            .world_block_authority
            .encode_checkpoint_for_receipt(receipt)
        {
            Ok(encoded) => Ok(encoded),
            Err(_) => {
                fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                self.wake.notify_all();
                Err(TickGateFault::InvalidWorldCommitReceipt)
            }
        }
    }

    /// Accepts durability only for the latest applied receipt after Java has flushed and
    /// independently read back the same namespaced persistent-state record and chunk state.
    pub fn record_world_durable_receipt(
        &self,
        receipt: M3WorldCommitReceipt,
    ) -> Result<DurableReceiptOutcome, TickGateFault> {
        let on_owner_thread = self.on_owner_thread();
        let mut state = lock_state(&self.state);
        self.check_transaction_deadline_locked(&mut state, Instant::now())?;
        let result = (|| {
            if !self.supports_durable_world_commits()
                || !state.coordinator.is_admitted()
                || receipt.world_id() != state.coordinator.world_id()
            {
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
            if state.coordinator.epoch() != Some(receipt.epoch()) {
                return Err(TickGateFault::StaleEpoch);
            }
            if receipt.revision() <= state.last_durable_world_revision {
                let journal = state.required_receipt_journal();
                return match journal.lookup_committed(
                    receipt.world_id(),
                    receipt.epoch(),
                    receipt.revision(),
                    receipt.idempotency_key(),
                ) {
                    Ok(JournalLookup::RetainedReceipt {
                        revision,
                        receipt_bytes,
                        ..
                    }) if revision == receipt.revision()
                        && receipt_bytes == receipt.encode_persisted().as_bytes() =>
                    {
                        String::from_utf8(receipt_bytes)
                            .map(DurableReceiptOutcome::Replayed)
                            .map_err(|_| TickGateFault::InvalidWorldCommitReceipt)
                    }
                    Ok(JournalLookup::AlreadyCommitted {
                        current_revision, ..
                    }) => Ok(DurableReceiptOutcome::SnapshotRefreshRequired { current_revision }),
                    Err(JournalFault::StaleEpoch) => Err(TickGateFault::StaleEpoch),
                    _ => Err(TickGateFault::InvalidWorldCommitReceipt),
                };
            }
            if state.last_world_revision != receipt.revision()
                || state.last_world_commit_receipt.as_ref() != Some(&receipt)
            {
                return Err(TickGateFault::WorldCommitRevisionMismatch);
            }
            if self.input_mode == M3TickInputMode::MarkerFixture
                && !receipt_matches_journal(state.required_receipt_journal(), &receipt)
            {
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
            let callback_playerdata_required = state.last_world_commit_requires_playerdata;
            if callback_playerdata_required
                && !state
                    .last_playerdata_readback_receipt
                    .as_ref()
                    .is_some_and(|readback| {
                        readback.world_id() == receipt.world_id()
                            && readback.epoch() == receipt.epoch()
                            && readback.tick_sequence() == receipt.sequence()
                    })
            {
                return Err(TickGateFault::MissingPlayerDataReadbackReceipt);
            }
            if self.require_rust_player_action_world_mutation
                && state
                    .world_block_authority
                    .validate_durable_receipt(&receipt)
                    .is_err()
            {
                return Err(TickGateFault::InvalidWorldCommitReceipt);
            }
            if self.require_player_action_world_commit {
                let encoded = receipt.encode_persisted();
                state
                    .required_receipt_journal_mut()
                    .commit_pending(
                        receipt.world_id(),
                        receipt.epoch(),
                        receipt.revision(),
                        receipt.idempotency_key(),
                        receipt.revision(),
                        encoded.as_bytes(),
                        on_owner_thread,
                    )
                    .map_err(|fault| match fault {
                        JournalFault::DeadlineExpired => {
                            TickGateFault::TransactionSaveDeadlineExpired
                        }
                        _ => TickGateFault::InvalidWorldCommitReceipt,
                    })?;
            }
            Ok(DurableReceiptOutcome::Accepted)
        })();
        match result {
            Ok(DurableReceiptOutcome::Accepted) => {
                if self.require_rust_player_action_world_mutation {
                    state
                        .world_block_authority
                        .publish_durable_receipt(&receipt);
                }
                state.last_durable_world_revision = receipt.revision();
                state.last_durable_world_commit_receipt = Some(receipt);
                state.last_playerdata_readback_receipt = None;
                state.last_world_commit_requires_playerdata = false;
                Ok(DurableReceiptOutcome::Accepted)
            }
            Ok(outcome @ DurableReceiptOutcome::SnapshotRefreshRequired { .. }) => {
                // An old mutating callback cannot resume until the caller has
                // reconciled its snapshot. Keep the read-only lookup separate.
                fail_gate(
                    &mut state,
                    TickGateFault::WorldCommitSnapshotRefreshRequired,
                );
                self.wake.notify_all();
                Ok(outcome)
            }
            Ok(outcome @ DurableReceiptOutcome::Replayed(_)) => Ok(outcome),
            Err(fault) => {
                fail_gate(&mut state, fault);
                self.wake.notify_all();
                Err(fault)
            }
        }
    }

    /// Accepts a forced playerdata readback only when it is bound to the latest exact callback
    /// snapshot and applied world commit. The subsequent durable block receipt requires this value.
    pub fn record_playerdata_readback_receipt(
        &self,
        receipt: M3PlayerDataReadbackReceipt,
    ) -> Result<(), TickGateFault> {
        let mut state = lock_state(&self.state);
        let result = (|| {
            if !self.supports_durable_world_commits() || !state.coordinator.is_admitted() {
                return Err(TickGateFault::InvalidPlayerDataReadbackReceipt);
            }
            if !state.last_world_commit_requires_playerdata {
                return Err(TickGateFault::InvalidPlayerDataReadbackReceipt);
            }
            let snapshot = state
                .last_world_snapshot
                .as_ref()
                .filter(|snapshot| snapshot.sequence() == receipt.tick_sequence())
                .ok_or(TickGateFault::InvalidPlayerDataReadbackReceipt)?;
            let action = snapshot
                .player_action_receipt()
                .ok_or(TickGateFault::InvalidPlayerDataReadbackReceipt)?;
            let inventory = action
                .inventory_callback_receipt()
                .ok_or(TickGateFault::InvalidPlayerDataReadbackReceipt)?;
            let applied = state
                .last_world_commit_receipt
                .as_ref()
                .filter(|applied| applied.sequence() == receipt.tick_sequence())
                .ok_or(TickGateFault::InvalidPlayerDataReadbackReceipt)?;
            if receipt.world_id() != snapshot.world_id()
                || receipt.epoch() != snapshot.epoch()
                || receipt.world_id() != state.coordinator.world_id()
                || receipt.operation_sequence() != action.operation_sequence()
                || receipt.action_idempotency_key() != action.idempotency_key()
                || receipt.session_generation() != snapshot.session_generation()
                || receipt.player_uuid() != snapshot.player_uuid()
                || receipt.callback_version() != inventory.version()
                || receipt.callback_id() != inventory.callback_id()
                || receipt.domain_id() != inventory.domain_id()
                || receipt.slot() != inventory.slot()
                || receipt.before_item() != (inventory.before_item_id(), inventory.before_count())
                || receipt.after_item() != (inventory.after_item_id(), inventory.after_count())
                || applied.world_id() != receipt.world_id()
                || applied.epoch() != receipt.epoch()
                || applied.sequence() != receipt.tick_sequence()
                || applied.revision() <= state.last_durable_world_revision
            {
                return Err(TickGateFault::InvalidPlayerDataReadbackReceipt);
            }
            if let Some(existing) = state.last_playerdata_readback_receipt.as_ref() {
                return if existing == &receipt {
                    Ok(())
                } else {
                    Err(TickGateFault::InvalidPlayerDataReadbackReceipt)
                };
            }
            state.last_playerdata_readback_receipt = Some(receipt);
            Ok(())
        })();
        match result {
            Ok(()) => Ok(()),
            Err(fault) => {
                fail_gate(&mut state, fault);
                self.wake.notify_all();
                Err(fault)
            }
        }
    }

    pub fn durable_world_revision(&self) -> u64 {
        lock_state(&self.state).last_durable_world_revision
    }

    /// Returns the exact world commit receipt that Java has durably forced and read back.
    /// The latest applied receipt is not sufficient for releasing player-action backpressure.
    pub fn last_durable_world_commit_receipt(&self) -> Option<M3WorldCommitReceipt> {
        lock_state(&self.state)
            .last_durable_world_commit_receipt
            .clone()
    }

    fn supports_durable_world_commits(&self) -> bool {
        self.input_mode == M3TickInputMode::MarkerFixture || self.require_player_action_world_commit
    }

    pub fn world_id(&self) -> Uuid {
        lock_state(&self.state).coordinator.world_id()
    }

    pub fn epoch(&self) -> Option<Uuid> {
        lock_state(&self.state).coordinator.epoch()
    }

    /// Acknowledges a completed Java tick and releases its single-use permit.
    pub fn acknowledge_tick(&self, sequence: u64, tick_counter_after: u32) -> bool {
        self.acknowledge_tick_with_clock(sequence, tick_counter_after, Instant::now)
    }

    #[cfg(test)]
    fn acknowledge_tick_at(&self, sequence: u64, tick_counter_after: u32, now: Instant) -> bool {
        self.acknowledge_tick_with_clock(sequence, tick_counter_after, || now)
    }

    fn acknowledge_tick_with_clock(
        &self,
        sequence: u64,
        tick_counter_after: u32,
        now: impl FnOnce() -> Instant,
    ) -> bool {
        let mut state = lock_state(&self.state);
        let now = now();
        if self
            .check_transaction_deadline_locked(&mut state, now)
            .is_err()
        {
            return false;
        }
        let Some(permit) = state.permit.as_ref() else {
            return false;
        };
        if permit.sequence() != sequence {
            state.coordinator.close();
            state.permit = None;
            return false;
        }
        if !state.transaction_taken {
            state.coordinator.close();
            state.permit = None;
            return false;
        }
        let undispatched_player_action_expired = state.registered_player_action.is_some()
            && state
                .registered_player_action_after_tick_sequence
                .is_none_or(|registered_after_sequence| sequence > registered_after_sequence);
        let player_action_deadline_expired = state
            .registered_player_action
            .as_ref()
            .is_some_and(|expectation| now >= expectation.deadline())
            || state
                .active_player_action
                .as_ref()
                .is_some_and(|active| now >= active.expectation.deadline());
        if undispatched_player_action_expired
            || player_action_deadline_expired
            || state
                .active_player_action
                .as_ref()
                .is_some_and(|active| active.tick_sequence != sequence || !active.receipt_recorded)
        {
            fail_gate(&mut state, TickGateFault::InvalidWorldSnapshot);
            state.permit = None;
            state.tick_started = false;
            state.transaction_taken = false;
            self.wake.notify_all();
            return false;
        }
        let player_action_commit_required =
            self.require_player_action_world_commit && state.active_player_action.is_some();
        if (self.input_mode == M3TickInputMode::MarkerFixture || player_action_commit_required)
            && state
                .pending_world_commit_receipt
                .as_ref()
                .is_none_or(|receipt| receipt.sequence() != sequence)
        {
            fail_gate(&mut state, TickGateFault::MissingWorldCommitReceipt);
            state.permit = None;
            state.tick_started = false;
            state.transaction_taken = false;
            self.wake.notify_all();
            return false;
        }
        if player_action_commit_required
            && state.pending_world_commit_revision
                != state
                    .pending_world_commit_receipt
                    .as_ref()
                    .map(M3WorldCommitReceipt::revision)
        {
            fail_gate(&mut state, TickGateFault::WorldCommitRevisionMismatch);
            state.permit = None;
            state.tick_started = false;
            state.transaction_taken = false;
            self.wake.notify_all();
            return false;
        }
        if self.input_mode == M3TickInputMode::RustWorldTime {
            let all_owned_time_domains_completed =
                state.active_world_owners.as_ref().is_some_and(|owners| {
                    owners.assignments().iter().all(|assignment| {
                        assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0
                            || state.world_time_progress.get(assignment.dimension_id())
                                == Some(&WorldTimeProgress::Validated)
                    })
                });
            if !all_owned_time_domains_completed {
                let has_completed_transition =
                    state.active_world_owners.as_ref().is_some_and(|owners| {
                        owners.assignments().iter().all(|assignment| {
                            assignment.rust_owned_mask() & M3_WORLD_TIME_DOMAIN_MASK == 0
                                || matches!(
                                    state.world_time_progress.get(assignment.dimension_id()),
                                    Some(
                                        WorldTimeProgress::Complete | WorldTimeProgress::Validated
                                    )
                                )
                        })
                    });
                fail_gate(
                    &mut state,
                    if has_completed_transition {
                        TickGateFault::MissingWorldTimeStateValidation
                    } else {
                        TickGateFault::MissingWorldTimeTransition
                    },
                );
                state.permit = None;
                state.tick_started = false;
                state.transaction_taken = false;
                self.wake.notify_all();
                return false;
            }
        }
        let epoch = permit.epoch();
        if player_action_commit_required {
            let receipt = state
                .pending_world_commit_receipt
                .as_ref()
                .expect("required world commit receipt was checked before tick acknowledgement");
            let revision = receipt.revision();
            let key = receipt.idempotency_key();
            if state
                .required_receipt_journal_mut()
                .begin_save(revision, key, now)
                .is_err()
            {
                fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                state.permit = None;
                state.tick_started = false;
                state.transaction_taken = false;
                self.wake.notify_all();
                return false;
            }
        }
        if state
            .coordinator
            .acknowledge(epoch, sequence, tick_counter_after)
            .is_err()
        {
            state.close_receipt_journal();
            state.permit = None;
            return false;
        }
        state.permit = None;
        state.tick_started = false;
        state.transaction_taken = false;
        state.active_world_owners = None;
        state.world_time_progress.clear();
        state.pending_world_time_callback_write = None;
        state.world_time_callback_write_used = false;
        if self.input_mode == M3TickInputMode::MarkerFixture || player_action_commit_required {
            let receipt = state
                .pending_world_commit_receipt
                .take()
                .expect("required world commit receipt was checked before tick acknowledgement");
            if self.input_mode == M3TickInputMode::MarkerFixture {
                let encoded_receipt = receipt.encode_persisted();
                // The journal accepts a commit only after begin_save. The marker fixture has no
                // separate Java save, so it enters the save phase at this same clock reading and
                // keeps its single failure path.
                let on_owner_thread = self.on_owner_thread();
                let journal = state.required_receipt_journal_mut();
                let committed = journal
                    .begin_save(receipt.revision(), receipt.idempotency_key(), now)
                    .and_then(|()| {
                        journal.commit_pending_with_clock(
                            receipt.world_id(),
                            receipt.epoch(),
                            receipt.revision(),
                            receipt.idempotency_key(),
                            receipt.revision(),
                            encoded_receipt.as_bytes(),
                            on_owner_thread,
                            || now,
                        )
                    });
                if committed.is_err() {
                    fail_gate(&mut state, TickGateFault::InvalidWorldCommitReceipt);
                    state.active_player_action = None;
                    self.wake.notify_all();
                    return false;
                }
            }
            state.last_world_commit_requires_playerdata =
                state.last_world_snapshot.as_ref().is_some_and(|snapshot| {
                    snapshot.sequence() == receipt.sequence()
                        && snapshot
                            .player_action_receipt()
                            .and_then(M3PlayerActionWorldReceipt::inventory_callback_receipt)
                            .is_some()
                });
            state.last_world_revision = receipt.revision();
            state.last_world_commit_receipt = Some(receipt);
        }
        state.pending_world_commit_revision = None;
        state.active_player_action = None;
        state.acknowledged_ticks = state.acknowledged_ticks.saturating_add(1);
        true
    }

    /// Closes admission when the captured Minecraft server finishes stopping.
    /// A clean stop preserves an empty failure state; an unacknowledged request
    /// or permit closes with `Cancelled` and wakes the Java waiter.
    pub fn close_after_server_stop(&self) -> bool {
        let mut state = lock_state(&self.state);
        let clean = state.coordinator.close_cleanly();
        state.close_receipt_journal();
        if !clean {
            state.pending_request = None;
            state.pending_loaded_worlds = None;
            state.pending_rust_world_time_admitted = false;
            state.response = Some(None);
            state.permit = None;
            state.tick_started = false;
            state.transaction_taken = false;
            state.active_world_owners = None;
            state.world_time_progress.clear();
            state.pending_world_time_callback_write = None;
            state.world_time_callback_write_used = false;
            state.pending_world_commit_revision = None;
            state.registered_player_action = None;
            state.active_player_action = None;
            self.wake.notify_all();
        }
        if clean {
            state.pending_world_time_callback_write = None;
            state.world_time_callback_write_used = false;
            state.pending_world_commit_revision = None;
        }
        clean
    }

    pub fn lookup_committed_receipt_in_journal(
        &self,
        epoch: Uuid,
        revision_sequence: u64,
        idempotency_key: Uuid,
    ) -> Result<JournalLookup, JournalFault> {
        let state = lock_state(&self.state);
        state
            .receipt_journal
            .as_ref()
            .ok_or(JournalFault::AdmissionClosed)?
            .lookup_committed(
                state.coordinator.world_id(),
                epoch,
                revision_sequence,
                idempotency_key,
            )
    }

    pub fn receipt_journal_summary(&self) -> Option<M3ReceiptJournalSummary> {
        lock_state(&self.state)
            .receipt_journal
            .as_ref()
            .map(M3ReceiptJournal::summary)
    }

    pub fn cleanup_receipt_journal_files(&self) {
        if let Some(journal) = lock_state(&self.state).receipt_journal.as_mut() {
            journal.cleanup_files();
        }
    }

    pub fn acknowledged_ticks(&self) -> u64 {
        lock_state(&self.state).acknowledged_ticks
    }

    pub fn granted_ticks(&self) -> u64 {
        lock_state(&self.state).granted_ticks
    }

    pub fn failure(&self) -> Option<TickGateFault> {
        lock_state(&self.state).coordinator.failure()
    }

    pub fn has_pending_request(&self) -> bool {
        lock_state(&self.state).pending_request.is_some()
    }

    #[cfg(test)]
    fn pending_world_commit_revision(&self) -> Option<u64> {
        lock_state(&self.state).pending_world_commit_revision
    }
}

impl GateState<'_> {
    fn required_receipt_journal(&self) -> &M3ReceiptJournal {
        self.receipt_journal
            .as_ref()
            .expect("durable profile has a receipt journal")
    }

    fn required_receipt_journal_mut(&mut self) -> &mut M3ReceiptJournal {
        self.receipt_journal
            .as_mut()
            .expect("durable profile has a receipt journal")
    }

    fn close_receipt_journal(&mut self) {
        if let Some(journal) = self.receipt_journal.as_mut() {
            journal.close_admission(false);
        }
    }
}

fn receipt_matches_journal(journal: &M3ReceiptJournal, receipt: &M3WorldCommitReceipt) -> bool {
    match journal.lookup_committed(
        receipt.world_id(),
        receipt.epoch(),
        receipt.revision(),
        receipt.idempotency_key(),
    ) {
        Ok(JournalLookup::RetainedReceipt {
            revision,
            receipt_bytes,
            ..
        }) => {
            revision == receipt.revision() && receipt_bytes == receipt.encode_persisted().as_bytes()
        }
        Ok(JournalLookup::AlreadyCommitted {
            sequence,
            current_revision,
            ..
        }) => sequence == receipt.revision() && current_revision >= receipt.revision(),
        _ => false,
    }
}

fn fail_gate(state: &mut GateState<'_>, fault: TickGateFault) {
    let had_pending_request = state.pending_request.take().is_some();
    state.pending_loaded_worlds = None;
    state.coordinator.fail_with(fault);
    state.close_receipt_journal();
    state.pending_world_commit_revision = None;
    if had_pending_request {
        state.response = Some(None);
    }
    if !state.tick_started {
        state.permit = None;
        state.transaction_taken = false;
    }
}

struct DecodedMarkerTransaction {
    revision: u64,
    dimension: String,
    position: (i32, i32, i32),
    after_block_id: String,
}

fn decode_marker_transaction(
    permit: &TickPermit<'_>,
    last_world_revision: u64,
) -> Result<DecodedMarkerTransaction, TickGateFault> {
    let encoded = std::str::from_utf8(permit.input_batch())
        .map_err(|_| TickGateFault::InvalidWorldCommitReceipt)?;
    if encoded.len() > crate::tick_authority::MAX_TICK_INPUT_BYTES || !encoded.is_ascii() {
        return Err(TickGateFault::InvalidWorldCommitReceipt);
    }
    let fields: Vec<_> = encoded.split('|').collect();
    if fields.len() != 16
        || fields[0..3] != ["RSFT", "4", "763"]
        || fields[3] != permit.world_id().to_string()
        || fields[4] != permit.epoch().to_string()
        || fields[5] != permit.sequence().to_string()
        || fields[6] != permit.idempotency_key().to_string()
        || fields[7] != permit.tick_counter_before().to_string()
        || fields[8] != "1"
        || fields[9] != "SET_BLOCK"
        || fields[10] != "minecraft:overworld"
    {
        return Err(TickGateFault::InvalidWorldCommitReceipt);
    }
    let parse_coordinate = |value: &str| -> Result<i32, TickGateFault> {
        let parsed = value
            .parse::<i32>()
            .map_err(|_| TickGateFault::InvalidWorldCommitReceipt)?;
        if parsed.to_string() != value {
            return Err(TickGateFault::InvalidWorldCommitReceipt);
        }
        Ok(parsed)
    };
    let x = parse_coordinate(fields[11])?;
    let y = parse_coordinate(fields[12])?;
    let z = parse_coordinate(fields[13])?;
    let expected_block_id = if permit.sequence() % 2 == 1 {
        "minecraft:gold_block"
    } else {
        "minecraft:iron_block"
    };
    if fields[14] != expected_block_id {
        return Err(TickGateFault::InvalidWorldCommitReceipt);
    }
    let revision = fields[15]
        .parse::<u64>()
        .map_err(|_| TickGateFault::WorldCommitRevisionMismatch)?;
    let expected_revision = last_world_revision
        .checked_add(1)
        .ok_or(TickGateFault::WorldCommitRevisionMismatch)?;
    if revision != expected_revision || revision.to_string() != fields[15] {
        return Err(TickGateFault::WorldCommitRevisionMismatch);
    }
    Ok(DecodedMarkerTransaction {
        revision,
        dimension: fields[10].to_owned(),
        position: (x, y, z),
        after_block_id: fields[14].to_owned(),
    })
}

fn coordinator_fault(error: TickCoordinatorError) -> TickGateFault {
    match error {
        TickCoordinatorError::Fault(fault) => fault,
        TickCoordinatorError::AdmissionClosed => TickGateFault::Cancelled,
    }
}

fn lock_state<T>(state: &Mutex<T>) -> MutexGuard<'_, T> {
    state
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use std::{
        sync::Arc,
        thread,
        time::{Duration, Instant},
    };

    use uuid::Uuid;

    use crate::{
        m3_player_action::{
            M3PlayerActionResult, M3PlayerActionTracker, M3PlayerActionWorldExpectation,
        },
        m3_playerdata::M3PlayerDataReadbackReceipt,
        m3_world_authority_checkpoint::M3WorldAuthorityCheckpoint,
        m3_world_commit::M3WorldCommitReceipt,
        m3_world_mutation::{M3PlayerActionStartObservation, M3WorldBlockState},
        m3_world_snapshot::{
            M3PlayerActionWorldReceipt, M3PlayerInventoryCallbackReceipt,
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION, M3_PLAYER_INVENTORY_CALLBACK_ID,
            M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION, M3_PLAYER_INVENTORY_DOMAIN_ID,
            M3_PLAYER_INVENTORY_PLACEMENT_ID, M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION,
        },
        m3_world_time::{
            M3WorldTimeCallbackId, M3WorldTimeCallbackTransaction, M3WorldTimeField,
            M3WorldTimePhase, M3WorldTimeTransaction,
        },
        test_support::TestDirectory,
        tick_authority::TickGateFault,
        world_authority::{prepare_world_root, WorldAuthorityLease},
    };

    use super::{lock_state, M3PlayerActionRegistration, M3TickGate};
    use valence::protocol::{
        packets::play::PlayerInteractBlockC2s,
        packets::play::{player_action_c2s::PlayerAction, PlayerActionC2s},
        BlockPos, Direction, Hand, VarInt,
    };

    const TEST_MARKER_POSITION: (i32, i32, i32) = (32, 80, -64);

    fn register_test_marker(gate: &M3TickGate<'_>) {
        gate.register_marker_position(
            TEST_MARKER_POSITION.0,
            TEST_MARKER_POSITION.1,
            TEST_MARKER_POSITION.2,
        )
        .unwrap();
    }

    fn begin_java_world_tick(gate: &M3TickGate<'_>) -> u64 {
        begin_java_world_tick_with_counter(gate, 0)
    }

    fn begin_java_world_tick_with_counter(gate: &M3TickGate<'_>, tick_counter_before: u32) -> u64 {
        thread::scope(|scope| {
            let waiter_gate = gate;
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_world_snapshot(
                    tick_counter_before,
                    "RSFW|1|1|minecraft:overworld",
                )
            });
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            sequence
        })
    }

    fn begin_rust_world_time_tick_with_counter(
        gate: &M3TickGate<'_>,
        tick_counter_before: u32,
    ) -> u64 {
        thread::scope(|scope| {
            let waiter_gate = gate;
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_world_snapshot(
                    tick_counter_before,
                    "RSFW|1|1|minecraft:overworld",
                )
            });
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            sequence
        })
    }

    fn begin_profiled_rust_world_time_tick_with_counter(
        gate: &M3TickGate<'_>,
        tick_counter_before: u32,
    ) -> u64 {
        thread::scope(|scope| {
            let waiter_gate = gate;
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_transform_evidence(
                    tick_counter_before,
                    "RSFW|1|1|minecraft:overworld",
                    true,
                )
            });
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.has_pending_request());
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            sequence
        })
    }

    fn player_action_expectation(
        gate: &M3TickGate<'_>,
    ) -> (M3PlayerActionWorldExpectation, Uuid, (i32, i32, i32)) {
        player_action_expectation_with_result(gate, M3PlayerActionResult::Air)
    }

    fn player_action_expectation_with_result(
        gate: &M3TickGate<'_>,
        result: M3PlayerActionResult,
    ) -> (M3PlayerActionWorldExpectation, Uuid, (i32, i32, i32)) {
        let player_uuid = Uuid::from_u128(5);
        let position = (-16, 70, 32);
        let mut tracker =
            M3PlayerActionTracker::new(gate.world_id(), gate.epoch().unwrap(), result).unwrap();
        let expectation = observe_player_action_pair(&mut tracker, player_uuid, position, 33, 34);
        (expectation, player_uuid, position)
    }

    fn observe_player_action_pair(
        tracker: &mut M3PlayerActionTracker,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        start_sequence: i32,
        completion_sequence: i32,
    ) -> M3PlayerActionWorldExpectation {
        let position = BlockPos::new(position.0, position.1, position.2);
        tracker
            .observe(
                7,
                player_uuid,
                PlayerActionC2s {
                    action: PlayerAction::StartDestroyBlock,
                    position,
                    direction: Direction::Up,
                    sequence: VarInt(start_sequence),
                },
                Instant::now(),
            )
            .unwrap();
        let stop = tracker
            .observe(
                7,
                player_uuid,
                PlayerActionC2s {
                    action: PlayerAction::StopDestroyBlock,
                    position,
                    direction: Direction::Up,
                    sequence: VarInt(completion_sequence),
                },
                Instant::now(),
            )
            .unwrap()
            .unwrap();
        stop.world_commit_expectation().unwrap()
    }

    fn player_stone_placement_expectation(
        gate: &M3TickGate<'_>,
    ) -> (
        M3PlayerActionTracker,
        M3PlayerActionWorldExpectation,
        Uuid,
        (i32, i32, i32),
    ) {
        let player_uuid = Uuid::from_u128(5);
        let support = BlockPos::new(-16, 69, 32);
        let position = (-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_single_stone_placement_receipts(
            gate.world_id(),
            gate.epoch().unwrap(),
            1,
        )
        .unwrap();
        let permit = tracker
            .observe_placement(
                7,
                player_uuid,
                PlayerInteractBlockC2s {
                    hand: Hand::Main,
                    position: support,
                    face: Direction::Up,
                    cursor_pos: Default::default(),
                    head_inside_block: false,
                    sequence: VarInt(41),
                },
                Instant::now(),
            )
            .unwrap()
            .unwrap();
        assert_eq!(permit.position(), position);
        let expectation = permit.world_commit_expectation().unwrap();
        (tracker, expectation, player_uuid, position)
    }

    fn begin_player_action_commit(
        gate: &M3TickGate<'_>,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
    ) -> u64 {
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_java_world_tick(gate);
        gate.begin_player_action_world_commit(
            sequence,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            7,
            player_uuid,
            position,
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
        )
        .unwrap();
        sequence
    }

    fn record_player_action_snapshot_at(
        gate: &M3TickGate<'_>,
        sequence: u64,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        now: Instant,
    ) -> Result<(), TickGateFault> {
        record_player_action_snapshot_at_result(
            gate,
            sequence,
            expectation,
            player_uuid,
            position,
            now,
            M3PlayerActionResult::Air,
        )
    }

    fn record_player_action_snapshot_at_result(
        gate: &M3TickGate<'_>,
        sequence: u64,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        now: Instant,
        result: M3PlayerActionResult,
    ) -> Result<(), TickGateFault> {
        let (block_id, block_state_id) = match result {
            M3PlayerActionResult::Air => ("minecraft:air", 0),
            M3PlayerActionResult::GoldBlock => ("minecraft:gold_block", 2091),
            M3PlayerActionResult::Stone => ("minecraft:stone", 1),
        };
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
        gate.record_world_snapshot_at(
            sequence,
            7,
            player_uuid,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            block_id.into(),
            block_state_id,
            receipt,
            now,
        )
    }

    fn record_player_action_snapshot_with_inventory_callback(
        gate: &M3TickGate<'_>,
        sequence: u64,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
    ) {
        let inventory = M3PlayerInventoryCallbackReceipt::new(
            M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_CALLBACK_ID.into(),
            M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
            0,
            "minecraft:air".into(),
            0,
            "minecraft:diamond".into(),
            1,
        )
        .unwrap();
        let action = M3PlayerActionWorldReceipt::new_with_inventory_callback(
            1,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
            "minecraft:glass".into(),
            21,
            Some(inventory),
        )
        .unwrap()
        .unwrap();
        gate.record_world_snapshot_at(
            sequence,
            7,
            player_uuid,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:air".into(),
            0,
            Some(action),
            Instant::now(),
        )
        .unwrap();
    }

    fn record_player_stone_placement_snapshot(
        gate: &M3TickGate<'_>,
        sequence: u64,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
    ) {
        let inventory = M3PlayerInventoryCallbackReceipt::new(
            M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_PLACEMENT_ID.into(),
            M3_PLAYER_INVENTORY_DOMAIN_ID.into(),
            0,
            "minecraft:stone".into(),
            1,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        let action = M3PlayerActionWorldReceipt::new_with_inventory_callback(
            M3_PLAYER_BLOCK_PLACEMENT_RECEIPT_VERSION,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
            "minecraft:air".into(),
            0,
            Some(inventory),
        )
        .unwrap()
        .unwrap();
        gate.record_world_snapshot_at(
            sequence,
            7,
            player_uuid,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:stone".into(),
            1,
            Some(action),
            Instant::now(),
        )
        .unwrap();
    }

    fn prepare_inventory_callback_commit(gate: &M3TickGate<'_>) -> (M3WorldCommitReceipt, String) {
        let player_uuid = Uuid::from_u128(5);
        let position = (-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_inventory_callback_receipt_limit(
            gate.world_id(),
            gate.epoch().unwrap(),
            M3PlayerActionResult::Air,
            1,
        )
        .unwrap();
        let expectation = observe_player_action_pair(&mut tracker, player_uuid, position, 33, 34);
        let (sequence, revision) =
            begin_player_action_world_time_commit(gate, &expectation, player_uuid, position);
        record_player_action_snapshot_with_inventory_callback(
            gate,
            sequence,
            &expectation,
            player_uuid,
            position,
        );
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        complete_test_rust_world_time_tick(gate, sequence);
        assert!(gate.acknowledge_tick(sequence, 1));
        let snapshot = gate.last_world_snapshot().unwrap();
        let action = snapshot.player_action_receipt().unwrap();
        let encoded = format!(
            "RSFPR|1|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|{}|874|{}|true|true|true",
            snapshot.world_id(),
            snapshot.epoch(),
            snapshot.sequence(),
            action.operation_sequence(),
            action.idempotency_key(),
            snapshot.session_generation(),
            snapshot.player_uuid(),
            M3_PLAYER_INVENTORY_CALLBACK_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_CALLBACK_ID,
            M3_PLAYER_INVENTORY_DOMAIN_ID,
            0,
            "minecraft:air",
            0,
            "minecraft:diamond",
            1,
            "a".repeat(64),
        );
        (gate.last_world_commit_receipt().unwrap(), encoded)
    }

    fn begin_player_action_world_time_commit(
        gate: &M3TickGate<'_>,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
    ) -> (u64, u64) {
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(gate, 0);
        let revision = gate
            .begin_player_action_world_commit(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
            )
            .unwrap();
        (sequence, revision)
    }

    fn complete_test_rust_world_time_tick(gate: &M3TickGate<'_>, sequence: u64) {
        complete_test_rust_world_time_tick_at(gate, sequence, 10, 20);
    }

    fn complete_test_rust_world_time_tick_at(
        gate: &M3TickGate<'_>,
        sequence: u64,
        current_game_time: i64,
        current_day_time: i64,
    ) {
        let game_time = gate
            .begin_world_time_tick(
                sequence,
                "minecraft:overworld".into(),
                current_game_time,
                current_day_time,
                true,
            )
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();
        let day_time = gate
            .finish_world_time_tick(
                sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                current_day_time,
                true,
            )
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            day_time.after(),
        )
        .unwrap();
        gate.validate_world_time_state(
            sequence,
            "minecraft:overworld".into(),
            game_time.after(),
            day_time.after(),
        )
        .unwrap();
    }

    fn apply_test_rust_player_mutation(
        gate: &M3TickGate<'_>,
        tracker: &mut M3PlayerActionTracker,
        expectation: &M3PlayerActionWorldExpectation,
        player_uuid: Uuid,
        position: (i32, i32, i32),
        tick_counter_before: u32,
    ) -> M3WorldCommitReceipt {
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(gate, tick_counter_before);
        gate.observe_player_action_start(
            sequence,
            M3PlayerActionStartObservation {
                world_id: gate.world_id(),
                epoch: gate.epoch().unwrap(),
                operation_sequence: expectation.operation_sequence(),
                idempotency_key: expectation.idempotency_key(),
                session_generation: 7,
                player_uuid,
                dimension: "minecraft:overworld".into(),
                position,
                start_packet_sequence: expectation.start_packet_sequence(),
                result_block_id: "minecraft:air".into(),
                block_id: "minecraft:glass".into(),
                block_state_id: 21,
            },
        )
        .unwrap();
        let revision = gate
            .begin_rust_player_action_world_mutation(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
                "minecraft:glass".into(),
                21,
                true,
                true,
                true,
                0,
            )
            .unwrap();
        gate.authorize_rust_player_action_world_write(
            sequence,
            gate.world_id(),
            gate.epoch().unwrap(),
            "minecraft:overworld",
            position,
            "minecraft:glass",
            21,
            "minecraft:air",
            0,
        )
        .unwrap();
        record_player_action_snapshot_at(
            gate,
            sequence,
            expectation,
            player_uuid,
            position,
            Instant::now(),
        )
        .unwrap();
        tracker
            .confirm_world_snapshot(&gate.last_world_snapshot().unwrap())
            .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        let completed_ticks = i64::from(tick_counter_before);
        complete_test_rust_world_time_tick_at(
            gate,
            sequence,
            10 + completed_ticks,
            20 + completed_ticks,
        );
        assert!(gate.acknowledge_tick(sequence, tick_counter_before + 1));
        gate.last_world_commit_receipt().unwrap()
    }

    #[test]
    fn rust_world_time_player_action_requires_commit_receipt_before_acknowledgement() {
        let directory = TestDirectory::new("m3-rust-time-player-commit-required");
        let prepared =
            prepare_world_root(&directory, "m3-rust-time-player-commit-required").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let (expectation, player_uuid, position) =
            player_action_expectation_with_result(&gate, M3PlayerActionResult::GoldBlock);
        let (sequence, _) =
            begin_player_action_world_time_commit(&gate, &expectation, player_uuid, position);
        record_player_action_snapshot_at_result(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
            M3PlayerActionResult::GoldBlock,
        )
        .unwrap();

        assert!(!gate.acknowledge_tick(sequence, 1));
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::MissingWorldCommitReceipt)
        );
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn rust_world_time_player_action_commit_is_exact_and_restores_durable_revision() {
        let directory = TestDirectory::new("m3-rust-time-player-commit-durable");
        let prepared =
            prepare_world_root(&directory, "m3-rust-time-player-commit-durable").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let baseline = M3WorldCommitReceipt::new(
            authority.world_id(),
            Uuid::from_u128(20),
            Uuid::from_u128(21),
            240,
            6,
            "minecraft:overworld".into(),
            -16,
            70,
            32,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();
        gate.restore_world_commit_baseline(
            M3WorldCommitReceipt::decode_persisted(&baseline.encode_persisted()).unwrap(),
        )
        .unwrap();
        assert_eq!(gate.initial_world_revision(), 6);
        assert_eq!(gate.durable_world_revision(), 6);

        let (expectation, player_uuid, position) =
            player_action_expectation_with_result(&gate, M3PlayerActionResult::GoldBlock);
        let (sequence, reserved_revision) =
            begin_player_action_world_time_commit(&gate, &expectation, player_uuid, position);
        assert_eq!(reserved_revision, 7);
        assert_eq!(
            gate.pending_world_commit_revision(),
            Some(reserved_revision)
        );
        record_player_action_snapshot_at_result(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
            M3PlayerActionResult::GoldBlock,
        )
        .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            7,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();
        complete_test_rust_world_time_tick(&gate, sequence);

        assert!(gate.acknowledge_tick(sequence, 1));
        assert_eq!(gate.world_revision(), 7);
        assert_eq!(gate.pending_world_commit_revision(), None);
        assert_eq!(gate.durable_world_revision(), 6);
        let applied = gate.last_world_commit_receipt().unwrap();
        assert_eq!(applied.sequence(), sequence);
        assert_eq!(applied.revision(), 7);
        assert_eq!(applied.before_block(), ("minecraft:glass", 21));
        assert_eq!(applied.after_block(), ("minecraft:gold_block", 2091));
        gate.record_world_durable_receipt(applied).unwrap();
        assert_eq!(gate.durable_world_revision(), 7);
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());

        let after_tick_directory = TestDirectory::new("m3-rust-world-time-checkpoint-after-tick");
        let after_tick_prepared = prepare_world_root(
            &after_tick_directory,
            "m3-rust-world-time-checkpoint-after-tick",
        )
        .unwrap();
        let after_tick_authority =
            WorldAuthorityLease::acquire_prepared(after_tick_prepared).unwrap();
        let after_tick_gate =
            M3TickGate::new_rust_world_time_authority(&after_tick_authority).unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&after_tick_gate, 0);
        complete_test_rust_world_time_tick(&after_tick_gate, sequence);
        assert!(after_tick_gate.acknowledge_tick(sequence, 1));
        assert!(!after_tick_gate.can_discard_unrestored_world_authority_checkpoint_at_startup());
        assert_eq!(
            after_tick_gate.invalidate_world_authority_before_java_write(),
            Err(TickGateFault::InvalidWorldCommitReceipt)
        );
        assert_eq!(
            after_tick_gate.failure(),
            Some(TickGateFault::InvalidWorldCommitReceipt)
        );
        assert!(after_tick_gate.close_after_server_stop());
    }

    #[test]
    fn rust_player_world_authority_commits_one_exact_stone_placement_receipt() {
        let directory = TestDirectory::new("m3-rust-stone-placement-commit");
        let prepared = prepare_world_root(&directory, "m3-rust-stone-placement-commit").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            M3TickGate::new_profiled_rust_world_time_player_mutation_authority(&authority).unwrap();
        let (mut tracker, expectation, player_uuid, position) =
            player_stone_placement_expectation(&gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_profiled_rust_world_time_tick_with_counter(&gate, 0);
        gate.observe_player_action_start(
            sequence,
            M3PlayerActionStartObservation {
                world_id: gate.world_id(),
                epoch: gate.epoch().unwrap(),
                operation_sequence: expectation.operation_sequence(),
                idempotency_key: expectation.idempotency_key(),
                session_generation: 7,
                player_uuid,
                dimension: "minecraft:overworld".into(),
                position,
                start_packet_sequence: expectation.start_packet_sequence(),
                result_block_id: "minecraft:stone".into(),
                block_id: "minecraft:air".into(),
                block_state_id: 0,
            },
        )
        .unwrap();
        let revision = gate
            .begin_rust_player_block_placement_world_mutation(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                "minecraft:air".into(),
                0,
                "minecraft:stone".into(),
                1,
                "minecraft:air".into(),
                0,
                true,
                1,
            )
            .unwrap();
        assert_eq!(revision, 1);
        gate.authorize_rust_player_action_world_write(
            sequence,
            gate.world_id(),
            gate.epoch().unwrap(),
            "minecraft:overworld",
            position,
            "minecraft:air",
            0,
            "minecraft:stone",
            1,
        )
        .unwrap();
        record_player_stone_placement_snapshot(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
        );
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:air".into(),
            0,
            "minecraft:stone".into(),
            1,
        )
        .unwrap();
        complete_test_rust_world_time_tick(&gate, sequence);
        assert!(gate.acknowledge_tick(sequence, 1));
        tracker
            .confirm_world_snapshot(&gate.last_world_snapshot().unwrap())
            .unwrap();
        let durable_receipt = gate.last_world_commit_receipt().unwrap();
        assert_eq!(durable_receipt.before_block(), ("minecraft:air", 0));
        assert_eq!(durable_receipt.after_block(), ("minecraft:stone", 1));
        let playerdata = M3PlayerDataReadbackReceipt::decode(&format!(
            "RSFPR|1|{}|{}|{}|{}|{}|7|{}|{}|{}|{}|0|minecraft:stone|1|minecraft:air|0|874|{}|true|true|true",
            gate.world_id(),
            gate.epoch().unwrap(),
            sequence,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            player_uuid,
            M3_PLAYER_INVENTORY_PLACEMENT_RECEIPT_VERSION,
            M3_PLAYER_INVENTORY_PLACEMENT_ID,
            M3_PLAYER_INVENTORY_DOMAIN_ID,
            "a".repeat(64),
        ))
        .unwrap();
        gate.record_playerdata_readback_receipt(playerdata).unwrap();
        gate.record_world_durable_receipt(durable_receipt).unwrap();
        assert_eq!(gate.durable_world_revision(), 1);
        assert_eq!(tracker.accepted_world_receipts(), 1);
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn durable_player_action_recovery_restores_checkpoint_without_mutation_authority() {
        let directory = TestDirectory::new("m3-player-action-recovery-checkpoint");
        let prepared =
            prepare_world_root(&directory, "m3-player-action-recovery-checkpoint").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            M3TickGate::new_rust_world_time_player_commit_recovery_authority(&authority).unwrap();
        assert!(!gate.require_rust_player_action_world_mutation);
        assert!(gate.allow_startup_world_authority_restore);

        let receipt = M3WorldCommitReceipt::new(
            authority.world_id(),
            Uuid::from_u128(20),
            Uuid::from_u128(21),
            240,
            1,
            "minecraft:overworld".into(),
            -16,
            70,
            32,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();
        gate.restore_world_commit_baseline(receipt.clone()).unwrap();
        let encoded_checkpoint = M3WorldAuthorityCheckpoint::new(
            authority.world_id(),
            1,
            true,
            vec![M3WorldBlockState {
                world_id: authority.world_id(),
                dimension: "minecraft:overworld".into(),
                position: (-16, 70, 32),
                block_id: "minecraft:gold_block".into(),
                block_state_id: 2091,
                revision: 1,
            }],
        )
        .unwrap()
        .encode_persisted();
        gate.restore_world_authority_checkpoint(&encoded_checkpoint)
            .unwrap();

        assert_eq!(gate.initial_world_revision(), 1);
        assert_eq!(gate.durable_world_revision(), 1);
        assert_eq!(
            super::lock_state(&gate.state)
                .world_block_authority
                .encode_checkpoint()
                .unwrap(),
            encoded_checkpoint
        );
        assert_eq!(gate.failure(), None);
    }

    #[test]
    fn durable_callback_world_receipt_requires_the_exact_forced_playerdata_readback() {
        let directory = TestDirectory::new("m3-callback-playerdata-receipt-required");
        let prepared =
            prepare_world_root(&directory, "m3-callback-playerdata-receipt-required").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let (world_receipt, _) = prepare_inventory_callback_commit(&gate);

        assert_eq!(
            gate.record_world_durable_receipt(world_receipt),
            Err(TickGateFault::MissingPlayerDataReadbackReceipt)
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::MissingPlayerDataReadbackReceipt)
        );
    }

    #[test]
    fn callback_playerdata_commit_blocks_new_ticks_until_saved() {
        let directory = TestDirectory::new("m3-callback-playerdata-pending-snapshot");
        let prepared =
            prepare_world_root(&directory, "m3-callback-playerdata-pending-snapshot").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        prepare_inventory_callback_commit(&gate);
        assert_eq!(gate.service_pending_request(), Ok(false));
        assert_eq!(gate.failure(), None);

        assert_eq!(
            gate.request_and_wait_with_world_snapshot(1, "RSFW|1|1|minecraft:overworld"),
            None
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::TickRequestedDuringTransactionSave)
        );
        assert_eq!(gate.granted_ticks(), 1);
        assert_eq!(gate.acknowledged_ticks(), 1);
        assert_eq!(gate.durable_world_revision(), 0);
        let summary = gate.receipt_journal_summary().unwrap();
        assert!(summary.quarantined);
        assert!(!summary.admission_open);
    }

    #[test]
    fn exact_callback_playerdata_readback_unlocks_the_matching_durable_world_receipt() {
        let directory = TestDirectory::new("m3-callback-playerdata-receipt-accepted");
        let prepared =
            prepare_world_root(&directory, "m3-callback-playerdata-receipt-accepted").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let (world_receipt, encoded_readback) = prepare_inventory_callback_commit(&gate);
        let readback = M3PlayerDataReadbackReceipt::decode(&encoded_readback).unwrap();

        gate.record_playerdata_readback_receipt(readback.clone())
            .unwrap();
        gate.record_playerdata_readback_receipt(readback).unwrap();
        gate.record_world_durable_receipt(world_receipt.clone())
            .unwrap();
        gate.record_world_durable_receipt(world_receipt).unwrap();
        assert_eq!(gate.durable_world_revision(), 1);
        assert_eq!(gate.failure(), None);
    }

    #[test]
    fn callback_playerdata_readback_with_a_different_action_identity_fails_closed() {
        let directory = TestDirectory::new("m3-callback-playerdata-receipt-mismatch");
        let prepared =
            prepare_world_root(&directory, "m3-callback-playerdata-receipt-mismatch").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let (_, encoded_readback) = prepare_inventory_callback_commit(&gate);
        let exact = M3PlayerDataReadbackReceipt::decode(&encoded_readback).unwrap();
        let bad_identity = encoded_readback.replace(
            &format!("|{}|{}|", exact.tick_sequence(), exact.operation_sequence()),
            &format!(
                "|{}|{}|",
                exact.tick_sequence(),
                exact.operation_sequence() + 1
            ),
        );
        let mismatched = M3PlayerDataReadbackReceipt::decode(&bad_identity).unwrap();

        assert_eq!(
            gate.record_playerdata_readback_receipt(mismatched),
            Err(TickGateFault::InvalidPlayerDataReadbackReceipt)
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::InvalidPlayerDataReadbackReceipt)
        );
    }

    #[test]
    fn java_owned_commit_only_action_invalidates_and_commits_after_restart() {
        let directory = TestDirectory::new("m3-java-owned-commit-only-restart");
        let world_name = "m3-java-owned-commit-only-restart";
        let prepared = prepare_world_root(&directory, world_name).unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_id = authority.world_id();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        assert!(!gate.require_rust_player_action_world_mutation);
        assert!(!gate.startup_java_owned_world_baseline());

        let baseline = M3WorldCommitReceipt::new(
            world_id,
            Uuid::from_u128(20),
            Uuid::from_u128(21),
            240,
            1,
            "minecraft:overworld".into(),
            -16,
            70,
            32,
            "minecraft:glass".into(),
            21,
            "minecraft:stone".into(),
            1,
        )
        .unwrap();
        gate.restore_java_owned_world_commit_baseline(baseline)
            .unwrap();
        assert!(gate.startup_java_owned_world_baseline());
        assert_eq!(gate.initial_world_revision(), 1);
        assert!(super::lock_state(&gate.state)
            .world_block_authority
            .encode_checkpoint()
            .is_err());

        let (expectation, player_uuid, position) =
            player_action_expectation_with_result(&gate, M3PlayerActionResult::GoldBlock);
        let (sequence, revision) =
            begin_player_action_world_time_commit(&gate, &expectation, player_uuid, position);
        assert_eq!(revision, 2);
        record_player_action_snapshot_at_result(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
            M3PlayerActionResult::GoldBlock,
        )
        .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();

        gate.invalidate_world_authority_before_java_write().unwrap();
        assert!(super::lock_state(&gate.state)
            .world_block_authority
            .encode_checkpoint()
            .is_err());
        complete_test_rust_world_time_tick(&gate, sequence);
        assert!(gate.acknowledge_tick(sequence, 1));
        let receipt = gate.last_world_commit_receipt().unwrap();
        assert_eq!(receipt.revision(), 2);
        gate.record_world_durable_receipt(receipt).unwrap();
        assert_eq!(gate.durable_world_revision(), 2);
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn java_owned_restart_restores_revision_before_next_action_and_next_restart() {
        let directory = TestDirectory::new("m3-java-owned-restart-revision");
        let world_name = "m3-java-owned-restart-revision";
        let prepared = prepare_world_root(&directory, world_name).unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let original_world_id = authority.world_id();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let baseline = M3WorldCommitReceipt::new(
            original_world_id,
            Uuid::from_u128(20),
            Uuid::from_u128(21),
            240,
            2,
            "minecraft:overworld".into(),
            -16,
            70,
            32,
            "minecraft:glass".into(),
            21,
            "minecraft:stone".into(),
            1,
        )
        .unwrap();
        gate.restore_java_owned_world_commit_baseline(baseline)
            .unwrap();
        assert_eq!(gate.initial_world_revision(), 2);
        assert_eq!(gate.world_revision(), 2);
        assert_eq!(gate.durable_world_revision(), 2);
        assert!(super::lock_state(&gate.state)
            .world_block_authority
            .encode_checkpoint()
            .is_err());

        let (expectation, player_uuid, position) =
            player_action_expectation_with_result(&gate, M3PlayerActionResult::GoldBlock);
        let (sequence, reserved_revision) =
            begin_player_action_world_time_commit(&gate, &expectation, player_uuid, position);
        assert_eq!(reserved_revision, 3);
        record_player_action_snapshot_at_result(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
            M3PlayerActionResult::GoldBlock,
        )
        .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            reserved_revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();
        complete_test_rust_world_time_tick(&gate, sequence);
        assert!(gate.acknowledge_tick(sequence, 1));
        let receipt = gate.last_world_commit_receipt().unwrap();
        assert_eq!(receipt.revision(), 3);
        gate.record_world_durable_receipt(receipt.clone()).unwrap();
        assert_eq!(gate.durable_world_revision(), 3);
        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);

        let prepared = prepare_world_root(&directory, world_name).unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        assert_eq!(authority.world_id(), original_world_id);
        let restarted_gate =
            M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        restarted_gate
            .restore_java_owned_world_commit_baseline(receipt)
            .unwrap();
        assert_eq!(restarted_gate.initial_world_revision(), 3);
        assert_eq!(restarted_gate.world_revision(), 3);
        assert_eq!(restarted_gate.durable_world_revision(), 3);
        let (expectation, player_uuid, position) =
            player_action_expectation_with_result(&restarted_gate, M3PlayerActionResult::GoldBlock);
        let (next_sequence, next_revision) = begin_player_action_world_time_commit(
            &restarted_gate,
            &expectation,
            player_uuid,
            position,
        );
        assert_eq!(next_revision, 4);
        record_player_action_snapshot_at_result(
            &restarted_gate,
            next_sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
            M3PlayerActionResult::GoldBlock,
        )
        .unwrap();
        restarted_gate
            .record_world_commit_receipt(
                next_sequence,
                next_revision,
                "minecraft:overworld".into(),
                position.0,
                position.1,
                position.2,
                "minecraft:glass".into(),
                21,
                "minecraft:gold_block".into(),
                2091,
            )
            .unwrap();
        complete_test_rust_world_time_tick(&restarted_gate, next_sequence);
        assert!(restarted_gate.acknowledge_tick(next_sequence, 1));
        let next_receipt = restarted_gate.last_world_commit_receipt().unwrap();
        assert_eq!(next_receipt.revision(), 4);
        restarted_gate
            .record_world_durable_receipt(next_receipt)
            .unwrap();
        assert_eq!(restarted_gate.durable_world_revision(), 4);
        assert_eq!(restarted_gate.failure(), None);
        assert!(restarted_gate.close_after_server_stop());
    }

    #[test]
    fn rust_world_time_player_mutation_requires_exact_start_write_and_durable_receipts() {
        let directory = TestDirectory::new("m3-rust-time-player-block-mutation");
        let prepared =
            prepare_world_root(&directory, "m3-rust-time-player-block-mutation").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        gate.observe_player_action_start(
            sequence,
            M3PlayerActionStartObservation {
                world_id: gate.world_id(),
                epoch: gate.epoch().unwrap(),
                operation_sequence: expectation.operation_sequence(),
                idempotency_key: expectation.idempotency_key(),
                session_generation: 7,
                player_uuid,
                dimension: "minecraft:overworld".into(),
                position,
                start_packet_sequence: expectation.start_packet_sequence(),
                result_block_id: "minecraft:air".into(),
                block_id: "minecraft:glass".into(),
                block_state_id: 21,
            },
        )
        .unwrap();
        let revision = gate
            .begin_rust_player_action_world_mutation(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
                "minecraft:glass".into(),
                21,
                true,
                true,
                true,
                0,
            )
            .unwrap();
        assert_eq!(revision, 1);
        gate.authorize_rust_player_action_world_write(
            sequence,
            gate.world_id(),
            gate.epoch().unwrap(),
            "minecraft:overworld",
            position,
            "minecraft:glass",
            21,
            "minecraft:air",
            0,
        )
        .unwrap();
        record_player_action_snapshot_at(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
        )
        .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        complete_test_rust_world_time_tick(&gate, sequence);

        assert!(gate.acknowledge_tick(sequence, 1));
        let applied = gate.last_world_commit_receipt().unwrap();
        assert_eq!(applied.epoch(), expectation.epoch());
        assert_eq!(applied.revision(), 1);
        assert_eq!(applied.before_block(), ("minecraft:glass", 21));
        assert_eq!(applied.after_block(), ("minecraft:air", 0));
        gate.record_world_durable_receipt(applied).unwrap();
        assert_eq!(gate.world_revision(), 1);
        assert_eq!(gate.durable_world_revision(), 1);
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn rust_player_action_callback_write_requires_the_exact_second_rust_grant_before_gold_receipt()
    {
        let directory = TestDirectory::new("m3-rust-player-callback-write-grant");
        let prepared =
            prepare_world_root(&directory, "m3-rust-player-callback-write-grant").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let player_uuid = Uuid::from_u128(5);
        let position = (-16, 70, 32);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            gate.world_id(),
            gate.epoch().unwrap(),
            M3PlayerActionResult::GoldBlock,
            true,
        )
        .unwrap();
        let expectation = observe_player_action_pair(&mut tracker, player_uuid, position, 33, 34);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        gate.observe_player_action_start(
            sequence,
            M3PlayerActionStartObservation {
                world_id: gate.world_id(),
                epoch: gate.epoch().unwrap(),
                operation_sequence: expectation.operation_sequence(),
                idempotency_key: expectation.idempotency_key(),
                session_generation: 7,
                player_uuid,
                dimension: "minecraft:overworld".into(),
                position,
                start_packet_sequence: expectation.start_packet_sequence(),
                result_block_id: "minecraft:gold_block".into(),
                block_id: "minecraft:glass".into(),
                block_state_id: 21,
            },
        )
        .unwrap();
        let revision = gate
            .begin_rust_player_action_world_mutation(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
                "minecraft:glass".into(),
                21,
                true,
                true,
                true,
                2_091,
            )
            .unwrap();
        assert_eq!(revision, 1);

        gate.authorize_rust_player_action_world_write(
            sequence,
            gate.world_id(),
            gate.epoch().unwrap(),
            "minecraft:overworld",
            position,
            "minecraft:glass",
            21,
            "minecraft:air",
            0,
        )
        .unwrap();
        gate.authorize_rust_player_action_callback_world_write(
            sequence,
            gate.world_id(),
            gate.epoch().unwrap(),
            "minecraft:overworld",
            position,
            crate::m3_world_mutation::M3_PLAYER_BLOCK_BREAK_CALLBACK_ID,
            "minecraft:air",
            0,
            "minecraft:gold_block",
            2_091,
        )
        .unwrap();

        record_player_action_snapshot_at_result(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
            M3PlayerActionResult::GoldBlock,
        )
        .unwrap();
        tracker
            .confirm_world_snapshot(&gate.last_world_snapshot().unwrap())
            .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2_091,
        )
        .unwrap();
        complete_test_rust_world_time_tick(&gate, sequence);

        assert!(gate.acknowledge_tick(sequence, 1));
        let receipt = gate.last_world_commit_receipt().unwrap();
        assert_eq!(receipt.after_block(), ("minecraft:gold_block", 2_091));
        gate.record_world_durable_receipt(receipt).unwrap();
        assert_eq!(gate.durable_world_revision(), 1);
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn rust_world_time_player_mutation_can_advance_to_another_target_after_durable_receipt() {
        let directory = TestDirectory::new("m3-rust-time-player-cross-target");
        let prepared = prepare_world_root(&directory, "m3-rust-time-player-cross-target").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let player_uuid = Uuid::from_u128(5);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            gate.world_id(),
            gate.epoch().unwrap(),
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        let first_position = (-16, 70, 32);
        let first_expectation =
            observe_player_action_pair(&mut tracker, player_uuid, first_position, 33, 34);
        assert!(tracker
            .observe(
                7,
                player_uuid,
                PlayerActionC2s {
                    action: PlayerAction::StartDestroyBlock,
                    position: BlockPos::new(31, 70, -12),
                    direction: Direction::Up,
                    sequence: VarInt(35),
                },
                Instant::now(),
            )
            .is_err());
        let first_receipt = apply_test_rust_player_mutation(
            &gate,
            &mut tracker,
            &first_expectation,
            player_uuid,
            first_position,
            0,
        );
        gate.record_world_durable_receipt(first_receipt.clone())
            .unwrap();
        assert_eq!(gate.durable_world_revision(), 1);

        let second_position = (31, 70, -12);
        let second_expectation =
            observe_player_action_pair(&mut tracker, player_uuid, second_position, 35, 36);
        let second_receipt = apply_test_rust_player_mutation(
            &gate,
            &mut tracker,
            &second_expectation,
            player_uuid,
            second_position,
            1,
        );
        assert_eq!(second_receipt.revision(), 2);
        assert_eq!(second_receipt.position(), second_position);
        gate.record_world_durable_receipt(second_receipt.clone())
            .unwrap();
        assert_eq!(gate.world_revision(), 2);
        assert_eq!(gate.durable_world_revision(), 2);
        let first_encoded = first_receipt.encode_persisted();
        assert_eq!(
            gate.record_world_durable_receipt(first_receipt),
            Ok(super::DurableReceiptOutcome::Replayed(first_encoded))
        );
        assert_eq!(gate.durable_world_revision(), 2);
        assert_eq!(gate.last_world_commit_receipt(), Some(second_receipt));
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn rust_world_time_player_mutation_rejects_a_new_target_before_prior_revision_is_durable() {
        let directory = TestDirectory::new("m3-rust-time-player-cross-target-not-durable");
        let prepared =
            prepare_world_root(&directory, "m3-rust-time-player-cross-target-not-durable").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let player_uuid = Uuid::from_u128(5);
        let mut tracker = M3PlayerActionTracker::new_with_world_receipt(
            gate.world_id(),
            gate.epoch().unwrap(),
            M3PlayerActionResult::Air,
            true,
        )
        .unwrap();
        let first_position = (-16, 70, 32);
        let first_expectation =
            observe_player_action_pair(&mut tracker, player_uuid, first_position, 33, 34);
        apply_test_rust_player_mutation(
            &gate,
            &mut tracker,
            &first_expectation,
            player_uuid,
            first_position,
            0,
        );
        assert_eq!(gate.world_revision(), 1);
        assert_eq!(gate.durable_world_revision(), 0);

        let second_position = (31, 70, -12);
        let second_expectation =
            observe_player_action_pair(&mut tracker, player_uuid, second_position, 35, 36);
        assert_eq!(
            gate.register_player_action_world_expectation(second_expectation),
            Ok(false)
        );
        assert_eq!(gate.failure(), None);
        assert_eq!(
            gate.request_and_wait_with_world_snapshot(1, "RSFW|1|1|minecraft:overworld"),
            None
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::TickRequestedDuringTransactionSave)
        );
        assert_eq!(gate.granted_ticks(), 1);
        assert_eq!(gate.world_revision(), 1);
        assert_eq!(gate.durable_world_revision(), 0);
    }

    #[test]
    fn rust_world_time_player_action_revision_must_fit_jni_signed_long() {
        let directory = TestDirectory::new("m3-rust-time-player-commit-jni-revision-limit");
        let prepared =
            prepare_world_root(&directory, "m3-rust-time-player-commit-jni-revision-limit")
                .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let baseline = M3WorldCommitReceipt::new(
            authority.world_id(),
            Uuid::from_u128(30),
            Uuid::from_u128(31),
            240,
            i64::MAX as u64,
            "minecraft:overworld".into(),
            -16,
            70,
            32,
            "minecraft:glass".into(),
            21,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();
        gate.restore_world_commit_baseline(
            M3WorldCommitReceipt::decode_persisted(&baseline.encode_persisted()).unwrap(),
        )
        .unwrap();

        let (expectation, player_uuid, position) =
            player_action_expectation_with_result(&gate, M3PlayerActionResult::GoldBlock);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        assert_eq!(
            gate.begin_player_action_world_commit(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
            ),
            Err(TickGateFault::WorldCommitRevisionMismatch)
        );
        assert_eq!(gate.pending_world_commit_revision(), None);
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldCommitRevisionMismatch)
        );
    }

    #[test]
    fn rust_world_time_player_action_commit_rejects_each_snapshot_mismatch() {
        let mismatches = [
            (
                "revision",
                2,
                "minecraft:overworld",
                0,
                0,
                0,
                "minecraft:glass",
                21,
                "minecraft:gold_block",
                2091,
                TickGateFault::WorldCommitRevisionMismatch,
            ),
            (
                "dimension",
                1,
                "minecraft:the_nether",
                -16,
                70,
                32,
                "minecraft:glass",
                21,
                "minecraft:gold_block",
                2091,
                TickGateFault::InvalidWorldCommitReceipt,
            ),
            (
                "position",
                1,
                "minecraft:overworld",
                -15,
                70,
                32,
                "minecraft:glass",
                21,
                "minecraft:gold_block",
                2091,
                TickGateFault::InvalidWorldCommitReceipt,
            ),
            (
                "before-block",
                1,
                "minecraft:overworld",
                -16,
                70,
                32,
                "minecraft:stone",
                21,
                "minecraft:gold_block",
                2091,
                TickGateFault::InvalidWorldCommitReceipt,
            ),
            (
                "before-state",
                1,
                "minecraft:overworld",
                -16,
                70,
                32,
                "minecraft:glass",
                519,
                "minecraft:gold_block",
                2091,
                TickGateFault::InvalidWorldCommitReceipt,
            ),
            (
                "after-block",
                1,
                "minecraft:overworld",
                -16,
                70,
                32,
                "minecraft:glass",
                21,
                "minecraft:air",
                0,
                TickGateFault::InvalidWorldCommitReceipt,
            ),
            (
                "after-state",
                1,
                "minecraft:overworld",
                -16,
                70,
                32,
                "minecraft:glass",
                21,
                "minecraft:gold_block",
                1,
                TickGateFault::InvalidWorldCommitReceipt,
            ),
        ];

        for (name, revision, dimension, x, y, z, before, before_state, after, after_state, fault) in
            mismatches
        {
            let directory = TestDirectory::new(&format!("m3-rust-time-player-commit-{name}"));
            let prepared =
                prepare_world_root(&directory, &format!("m3-rust-time-player-commit-{name}"))
                    .unwrap();
            let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
            let gate = M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
            let (expectation, player_uuid, position) =
                player_action_expectation_with_result(&gate, M3PlayerActionResult::GoldBlock);
            let (sequence, _) =
                begin_player_action_world_time_commit(&gate, &expectation, player_uuid, position);
            record_player_action_snapshot_at_result(
                &gate,
                sequence,
                &expectation,
                player_uuid,
                position,
                Instant::now(),
                M3PlayerActionResult::GoldBlock,
            )
            .unwrap();

            assert_eq!(
                gate.record_world_commit_receipt(
                    sequence,
                    revision,
                    dimension.into(),
                    x,
                    y,
                    z,
                    before.into(),
                    before_state,
                    after.into(),
                    after_state,
                ),
                Err(fault),
                "mismatch case {name} must be rejected"
            );
            assert_eq!(
                gate.failure(),
                Some(fault),
                "mismatch case {name} must fail closed"
            );
        }
    }

    #[test]
    fn exact_player_action_receipt_is_required_before_the_active_tick_can_be_acknowledged() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-receipt-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-receipt").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_java_world_tick(&gate);
        gate.begin_player_action_world_commit(
            sequence,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            7,
            player_uuid,
            position,
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
        )
        .unwrap();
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
        gate.record_world_snapshot(
            sequence,
            7,
            player_uuid,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:air".into(),
            0,
            receipt,
        )
        .unwrap();
        assert!(gate.acknowledge_tick(sequence, 1));
        assert_eq!(gate.acknowledged_ticks(), 1);
    }

    #[test]
    fn java_world_empty_gate_allows_startup_invalidation_without_durable_player_policy() {
        let directory = TestDirectory::new("m3-java-world-empty-startup-invalidation-test");
        let prepared =
            prepare_world_root(&directory, "m3-java-world-empty-startup-invalidation").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();

        assert_eq!(gate.input_mode, super::M3TickInputMode::JavaWorldEmpty);
        assert!(!gate.require_player_action_world_commit);
        assert_eq!(gate.invalidate_world_authority_before_java_write(), Ok(()));
        assert_eq!(gate.failure(), None);
        assert!(super::lock_state(&gate.state)
            .world_block_authority
            .encode_checkpoint()
            .is_err());
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn live_java_handoff_excludes_reserved_rust_actions_until_checkpoint_invalidation() {
        use super::{lock_state, M3RepeatActionRoute};

        let directory = TestDirectory::new("m3-live-java-handoff");
        let prepared = prepare_world_root(&directory, "m3-live-java-handoff").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let route = gate.repeat_action_route();

        assert!(lock_state(&route).reserve_rust_action());
        assert_eq!(gate.begin_repeat_action_java_transfer(), Some(false));
        assert_eq!(*lock_state(&route), M3RepeatActionRoute::RustAction);

        lock_state(&route).release_rust_action();
        assert_eq!(gate.begin_repeat_action_java_transfer(), Some(true));
        assert!(!lock_state(&route).reserve_rust_action());
        assert_eq!(*lock_state(&route), M3RepeatActionRoute::TransferringToJava);

        assert_eq!(gate.invalidate_world_authority_before_java_write(), Ok(()));
        assert_eq!(*lock_state(&route), M3RepeatActionRoute::Java);
        assert!(!lock_state(&route).reserve_rust_action());
        assert_eq!(gate.failure(), None);
    }

    #[test]
    fn player_action_receipt_at_its_deadline_fails_before_tick_acknowledgement() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-expired-receipt-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-expired-receipt").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        let deadline = expectation.deadline();
        let sequence = begin_player_action_commit(&gate, &expectation, player_uuid, position);

        assert_eq!(
            record_player_action_snapshot_at(
                &gate,
                sequence,
                &expectation,
                player_uuid,
                position,
                deadline,
            ),
            Err(TickGateFault::InvalidWorldSnapshot),
        );
        assert!(!gate.acknowledge_tick_at(sequence, 1, deadline));
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn player_action_tick_ack_at_deadline_fails_after_an_on_time_receipt() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-expired-ack-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-expired-ack").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        let deadline = expectation.deadline();
        let sequence = begin_player_action_commit(&gate, &expectation, player_uuid, position);

        record_player_action_snapshot_at(
            &gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            deadline - Duration::from_nanos(1),
        )
        .unwrap();
        assert!(!gate.acknowledge_tick_at(sequence, 1, deadline));
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn active_player_action_cannot_ack_without_its_live_world_receipt() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-missing-receipt-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-missing-receipt").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_java_world_tick(&gate);
        gate.begin_player_action_world_commit(
            sequence,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            7,
            player_uuid,
            position,
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
        )
        .unwrap();

        assert!(!gate.acknowledge_tick(sequence, 1));
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn undispatched_player_action_expectation_fails_the_tick_closed() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-undispatched-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-undispatched").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, _player_uuid, _position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation)
            .unwrap();
        let sequence = begin_java_world_tick(&gate);

        assert!(!gate.acknowledge_tick(sequence, 1));
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn registered_action_allows_its_in_flight_tick_but_fails_at_the_next_undispatched_tick() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-dispatch-deadline-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-dispatch-deadline").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let first_sequence = begin_java_world_tick(&gate);
        let (expectation, _player_uuid, _position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation)
            .unwrap();

        assert!(gate.acknowledge_tick(first_sequence, 1));
        assert_eq!(gate.acknowledged_ticks(), 1);

        let next_sequence = begin_java_world_tick_with_counter(&gate, 1);
        assert!(next_sequence > first_sequence);
        assert!(!gate.acknowledge_tick(next_sequence, 2));
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 1);
    }

    #[test]
    fn wrong_player_action_dispatch_fails_the_gate_closed_before_mutation() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-mismatch-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-mismatch").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_java_world_tick(&gate);
        assert_eq!(
            gate.begin_player_action_world_commit(
                sequence,
                expectation.operation_sequence() + 1,
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
            ),
            Err(TickGateFault::InvalidWorldSnapshot),
        );
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn overlapping_player_action_starts_fail_closed_before_a_world_write_or_revision() {
        let directory = TestDirectory::new("m3-tick-gate-overlapping-player-action-starts-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-overlapping-player-action-starts")
                .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let (first_expectation, first_player, first_position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(first_expectation.clone())
            .unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);

        gate.observe_player_action_start(
            sequence,
            M3PlayerActionStartObservation {
                world_id: gate.world_id(),
                epoch: gate.epoch().unwrap(),
                operation_sequence: first_expectation.operation_sequence(),
                idempotency_key: first_expectation.idempotency_key(),
                session_generation: 7,
                player_uuid: first_player,
                dimension: "minecraft:overworld".into(),
                position: first_position,
                start_packet_sequence: first_expectation.start_packet_sequence(),
                result_block_id: "minecraft:air".into(),
                block_id: "minecraft:glass".into(),
                block_state_id: 21,
            },
        )
        .unwrap();

        let second_start = M3PlayerActionStartObservation {
            world_id: gate.world_id(),
            epoch: gate.epoch().unwrap(),
            operation_sequence: first_expectation.operation_sequence() + 1,
            idempotency_key: Uuid::from_u128(0x5ec0_000d),
            session_generation: 8,
            player_uuid: Uuid::from_u128(8),
            dimension: "minecraft:overworld".into(),
            position: (-15, 70, 32),
            start_packet_sequence: 41,
            result_block_id: "minecraft:air".into(),
            block_id: "minecraft:glass".into(),
            block_state_id: 21,
        };
        assert_eq!(
            gate.observe_player_action_start(sequence, second_start),
            Err(TickGateFault::InvalidWorldSnapshot),
            "the second session must not replace the one admitted Rust-owned action"
        );

        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.world_revision(), 0);
        assert_eq!(gate.durable_world_revision(), 0);
        assert_eq!(gate.acknowledged_ticks(), 0);
        let state = lock_state(&gate.state);
        assert!(state.world_block_authority.current().is_none());
        assert!(state.pending_world_commit_revision.is_none());
    }

    #[test]
    fn wrong_player_action_live_result_fails_before_tick_acknowledgement() {
        let directory = TestDirectory::new("m3-tick-gate-player-action-result-mismatch-test");
        let prepared =
            prepare_world_root(&directory, "m3-tick-gate-player-action-result-mismatch").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();
        let (expectation, player_uuid, position) = player_action_expectation(&gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let sequence = begin_java_world_tick(&gate);
        gate.begin_player_action_world_commit(
            sequence,
            expectation.operation_sequence(),
            expectation.idempotency_key(),
            7,
            player_uuid,
            position,
            expectation.start_packet_sequence(),
            expectation.completion_packet_sequence(),
        )
        .unwrap();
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

        assert_eq!(
            gate.record_world_snapshot(
                sequence,
                7,
                player_uuid,
                "minecraft:overworld".into(),
                position.0,
                position.1,
                position.2,
                "minecraft:gold_block".into(),
                2091,
                receipt,
            ),
            Err(TickGateFault::InvalidWorldSnapshot),
        );
        assert!(!gate.acknowledge_tick(sequence, 1));
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
        assert_eq!(gate.acknowledged_ticks(), 0);
    }

    #[test]
    fn java_request_waits_for_one_rust_grant_and_matching_acknowledgement() {
        let directory = TestDirectory::new("m3-tick-gate-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            assert_eq!(gate.granted_ticks(), 1);
            let sequence = waiter.join().unwrap().unwrap();
            assert_eq!(sequence, 1);
            assert_eq!(gate.active_transaction_idempotency_key(sequence), None);
            assert!(gate.begin_tick(sequence));
            assert_eq!(gate.active_transaction_idempotency_key(sequence), None);
            let transaction = gate.take_started_transaction(sequence).unwrap();
            let transaction = std::str::from_utf8(&transaction).unwrap();
            assert!(transaction.starts_with("RSFT|4|763|"));
            assert!(transaction
                .ends_with("|1|SET_BLOCK|minecraft:overworld|32|80|-64|minecraft:gold_block|1"));
            let key = transaction.split('|').nth(6).unwrap();
            assert_eq!(
                gate.active_transaction_idempotency_key(sequence)
                    .unwrap()
                    .to_string(),
                key
            );
            assert_eq!(gate.active_transaction_idempotency_key(sequence + 1), None);
            assert!(gate.take_started_transaction(sequence).is_none());
            gate.record_world_commit_receipt(
                sequence,
                sequence,
                "minecraft:overworld".into(),
                32,
                80,
                -64,
                "minecraft:glass".into(),
                519,
                "minecraft:gold_block".into(),
                2091,
            )
            .unwrap();
            gate.record_world_snapshot(
                sequence,
                1,
                Uuid::from_u128(5),
                "minecraft:overworld".into(),
                32,
                80,
                -64,
                "minecraft:air".into(),
                0,
                None,
            )
            .unwrap();
            let snapshot = gate.last_world_snapshot().unwrap();
            assert_eq!(snapshot.world_id(), authority.world_id());
            assert_eq!(snapshot.epoch(), gate.epoch().unwrap());
            assert_ne!(snapshot.idempotency_key(), Uuid::nil());
            assert_eq!(snapshot.sequence(), sequence);
            assert_eq!(snapshot.player_uuid(), Uuid::from_u128(5));
            assert_eq!(snapshot.block_id(), "minecraft:air");
            assert!(gate.acknowledge_tick(sequence, 1));
            let receipt = gate.last_world_commit_receipt().unwrap();
            assert_eq!(receipt.world_id(), authority.world_id());
            assert_eq!(receipt.epoch(), gate.epoch().unwrap());
            assert_eq!(receipt.idempotency_key(), Uuid::parse_str(key).unwrap());
            assert_eq!(receipt.sequence(), sequence);
            assert_eq!(receipt.revision(), 1);
            assert_eq!(receipt.before_block(), ("minecraft:glass", 519));
            assert_eq!(receipt.after_block(), ("minecraft:gold_block", 2091));
            assert_eq!(gate.world_revision(), 1);
            assert_eq!(gate.durable_world_revision(), 0);
            assert_eq!(gate.active_transaction_idempotency_key(sequence), None);
            assert_eq!(gate.acknowledged_ticks(), 1);
            assert_eq!(gate.granted_ticks(), 1);
            assert_eq!(gate.failure(), None);
            let receipt = gate.last_world_commit_receipt().unwrap();
            gate.record_world_durable_receipt(receipt.clone()).unwrap();
            assert_eq!(gate.durable_world_revision(), 1);
            gate.record_world_durable_receipt(receipt).unwrap();
            assert_eq!(gate.durable_world_revision(), 1);
            assert!(gate.close_after_server_stop());
            assert_eq!(gate.failure(), None);
        });
        drop(gate);
        drop(authority);
    }

    #[test]
    fn restored_durable_revision_advances_independently_of_the_new_tick_sequence() {
        let directory = TestDirectory::new("m3-tick-gate-durable-baseline");
        let prepared = prepare_world_root(&directory, "m3-durable-baseline").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);
        let baseline = M3WorldCommitReceipt::new(
            authority.world_id(),
            Uuid::from_u128(20),
            Uuid::from_u128(21),
            240,
            40,
            "minecraft:overworld".into(),
            TEST_MARKER_POSITION.0,
            TEST_MARKER_POSITION.1,
            TEST_MARKER_POSITION.2,
            "minecraft:iron_block".into(),
            42,
            "minecraft:gold_block".into(),
            2091,
        )
        .unwrap();
        let persisted = baseline.encode_persisted();
        gate.restore_world_commit_baseline(
            M3WorldCommitReceipt::decode_persisted(&persisted).unwrap(),
        )
        .unwrap();
        assert_eq!(gate.world_revision(), 40);
        assert_eq!(gate.initial_world_revision(), 40);
        assert_eq!(gate.durable_world_revision(), 40);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert_eq!(sequence, 1);
            assert!(gate.begin_tick(sequence));
            let transaction = gate.take_started_transaction(sequence).unwrap();
            let transaction = std::str::from_utf8(&transaction).unwrap();
            assert_eq!(transaction.split('|').nth(5), Some("1"));
            assert_eq!(transaction.rsplit('|').next(), Some("41"));
            gate.record_world_commit_receipt(
                sequence,
                41,
                "minecraft:overworld".into(),
                TEST_MARKER_POSITION.0,
                TEST_MARKER_POSITION.1,
                TEST_MARKER_POSITION.2,
                "minecraft:gold_block".into(),
                2091,
                "minecraft:gold_block".into(),
                2091,
            )
            .unwrap();
            assert!(gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.world_revision(), 41);
            assert_eq!(gate.initial_world_revision(), 40);
            assert_eq!(gate.durable_world_revision(), 40);
            let applied = gate.last_world_commit_receipt().unwrap();
            assert_eq!(
                M3WorldCommitReceipt::decode_persisted(&applied.encode_persisted()).unwrap(),
                applied
            );
            gate.record_world_durable_receipt(applied).unwrap();
            assert_eq!(gate.durable_world_revision(), 41);
            assert_eq!(gate.failure(), None);
            assert!(gate.close_after_server_stop());
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn java_owned_world_gate_grants_an_empty_versioned_batch_without_a_marker() {
        let directory = TestDirectory::new("m3-java-world-tick-gate-test");
        let prepared = prepare_world_root(&directory, "m3-java-world-authority").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_java_world_authority(&authority).unwrap());
        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_world_snapshot(
                    17,
                    "RSFW|1|3|minecraft:overworld|minecraft:the_end|minecraft:the_nether",
                )
            });
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert_eq!(sequence, 1);
            assert!(gate.begin_tick(sequence));
            let batch = gate.take_started_transaction(sequence).unwrap();
            let batch = std::str::from_utf8(&batch).unwrap();
            let fields: Vec<_> = batch.split('|').collect();
            assert_eq!(fields.len(), 19);
            assert_eq!(fields[0..3], ["RSFT", "5", "763"]);
            assert_eq!(fields[3], authority.world_id().to_string());
            assert_eq!(fields[4], gate.epoch().unwrap().to_string());
            assert_eq!(fields[5], sequence.to_string());
            assert_eq!(fields[7..10], ["17", "0", "3"]);
            assert_eq!(
                fields[10..],
                [
                    "minecraft:overworld",
                    "0",
                    "2047",
                    "minecraft:the_end",
                    "0",
                    "2047",
                    "minecraft:the_nether",
                    "0",
                    "2047"
                ]
            );
            let key = fields[6];
            assert_eq!(
                gate.active_transaction_idempotency_key(sequence)
                    .unwrap()
                    .to_string(),
                key,
            );
            assert!(gate.acknowledge_tick(sequence, 18));
            assert_eq!(gate.granted_ticks(), 1);
            assert_eq!(gate.acknowledged_ticks(), 1);
            assert_eq!(gate.failure(), None);
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn profiled_rust_world_time_gate_falls_back_to_java_when_transform_evidence_is_absent() {
        let directory = TestDirectory::new("m3-profiled-world-time-java-fallback");
        let prepared =
            prepare_world_root(&directory, "m3-profiled-world-time-java-fallback").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            Arc::new(M3TickGate::new_profiled_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|3|minecraft:overworld|minecraft:the_end|minecraft:the_nether";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter =
                scope.spawn(move || waiter_gate.request_and_wait_with_world_snapshot(17, snapshot));
            let deadline = Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            let transaction = gate.take_started_transaction(sequence).unwrap();
            let fields: Vec<_> = std::str::from_utf8(&transaction)
                .unwrap()
                .split('|')
                .collect();
            assert_eq!(
                fields[10..],
                [
                    "minecraft:overworld",
                    "0",
                    "2047",
                    "minecraft:the_end",
                    "0",
                    "2047",
                    "minecraft:the_nether",
                    "0",
                    "2047"
                ]
            );
            assert!(gate.acknowledge_tick(sequence, 18));
            assert_eq!(gate.failure(), None);
        });

        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn profiled_player_mutation_requires_transform_evidence_before_any_rust_grant() {
        let directory =
            TestDirectory::new("m3-profiled-world-time-player-action-evidence-required");
        let prepared = prepare_world_root(
            &directory,
            "m3-profiled-world-time-player-action-evidence-required",
        )
        .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            M3TickGate::new_profiled_rust_world_time_player_mutation_authority(&authority).unwrap();
        assert!(gate.require_runtime_world_time_transform_evidence);
        assert!(gate.require_rust_player_action_world_mutation);

        let snapshot = "RSFW|1|1|minecraft:overworld";
        assert_eq!(
            gate.request_and_wait_with_transform_evidence(0, snapshot, false),
            None
        );
        assert_eq!(gate.granted_ticks(), 0);
        assert_eq!(gate.acknowledged_ticks(), 0);
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldTimeRuntimeEvidenceChanged)
        );
        assert_eq!(
            gate.request_and_wait_with_transform_evidence(0, snapshot, true),
            None,
            "late evidence must not re-open the rejected combined profile"
        );

        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn profiled_player_mutation_stops_when_admitted_transform_evidence_disappears() {
        let directory = TestDirectory::new("m3-profiled-world-time-player-action-evidence-loss");
        let prepared = prepare_world_root(
            &directory,
            "m3-profiled-world-time-player-action-evidence-loss",
        )
        .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            M3TickGate::new_profiled_rust_world_time_player_mutation_authority(&authority).unwrap();
        let sequence = begin_profiled_rust_world_time_tick_with_counter(&gate, 0);
        complete_test_rust_world_time_tick(&gate, sequence);
        assert!(gate.acknowledge_tick(sequence, 1));

        assert_eq!(
            gate.request_and_wait_with_transform_evidence(
                1,
                "RSFW|1|1|minecraft:overworld",
                false,
            ),
            None
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldTimeRuntimeEvidenceChanged)
        );
        assert_eq!(gate.granted_ticks(), 1);
        assert_eq!(gate.acknowledged_ticks(), 1);
        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn profiled_rust_world_time_gate_admits_only_the_verified_overworld_time_domain() {
        let directory = TestDirectory::new("m3-profiled-world-time-rust-admission");
        let prepared =
            prepare_world_root(&directory, "m3-profiled-world-time-rust-admission").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            Arc::new(M3TickGate::new_profiled_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|3|minecraft:overworld|minecraft:the_end|minecraft:the_nether";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_transform_evidence(17, snapshot, true)
            });
            let deadline = Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            let transaction = gate.take_started_transaction(sequence).unwrap();
            let fields: Vec<_> = std::str::from_utf8(&transaction)
                .unwrap()
                .split('|')
                .collect();
            assert_eq!(
                fields[10..],
                [
                    "minecraft:overworld",
                    "4",
                    "2043",
                    "minecraft:the_end",
                    "0",
                    "2047",
                    "minecraft:the_nether",
                    "0",
                    "2047"
                ]
            );
            complete_test_rust_world_time_tick(&gate, sequence);
            assert!(gate.acknowledge_tick(sequence, 18));
            assert_eq!(gate.failure(), None);
        });

        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn profiled_rust_world_time_gate_keeps_java_fallback_after_late_evidence() {
        let directory = TestDirectory::new("m3-profiled-world-time-late-evidence");
        let prepared =
            prepare_world_root(&directory, "m3-profiled-world-time-late-evidence").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            Arc::new(M3TickGate::new_profiled_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|1|minecraft:overworld";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_transform_evidence(0, snapshot, false)
            });
            let deadline = Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            gate.take_started_transaction(sequence).unwrap();
            assert!(gate.acknowledge_tick(sequence, 1));
        });

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_transform_evidence(1, snapshot, true)
            });
            let deadline = Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            let transaction = gate.take_started_transaction(sequence).unwrap();
            let fields: Vec<_> = std::str::from_utf8(&transaction)
                .unwrap()
                .split('|')
                .collect();
            assert_eq!(fields[11..13], ["0", "2047"]);
            assert!(gate.acknowledge_tick(sequence, 2));
        });
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn profiled_rust_world_time_gate_stops_if_admitted_transform_evidence_disappears() {
        let directory = TestDirectory::new("m3-profiled-world-time-evidence-loss");
        let prepared =
            prepare_world_root(&directory, "m3-profiled-world-time-evidence-loss").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate =
            Arc::new(M3TickGate::new_profiled_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|1|minecraft:overworld";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_transform_evidence(0, snapshot, true)
            });
            let deadline = Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            gate.take_started_transaction(sequence).unwrap();
            complete_test_rust_world_time_tick(&gate, sequence);
            assert!(gate.acknowledge_tick(sequence, 1));
        });

        assert_eq!(
            gate.request_and_wait_with_transform_evidence(1, snapshot, false),
            None
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldTimeRuntimeEvidenceChanged)
        );
        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn rust_world_time_gate_issues_identity_bound_transitions_and_requires_both_phases() {
        let directory = TestDirectory::new("m3-rust-world-time-gate-test");
        let prepared = prepare_world_root(&directory, "m3-rust-world-time").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|3|minecraft:overworld|minecraft:the_end|minecraft:the_nether";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter =
                scope.spawn(move || waiter_gate.request_and_wait_with_world_snapshot(17, snapshot));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert_eq!(sequence, 1);
            assert!(gate.begin_tick(sequence));
            let encoded = gate.take_started_transaction(sequence).unwrap();
            let fields: Vec<_> = std::str::from_utf8(&encoded).unwrap().split('|').collect();
            assert_eq!(fields.len(), 19);
            assert_eq!(fields[0..3], ["RSFT", "5", "763"]);
            assert_eq!(fields[7..10], ["17", "0", "3"]);
            assert_eq!(
                fields[10..],
                [
                    "minecraft:overworld",
                    "4",
                    "2043",
                    "minecraft:the_end",
                    "0",
                    "2047",
                    "minecraft:the_nether",
                    "0",
                    "2047"
                ]
            );

            let game_time = gate
                .begin_world_time_tick(
                    sequence,
                    "minecraft:overworld".into(),
                    i64::MAX,
                    24_000,
                    true,
                )
                .unwrap();
            assert_eq!(game_time.phase(), M3WorldTimePhase::GameTime);
            assert_eq!(game_time.before(), i64::MAX);
            assert_eq!(game_time.after(), i64::MIN);
            assert_eq!(
                M3WorldTimeTransaction::decode(&game_time.encode()).unwrap(),
                game_time
            );
            gate.record_world_time_commit(
                sequence,
                "minecraft:overworld".into(),
                M3WorldTimePhase::GameTime,
                i64::MIN,
            )
            .unwrap();

            let day_time = gate
                .finish_world_time_tick(
                    sequence,
                    "minecraft:overworld".into(),
                    i64::MIN,
                    24_000,
                    true,
                )
                .unwrap();
            assert_eq!(day_time.phase(), M3WorldTimePhase::DayTime);
            assert_eq!(day_time.before(), 24_000);
            assert_eq!(day_time.after(), 24_001);
            gate.record_world_time_commit(
                sequence,
                "minecraft:overworld".into(),
                M3WorldTimePhase::DayTime,
                24_001,
            )
            .unwrap();
            gate.validate_world_time_state(
                sequence,
                "minecraft:overworld".into(),
                i64::MIN,
                24_001,
            )
            .unwrap();
            assert!(gate.acknowledge_tick(sequence, 18));
            assert_eq!(gate.acknowledged_ticks(), 1);
            assert_eq!(gate.failure(), None);
        });

        assert!(gate.close_after_server_stop());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn non_durable_rust_world_time_can_discard_only_an_unrestored_startup_checkpoint() {
        let directory = TestDirectory::new("m3-rust-world-time-startup-checkpoint-discard");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-startup-checkpoint-discard")
                .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_authority(&authority).unwrap();

        assert!(gate.can_discard_unrestored_world_authority_checkpoint_at_startup());
        gate.invalidate_world_authority_before_java_write().unwrap();
        assert!(!gate.can_discard_unrestored_world_authority_checkpoint_at_startup());
        assert!(super::lock_state(&gate.state)
            .world_block_authority
            .encode_checkpoint()
            .is_err());

        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        complete_test_rust_world_time_tick(&gate, sequence);
        assert!(gate.acknowledge_tick(sequence, 1));
        assert!(!gate.can_discard_unrestored_world_authority_checkpoint_at_startup());
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn startup_checkpoint_discard_preflight_rejects_commit_capable_and_java_empty_gates() {
        let directory = TestDirectory::new("m3-world-authority-startup-checkpoint-preflight");
        let prepared = prepare_world_root(
            &directory,
            "m3-world-authority-startup-checkpoint-preflight",
        )
        .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let commit_gate =
            M3TickGate::new_rust_world_time_player_commit_authority(&authority).unwrap();
        let java_gate = M3TickGate::new_java_world_authority(&authority).unwrap();

        assert!(!commit_gate.can_discard_unrestored_world_authority_checkpoint_at_startup());
        assert!(!java_gate.can_discard_unrestored_world_authority_checkpoint_at_startup());
    }

    #[test]
    fn scheduled_event_time_write_is_authorized_and_committed_as_one_rust_transaction() {
        let directory = TestDirectory::new("m3-rust-world-time-callback-commit-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-callback-commit").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());

        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(sequence, "minecraft:overworld".into(), 100, 6_000, true)
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();

        assert_eq!(
            gate.authorize_world_time_callback_write(
                gate.world_id(),
                gate.epoch().unwrap(),
                sequence,
                1,
                "minecraft:overworld".into(),
                "rsfabric:m3-world-time-unknown-callback-probe".into(),
                M3WorldTimeField::DayTime,
                game_time.after(),
                6_000,
                12_345,
            ),
            Ok(None)
        );
        assert_eq!(gate.failure(), None);
        let callback = gate
            .authorize_world_time_callback_write(
                gate.world_id(),
                gate.epoch().unwrap(),
                sequence,
                1,
                "minecraft:overworld".into(),
                M3WorldTimeCallbackId::ScheduledEventProbe.as_str().into(),
                M3WorldTimeField::DayTime,
                game_time.after(),
                6_000,
                12_345,
            )
            .unwrap()
            .unwrap();
        assert_eq!(callback.sequence(), sequence);
        assert_eq!(callback.operation_sequence(), 1);
        assert_eq!(callback.field(), M3WorldTimeField::DayTime);
        assert_eq!(callback.before(), 6_000);
        assert_eq!(callback.after(), 12_345);
        assert_eq!(
            M3WorldTimeCallbackTransaction::decode(&callback.encode()).unwrap(),
            callback
        );
        gate.record_world_time_callback_write(callback, 12_345)
            .unwrap();

        let day_time = gate
            .finish_world_time_tick(
                sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                12_345,
                true,
            )
            .unwrap();
        assert_eq!(day_time.before(), 12_345);
        assert_eq!(day_time.after(), 12_346);
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            12_346,
        )
        .unwrap();
        gate.validate_world_time_state(sequence, "minecraft:overworld".into(), 101, 12_346)
            .unwrap();
        assert!(gate.acknowledge_tick(sequence, 1));
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());

        drop(gate);
        drop(authority);
    }

    #[test]
    fn callback_time_write_rejects_a_world_epoch_mismatch_before_mutation() {
        let directory = TestDirectory::new("m3-rust-world-time-callback-rejection-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-callback-rejection").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(sequence, "minecraft:overworld".into(), 200, 8_000, true)
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();

        assert_eq!(
            gate.authorize_world_time_callback_write(
                gate.world_id(),
                Uuid::from_u128(99),
                sequence,
                1,
                "minecraft:overworld".into(),
                M3WorldTimeCallbackId::ScheduledEventProbe.as_str().into(),
                M3WorldTimeField::DayTime,
                game_time.after(),
                8_000,
                9_000,
            ),
            Err(TickGateFault::WorldTimeSequenceMismatch)
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldTimeSequenceMismatch)
        );
        assert!(!gate.acknowledge_tick(sequence, 1));
        assert!(gate.close_after_server_stop());
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldTimeSequenceMismatch)
        );

        drop(gate);
        drop(authority);
    }

    #[test]
    fn callback_time_write_rejects_more_than_one_operation_or_a_wrong_live_receipt() {
        let directory = TestDirectory::new("m3-rust-world-time-callback-bound-test");
        let prepared = prepare_world_root(&directory, "m3-rust-world-time-callback-bound").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(sequence, "minecraft:overworld".into(), 300, 10_000, true)
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();
        let callback = gate
            .authorize_world_time_callback_write(
                gate.world_id(),
                gate.epoch().unwrap(),
                sequence,
                1,
                "minecraft:overworld".into(),
                M3WorldTimeCallbackId::ScheduledEventProbe.as_str().into(),
                M3WorldTimeField::DayTime,
                game_time.after(),
                10_000,
                20_000,
            )
            .unwrap()
            .unwrap();
        assert_eq!(callback.sequence(), sequence);
        assert_eq!(
            gate.authorize_world_time_callback_write(
                gate.world_id(),
                gate.epoch().unwrap(),
                sequence,
                2,
                "minecraft:overworld".into(),
                M3WorldTimeCallbackId::ScheduledEventProbe.as_str().into(),
                M3WorldTimeField::DayTime,
                game_time.after(),
                10_000,
                30_000,
            ),
            Err(TickGateFault::WorldTimeCommitMismatch)
        );
        assert!(!gate.acknowledge_tick(sequence, 1));
        assert!(gate.close_after_server_stop());
        assert_eq!(gate.failure(), Some(TickGateFault::WorldTimeCommitMismatch));
        drop(gate);
        drop(authority);

        let directory = TestDirectory::new("m3-rust-world-time-callback-receipt-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-callback-receipt").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(sequence, "minecraft:overworld".into(), 400, 11_000, true)
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();
        let callback = gate
            .authorize_world_time_callback_write(
                gate.world_id(),
                gate.epoch().unwrap(),
                sequence,
                1,
                "minecraft:overworld".into(),
                M3WorldTimeCallbackId::ScheduledEventProbe.as_str().into(),
                M3WorldTimeField::DayTime,
                game_time.after(),
                11_000,
                21_000,
            )
            .unwrap()
            .unwrap();
        assert_eq!(
            gate.record_world_time_callback_write(callback, 21_001),
            Err(TickGateFault::WorldTimeCommitMismatch)
        );
        assert!(!gate.acknowledge_tick(sequence, 1));
        assert!(gate.close_after_server_stop());
        assert_eq!(gate.failure(), Some(TickGateFault::WorldTimeCommitMismatch));
        drop(gate);
        drop(authority);
    }

    #[test]
    fn rust_world_time_gate_skips_disabled_world_time_without_mutating_or_running_phase_two() {
        let directory = TestDirectory::new("m3-rust-world-time-skip-test");
        let prepared = prepare_world_root(&directory, "m3-rust-world-time-skip").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|1|minecraft:overworld";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter =
                scope.spawn(move || waiter_gate.request_and_wait_with_world_snapshot(0, snapshot));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            gate.take_started_transaction(sequence).unwrap();
            let skipped = gate
                .begin_world_time_tick(sequence, "minecraft:overworld".into(), 1234, 5678, false)
                .unwrap();
            assert_eq!(skipped.phase(), M3WorldTimePhase::Skipped);
            assert_eq!(skipped.before(), skipped.after());
            gate.record_world_time_commit(
                sequence,
                "minecraft:overworld".into(),
                M3WorldTimePhase::Skipped,
                1234,
            )
            .unwrap();
            gate.validate_world_time_state(sequence, "minecraft:overworld".into(), 1234, 5678)
                .unwrap();
            assert!(gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.failure(), None);
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn rust_world_time_tick_rejects_missing_and_mismatched_live_commit_receipts() {
        let directory = TestDirectory::new("m3-rust-world-time-commit-receipt-test");
        let prepared = prepare_world_root(&directory, "m3-rust-world-time-commit-receipt").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());
        let snapshot = "RSFW|1|1|minecraft:overworld";

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter =
                scope.spawn(move || waiter_gate.request_and_wait_with_world_snapshot(0, snapshot));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            gate.take_started_transaction(sequence).unwrap();
            let transaction = gate
                .begin_world_time_tick(sequence, "minecraft:overworld".into(), 7, 0, true)
                .unwrap();
            assert_eq!(transaction.after(), 8);
            assert!(matches!(
                gate.record_world_time_commit(
                    sequence,
                    "minecraft:overworld".into(),
                    M3WorldTimePhase::GameTime,
                    9,
                ),
                Err(TickGateFault::WorldTimeCommitMismatch)
            ));
            assert_eq!(gate.failure(), Some(TickGateFault::WorldTimeCommitMismatch));
            assert!(!gate.acknowledge_tick(sequence, 1));
        });

        drop(gate);
        drop(authority);

        let directory = TestDirectory::new("m3-rust-world-time-missing-commit-test");
        let prepared = prepare_world_root(&directory, "m3-rust-world-time-missing-commit").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_world_snapshot(0, "RSFW|1|1|minecraft:overworld")
            });
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            gate.take_started_transaction(sequence).unwrap();
            gate.begin_world_time_tick(sequence, "minecraft:overworld".into(), 7, 0, true)
                .unwrap();
            assert!(!gate.acknowledge_tick(sequence, 1));
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::MissingWorldTimeTransition)
            );
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn rust_world_time_authority_carries_commit_and_callback_values_across_ticks() {
        let directory = TestDirectory::new("m3-rust-world-time-authority-continuity-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-authority-continuity").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_authority(&authority).unwrap();

        let first_sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(
                first_sequence,
                "minecraft:overworld".into(),
                100,
                6_000,
                true,
            )
            .unwrap();
        assert_eq!(game_time.after(), 101);
        gate.record_world_time_commit(
            first_sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            101,
        )
        .unwrap();
        let callback = gate
            .authorize_world_time_callback_write(
                gate.world_id(),
                gate.epoch().unwrap(),
                first_sequence,
                1,
                "minecraft:overworld".into(),
                M3WorldTimeCallbackId::ScheduledEventProbe.as_str().into(),
                M3WorldTimeField::DayTime,
                101,
                6_000,
                7_000,
            )
            .unwrap()
            .unwrap();
        gate.record_world_time_callback_write(callback, 7_000)
            .unwrap();
        let day_time = gate
            .finish_world_time_tick(
                first_sequence,
                "minecraft:overworld".into(),
                101,
                7_000,
                true,
            )
            .unwrap();
        assert_eq!(day_time.before(), 7_000);
        assert_eq!(day_time.after(), 7_001);
        gate.record_world_time_commit(
            first_sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            7_001,
        )
        .unwrap();
        gate.validate_world_time_state(first_sequence, "minecraft:overworld".into(), 101, 7_001)
            .unwrap();
        assert!(gate.acknowledge_tick(first_sequence, 1));

        let second_sequence = begin_rust_world_time_tick_with_counter(&gate, 1);
        assert_eq!(second_sequence, first_sequence + 1);
        let next_game_time = gate
            .begin_world_time_tick(
                second_sequence,
                "minecraft:overworld".into(),
                101,
                7_001,
                true,
            )
            .unwrap();
        assert_eq!(next_game_time.before(), 101);
        assert_eq!(next_game_time.after(), 102);
        gate.record_world_time_commit(
            second_sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            102,
        )
        .unwrap();
        let next_day_time = gate
            .finish_world_time_tick(
                second_sequence,
                "minecraft:overworld".into(),
                102,
                7_001,
                false,
            )
            .unwrap();
        assert_eq!(next_day_time.after(), 7_001);
        gate.record_world_time_commit(
            second_sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            7_001,
        )
        .unwrap();
        gate.validate_world_time_state(second_sequence, "minecraft:overworld".into(), 102, 7_001)
            .unwrap();
        assert!(gate.acknowledge_tick(second_sequence, 2));
        assert_eq!(gate.failure(), None);
        assert!(gate.close_after_server_stop());
    }

    #[test]
    fn rust_world_time_authority_rejects_external_state_between_ticks() {
        let directory = TestDirectory::new("m3-rust-world-time-between-tick-divergence-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-between-tick-divergence").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_authority(&authority).unwrap();

        let first_sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(
                first_sequence,
                "minecraft:overworld".into(),
                100,
                6_000,
                true,
            )
            .unwrap();
        gate.record_world_time_commit(
            first_sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();
        let day_time = gate
            .finish_world_time_tick(
                first_sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                6_000,
                true,
            )
            .unwrap();
        gate.record_world_time_commit(
            first_sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            day_time.after(),
        )
        .unwrap();
        gate.validate_world_time_state(
            first_sequence,
            "minecraft:overworld".into(),
            game_time.after(),
            day_time.after(),
        )
        .unwrap();
        assert!(gate.acknowledge_tick(first_sequence, 1));

        let second_sequence = begin_rust_world_time_tick_with_counter(&gate, 1);
        assert_eq!(
            gate.begin_world_time_tick(
                second_sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                day_time.after() + 1,
                true,
            ),
            Err(TickGateFault::WorldTimeStateDiverged)
        );
        assert_eq!(gate.failure(), Some(TickGateFault::WorldTimeStateDiverged));
        assert!(!gate.acknowledge_tick(second_sequence, 2));
    }

    #[test]
    fn rust_world_time_tick_cannot_be_acknowledged_without_end_state_validation() {
        let directory = TestDirectory::new("m3-rust-world-time-end-state-validation-required-test");
        let prepared = prepare_world_root(
            &directory,
            "m3-rust-world-time-end-state-validation-required",
        )
        .unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_authority(&authority).unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(sequence, "minecraft:overworld".into(), 10, 20, true)
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();
        let day_time = gate
            .finish_world_time_tick(
                sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                20,
                true,
            )
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            day_time.after(),
        )
        .unwrap();

        assert!(!gate.acknowledge_tick(sequence, 1));
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::MissingWorldTimeStateValidation)
        );
    }

    #[test]
    fn rust_world_time_tick_rejects_divergence_at_end_of_server_tick() {
        let directory = TestDirectory::new("m3-rust-world-time-end-state-divergence-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-end-state-divergence").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_authority(&authority).unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(&gate, 0);
        let game_time = gate
            .begin_world_time_tick(sequence, "minecraft:overworld".into(), 10, 20, true)
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::GameTime,
            game_time.after(),
        )
        .unwrap();
        let day_time = gate
            .finish_world_time_tick(
                sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                20,
                true,
            )
            .unwrap();
        gate.record_world_time_commit(
            sequence,
            "minecraft:overworld".into(),
            M3WorldTimePhase::DayTime,
            day_time.after(),
        )
        .unwrap();

        assert_eq!(
            gate.validate_world_time_state(
                sequence,
                "minecraft:overworld".into(),
                game_time.after(),
                day_time.after() + 1,
            ),
            Err(TickGateFault::WorldTimeStateDiverged)
        );
        assert_eq!(gate.failure(), Some(TickGateFault::WorldTimeStateDiverged));
        assert!(!gate.acknowledge_tick(sequence, 1));
    }

    #[test]
    fn java_owned_world_gate_fails_closed_when_the_world_owner_snapshot_is_invalid() {
        let directory = TestDirectory::new("m3-invalid-world-owner-gate-test");
        let prepared = prepare_world_root(&directory, "m3-invalid-world-owner-map").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_java_world_authority(&authority).unwrap();

        assert_eq!(
            gate.request_and_wait_with_world_snapshot(
                17,
                "RSFW|1|2|minecraft:overworld|minecraft:overworld"
            ),
            None
        );
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldOwnerMap));
        assert_eq!(gate.granted_ticks(), 0);
        assert!(!gate.has_pending_request());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn rust_world_time_gate_fails_closed_when_the_overworld_owner_is_absent() {
        let directory = TestDirectory::new("m3-rust-world-time-missing-overworld-test");
        let prepared =
            prepare_world_root(&directory, "m3-rust-world-time-missing-overworld").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new_rust_world_time_authority(&authority).unwrap());

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || {
                waiter_gate.request_and_wait_with_world_snapshot(
                    17,
                    "RSFW|1|2|modded:moon|minecraft:the_nether",
                )
            });
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.has_pending_request());
            assert_eq!(
                gate.service_pending_request(),
                Err(TickGateFault::InvalidWorldOwnerMap)
            );
            assert_eq!(waiter.join().unwrap(), None);
        });

        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldOwnerMap));
        assert_eq!(gate.granted_ticks(), 0);
        assert!(!gate.has_pending_request());
        drop(gate);
        drop(authority);
    }

    #[test]
    fn world_snapshot_from_a_different_sequence_closes_the_active_permit() {
        let directory = TestDirectory::new("m3-tick-gate-snapshot-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-snapshot").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());

            assert_eq!(
                gate.record_world_snapshot(
                    sequence + 1,
                    1,
                    Uuid::from_u128(5),
                    "minecraft:overworld".into(),
                    32,
                    80,
                    -64,
                    "minecraft:air".into(),
                    0,
                    None,
                ),
                Err(TickGateFault::WorldSnapshotSequenceMismatch),
            );
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::WorldSnapshotSequenceMismatch)
            );
            assert!(gate.last_world_snapshot().is_none());
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn duplicate_world_snapshot_closes_the_active_permit() {
        let directory = TestDirectory::new("m3-tick-gate-duplicate-snapshot-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-duplicate-snapshot").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());

            gate.record_world_snapshot(
                sequence,
                1,
                Uuid::from_u128(5),
                "minecraft:overworld".into(),
                32,
                80,
                -64,
                "minecraft:air".into(),
                0,
                None,
            )
            .unwrap();
            assert_eq!(
                gate.record_world_snapshot(
                    sequence,
                    1,
                    Uuid::from_u128(5),
                    "minecraft:overworld".into(),
                    32,
                    80,
                    -64,
                    "minecraft:air".into(),
                    0,
                    None,
                ),
                Err(TickGateFault::DuplicateWorldSnapshot),
            );
            assert_eq!(gate.failure(), Some(TickGateFault::DuplicateWorldSnapshot));
            assert_eq!(gate.last_world_snapshot().unwrap().sequence(), sequence);
            assert!(gate.close_after_server_stop());
            assert_eq!(gate.failure(), Some(TickGateFault::DuplicateWorldSnapshot));
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn tick_cannot_be_acknowledged_until_its_transaction_is_taken_once() {
        let directory = TestDirectory::new("m3-tick-gate-transaction-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-transaction").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            assert_eq!(gate.granted_ticks(), 1);
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(!gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.acknowledged_ticks(), 0);
            assert_eq!(gate.granted_ticks(), 1);
            assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn marker_tick_cannot_be_acknowledged_without_an_applied_commit_receipt() {
        let directory = TestDirectory::new("m3-tick-gate-missing-commit-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-missing-commit").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            assert!(!gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.acknowledged_ticks(), 0);
            assert_eq!(gate.world_revision(), 0);
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::MissingWorldCommitReceipt)
            );
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn marker_commit_receipts_are_single_use_and_must_match_the_next_revision() {
        let directory = TestDirectory::new("m3-tick-gate-commit-revision-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-commit-revision").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            assert_eq!(
                gate.record_world_commit_receipt(
                    sequence,
                    2,
                    "minecraft:overworld".into(),
                    TEST_MARKER_POSITION.0,
                    TEST_MARKER_POSITION.1,
                    TEST_MARKER_POSITION.2,
                    "minecraft:glass".into(),
                    519,
                    "minecraft:gold_block".into(),
                    2091,
                ),
                Err(TickGateFault::WorldCommitRevisionMismatch)
            );
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::WorldCommitRevisionMismatch)
            );
            assert!(!gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.acknowledged_ticks(), 0);
            assert_eq!(gate.world_revision(), 0);
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn marker_commit_receipts_must_match_the_transaction_and_be_single_use() {
        let directory = TestDirectory::new("m3-tick-gate-commit-identity-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-commit-identity").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            assert_eq!(
                gate.record_world_commit_receipt(
                    sequence,
                    sequence,
                    "minecraft:the_nether".into(),
                    TEST_MARKER_POSITION.0,
                    TEST_MARKER_POSITION.1,
                    TEST_MARKER_POSITION.2,
                    "minecraft:glass".into(),
                    519,
                    "minecraft:gold_block".into(),
                    2091,
                ),
                Err(TickGateFault::InvalidWorldCommitReceipt)
            );
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::InvalidWorldCommitReceipt)
            );
            assert_eq!(gate.world_revision(), 0);
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn duplicate_marker_commit_receipt_fails_the_tick_closed() {
        let directory = TestDirectory::new("m3-tick-gate-duplicate-commit-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-duplicate-commit").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));
            assert!(gate.take_started_transaction(sequence).is_some());
            assert_eq!(
                gate.record_world_commit_receipt(
                    sequence,
                    sequence,
                    "minecraft:overworld".into(),
                    TEST_MARKER_POSITION.0,
                    TEST_MARKER_POSITION.1,
                    TEST_MARKER_POSITION.2,
                    "minecraft:glass".into(),
                    519,
                    "minecraft:gold_block".into(),
                    2091,
                ),
                Ok(())
            );
            assert_eq!(
                gate.record_world_commit_receipt(
                    sequence,
                    sequence,
                    "minecraft:overworld".into(),
                    TEST_MARKER_POSITION.0,
                    TEST_MARKER_POSITION.1,
                    TEST_MARKER_POSITION.2,
                    "minecraft:glass".into(),
                    519,
                    "minecraft:gold_block".into(),
                    2091,
                ),
                Err(TickGateFault::DuplicateWorldCommitReceipt)
            );
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::DuplicateWorldCommitReceipt)
            );
            assert_eq!(gate.world_revision(), 0);
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn server_stop_closes_an_idle_gate_without_recording_a_failure() {
        let directory = TestDirectory::new("m3-tick-gate-stop-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-stop").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new(&authority).unwrap();
        register_test_marker(&gate);

        assert!(gate.close_after_server_stop());
        assert_eq!(gate.failure(), None);
        assert_eq!(gate.request_and_wait(0), None);

        drop(gate);
        drop(authority);
    }

    #[test]
    fn server_stop_cancels_and_wakes_an_unanswered_java_request() {
        let directory = TestDirectory::new("m3-tick-gate-cancel-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-cancel").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.has_pending_request());
            assert!(!gate.close_after_server_stop());
            assert_eq!(waiter.join().unwrap(), None);
            assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn server_stop_cancels_a_started_tick_that_was_never_acknowledged() {
        let directory = TestDirectory::new("m3-tick-gate-started-stop-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-started-stop").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());
        register_test_marker(&gate);

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.service_pending_request().unwrap());
            let sequence = waiter.join().unwrap().unwrap();
            assert!(gate.begin_tick(sequence));

            assert!(!gate.close_after_server_stop());
            assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
            assert!(!gate.acknowledge_tick(sequence, 1));
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn marker_position_is_bound_once_and_duplicate_registration_fails_closed() {
        let directory = TestDirectory::new("m3-tick-gate-marker-duplicate-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-marker-duplicate").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new(&authority).unwrap();

        register_test_marker(&gate);
        assert_eq!(
            gate.register_marker_position(33, 80, -64),
            Err(TickGateFault::MarkerPositionAlreadyRegistered)
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::MarkerPositionAlreadyRegistered)
        );
        assert_eq!(gate.request_and_wait(0), None);

        drop(gate);
        drop(authority);
    }

    #[test]
    fn marker_position_must_be_registered_before_the_first_tick_request() {
        let directory = TestDirectory::new("m3-tick-gate-marker-late-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-marker-late").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.has_pending_request());
            assert_eq!(
                gate.register_marker_position(
                    TEST_MARKER_POSITION.0,
                    TEST_MARKER_POSITION.1,
                    TEST_MARKER_POSITION.2,
                ),
                Err(TickGateFault::MarkerPositionRegisteredTooLate)
            );
            assert_eq!(waiter.join().unwrap(), None);
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::MarkerPositionRegisteredTooLate)
            );
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn tick_request_without_a_marker_fails_closed_and_wakes_the_server_thread() {
        let directory = TestDirectory::new("m3-tick-gate-marker-missing-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-marker-missing").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());

        thread::scope(|scope| {
            let waiter_gate = Arc::clone(&gate);
            let waiter = scope.spawn(move || waiter_gate.request_and_wait(0));
            let deadline = std::time::Instant::now() + Duration::from_secs(1);
            while !gate.has_pending_request() && std::time::Instant::now() < deadline {
                thread::yield_now();
            }
            assert!(gate.has_pending_request());
            assert_eq!(
                gate.service_pending_request(),
                Err(TickGateFault::MarkerPositionNotRegistered)
            );
            assert_eq!(waiter.join().unwrap(), None);
            assert_eq!(
                gate.failure(),
                Some(TickGateFault::MarkerPositionNotRegistered)
            );
        });

        drop(gate);
        drop(authority);
    }

    #[test]
    fn out_of_range_marker_coordinates_fail_closed() {
        let directory = TestDirectory::new("m3-tick-gate-marker-invalid-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-marker-invalid").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new(&authority).unwrap();

        assert_eq!(
            gate.register_marker_position(i32::MAX, 80, 0),
            Err(TickGateFault::InvalidMarkerPosition)
        );
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidMarkerPosition));

        drop(gate);
        drop(authority);
    }

    #[test]
    fn marker_height_must_match_the_fixture_fail_closed() {
        let directory = TestDirectory::new("m3-tick-gate-marker-height-test");
        let prepared = prepare_world_root(&directory, "m3-tick-gate-marker-height").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new(&authority).unwrap();

        assert_eq!(
            gate.register_marker_position(0, 81, 0),
            Err(TickGateFault::InvalidMarkerPosition)
        );
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidMarkerPosition));

        drop(gate);
        drop(authority);
    }

    #[test]
    fn player_action_commit_records_bounded_journal_handles_duplicate_durable_and_rejects_stale_epoch(
    ) {
        use crate::m3_receipt_journal::{JournalFault, JournalLookup};

        let directory = TestDirectory::new("m3-tick-gate-journal-commit");
        let prepared = prepare_world_root(&directory, "m3-journal-commit").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let (epoch, revision, tx_idempotency_key, _) = acknowledge_journal_player_action(&gate);

        let receipt = gate.last_world_commit_receipt().unwrap();
        assert_eq!(receipt.idempotency_key(), tx_idempotency_key);
        assert_eq!(
            gate.lookup_committed_receipt_in_journal(epoch, revision, tx_idempotency_key),
            Ok(JournalLookup::InFlight { sequence: revision })
        );
        assert_eq!(
            gate.receipt_journal_summary().unwrap().committed_high_water,
            0
        );
        gate.record_world_durable_receipt(receipt.clone()).unwrap();
        assert_eq!(
            gate.lookup_committed_receipt_in_journal(epoch, revision, tx_idempotency_key),
            Ok(JournalLookup::RetainedReceipt {
                sequence: revision,
                revision: receipt.revision(),
                receipt_bytes: receipt.encode_persisted().into_bytes(),
            })
        );
        assert_eq!(
            gate.lookup_committed_receipt_in_journal(epoch, revision, Uuid::new_v4()),
            Err(JournalFault::IdempotencyKeyMismatch)
        );
        assert_eq!(
            gate.lookup_committed_receipt_in_journal(Uuid::new_v4(), revision, tx_idempotency_key),
            Err(JournalFault::StaleEpoch)
        );

        gate.record_world_durable_receipt(receipt).unwrap();
        let summary = gate.receipt_journal_summary().unwrap();
        assert_eq!(summary.committed_high_water, revision);
        assert_eq!(summary.current_revision, 1);
        assert_eq!(summary.retained_records, 1);
        assert!(!summary.quarantined);
        assert!(gate.close_after_server_stop());

        gate.cleanup_receipt_journal_files();
        drop(gate);
        drop(authority);
    }

    #[test]
    fn journal_io_failure_does_not_publish_a_durable_player_receipt() {
        let directory = TestDirectory::new("m3-tick-gate-journal-io-failure");
        let prepared = prepare_world_root(&directory, "m3-journal-io-failure").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        acknowledge_journal_player_action(&gate);
        assert_eq!(gate.acknowledged_ticks(), 1);

        let receipt = gate.last_world_commit_receipt().unwrap();
        gate.cleanup_receipt_journal_files();
        assert_eq!(
            gate.record_world_durable_receipt(receipt),
            Err(TickGateFault::InvalidWorldCommitReceipt)
        );
        assert_eq!(gate.durable_world_revision(), 0);
        assert!(gate.last_durable_world_commit_receipt().is_none());
        let summary = gate.receipt_journal_summary().unwrap();
        assert_eq!(summary.committed_high_water, 0);
        assert!(!summary.admission_open);
        assert!(summary.quarantined);
    }

    #[test]
    fn durable_player_action_is_backpressured_before_dispatch_until_save_finishes() {
        let directory = TestDirectory::new("m3-tick-gate-journal-dispatch-backpressure");
        let prepared = prepare_world_root(&directory, "m3-journal-dispatch-backpressure").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        acknowledge_journal_player_action(&gate);
        let (next, _, _) = player_action_expectation(&gate);
        assert_eq!(
            gate.register_player_action_world_expectation(next.clone()),
            Ok(false)
        );
        assert_eq!(gate.failure(), None);
        assert_eq!(
            gate.receipt_journal_summary().unwrap().backpressure_events,
            1
        );

        gate.record_world_durable_receipt(gate.last_world_commit_receipt().unwrap())
            .unwrap();
        assert_eq!(
            gate.register_player_action_world_expectation(next),
            Ok(true)
        );
        assert_eq!(gate.durable_world_revision(), 1);
    }

    #[test]
    fn waiting_action_within_its_age_bound_registers_after_the_durable_save() {
        let directory = TestDirectory::new("m3-tick-gate-waiting-action-within-age");
        let prepared = prepare_world_root(&directory, "m3-waiting-action-within-age").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        acknowledge_journal_player_action(&gate);
        let (next, _, _) = player_action_expectation(&gate);
        assert_eq!(
            gate.register_player_action_world_expectation_outcome(next.clone()),
            Ok(M3PlayerActionRegistration::Backpressured)
        );
        let receipt = gate.last_world_commit_receipt().unwrap();
        gate.record_world_durable_receipt(receipt).unwrap();
        assert_eq!(
            gate.register_player_action_world_expectation_outcome(next),
            Ok(M3PlayerActionRegistration::Registered)
        );
        assert_eq!(gate.failure(), None);
    }

    #[test]
    fn waiting_action_past_its_age_bound_is_rejected_for_its_session_without_failing_the_gate() {
        // The save outlives the 2 s action age. The waiting expectation is rejected whether or not the
        // cell still matches it, because the gate never re-validates a stale expectation.
        let directory = TestDirectory::new("m3-tick-gate-waiting-action-expired");
        let prepared = prepare_world_root(&directory, "m3-waiting-action-expired").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        acknowledge_journal_player_action(&gate);
        let (next, _, _) = player_action_expectation(&gate);
        assert_eq!(
            gate.register_player_action_world_expectation_outcome(next.clone()),
            Ok(M3PlayerActionRegistration::Backpressured)
        );
        std::thread::sleep(
            crate::m3_player_action::MAX_PLAYER_ACTION_AGE + Duration::from_millis(200),
        );
        let receipt = gate.last_world_commit_receipt().unwrap();
        gate.record_world_durable_receipt(receipt).unwrap();

        assert_eq!(
            gate.register_player_action_world_expectation_outcome(next.clone()),
            Ok(M3PlayerActionRegistration::SessionRejected)
        );
        assert_eq!(
            gate.register_player_action_world_expectation(next),
            Err(TickGateFault::InvalidWorldSnapshot)
        );
        assert_eq!(gate.failure(), None);
        assert_eq!(gate.durable_world_revision(), 1);
        let summary = gate.receipt_journal_summary().unwrap();
        assert!(summary.admission_open);
        assert!(!summary.quarantined);
    }

    #[test]
    fn waiting_action_from_another_epoch_is_rejected_without_failing_the_gate() {
        let directory = TestDirectory::new("m3-tick-gate-waiting-action-epoch");
        let prepared = prepare_world_root(&directory, "m3-waiting-action-epoch").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let mut tracker = M3PlayerActionTracker::new(
            gate.world_id(),
            Uuid::from_u128(0xE0C4),
            M3PlayerActionResult::Air,
        )
        .unwrap();
        let stale =
            observe_player_action_pair(&mut tracker, Uuid::from_u128(5), (-16, 70, 32), 33, 34);
        assert_eq!(
            gate.register_player_action_world_expectation_outcome(stale),
            Ok(M3PlayerActionRegistration::SessionRejected)
        );
        assert_eq!(gate.failure(), None);
    }

    #[test]
    fn waiting_action_for_a_different_world_still_fails_the_gate_closed() {
        let directory = TestDirectory::new("m3-tick-gate-waiting-action-world");
        let prepared = prepare_world_root(&directory, "m3-waiting-action-world").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let mut tracker = M3PlayerActionTracker::new(
            Uuid::from_u128(0x0BAD),
            gate.epoch().unwrap(),
            M3PlayerActionResult::Air,
        )
        .unwrap();
        let foreign =
            observe_player_action_pair(&mut tracker, Uuid::from_u128(5), (-16, 70, 32), 33, 34);
        assert_eq!(
            gate.register_player_action_world_expectation_outcome(foreign),
            Err(TickGateFault::InvalidWorldSnapshot)
        );
        assert_eq!(gate.failure(), Some(TickGateFault::InvalidWorldSnapshot));
    }

    #[test]
    fn journal_commit_off_the_captured_server_thread_closes_admission() {
        let directory = TestDirectory::new("m3-tick-gate-off-owner-receipt");
        let prepared = prepare_world_root(&directory, "m3-off-owner-receipt").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        acknowledge_journal_player_action(&gate);
        let receipt = gate.last_world_commit_receipt().unwrap();

        // The test thread is the constructing (owner) thread. A receipt from any other thread
        // must not commit the pending batch.
        let off_owner = std::thread::scope(|scope| {
            scope
                .spawn(|| gate.record_world_durable_receipt(receipt.clone()))
                .join()
                .unwrap()
        });
        assert!(off_owner.is_err());
        assert_eq!(gate.durable_world_revision(), 0);
        let summary = gate.receipt_journal_summary().unwrap();
        assert!(!summary.admission_open);

        // The owner thread alone can still commit once it is re-captured on this thread.
        assert!(gate.on_owner_thread());
    }

    #[test]
    fn server_owner_capture_moves_journal_authority_to_the_captured_thread() {
        let directory = TestDirectory::new("m3-tick-gate-owner-capture");
        let prepared = prepare_world_root(&directory, "m3-owner-capture").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        assert!(gate.on_owner_thread());
        std::thread::scope(|scope| {
            scope.spawn(|| gate.capture_owner_thread()).join().unwrap();
        });
        assert!(!gate.on_owner_thread());
        gate.capture_owner_thread();
        assert!(gate.on_owner_thread());
    }

    #[test]
    fn profiles_without_durable_world_actions_do_not_open_a_journal() {
        let directory = TestDirectory::new("m3-tick-gate-without-journal");
        let prepared = prepare_world_root(&directory, "m3-without-journal").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        for gate in [
            M3TickGate::new_java_world_authority(&authority).unwrap(),
            M3TickGate::new_rust_world_time_authority(&authority).unwrap(),
            M3TickGate::new_profiled_rust_world_time_authority(&authority).unwrap(),
        ] {
            assert!(gate.receipt_journal_summary().is_none());
            assert!(gate.close_after_server_stop());
        }
    }

    #[test]
    fn supervisor_expires_a_stalled_save_without_a_java_tick_or_receipt() {
        let directory = TestDirectory::new("m3-tick-gate-journal-save-timeout");
        let prepared = prepare_world_root(&directory, "m3-journal-save-timeout").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new_rust_world_time_player_mutation_authority(&authority).unwrap();
        let (_, _, _, save_started_at) = acknowledge_journal_player_action(&gate);
        let deadline = save_started_at + crate::m3_receipt_journal::WORLD_SAVE_DEADLINE;
        assert!(!gate.has_pending_request());
        assert_eq!(
            gate.check_transaction_deadline_at(deadline - Duration::from_nanos(1)),
            Ok(())
        );
        assert!(gate.epoch().is_some());
        assert_eq!(
            gate.check_transaction_deadline_at(deadline),
            Err(TickGateFault::TransactionSaveDeadlineExpired)
        );
        assert!(gate.epoch().is_none());
        let receipt = gate.last_world_commit_receipt().unwrap();
        assert!(gate.record_world_durable_receipt(receipt).is_err());
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::TransactionSaveDeadlineExpired)
        );
        assert_eq!(gate.granted_ticks(), 1);
        assert_eq!(gate.acknowledged_ticks(), 1);
        assert_eq!(gate.durable_world_revision(), 0);
        let summary = gate.receipt_journal_summary().unwrap();
        assert_eq!(summary.retained_records, 0);
        assert!(summary.quarantined);
    }

    fn acknowledge_journal_player_action(gate: &M3TickGate<'_>) -> (Uuid, u64, Uuid, Instant) {
        let (expectation, player_uuid, position) = player_action_expectation(gate);
        gate.register_player_action_world_expectation(expectation.clone())
            .unwrap();
        let epoch = gate.epoch().unwrap();
        let sequence = begin_rust_world_time_tick_with_counter(gate, 0);
        gate.observe_player_action_start(
            sequence,
            M3PlayerActionStartObservation {
                world_id: gate.world_id(),
                epoch,
                operation_sequence: expectation.operation_sequence(),
                idempotency_key: expectation.idempotency_key(),
                session_generation: 7,
                player_uuid,
                dimension: "minecraft:overworld".into(),
                position,
                start_packet_sequence: expectation.start_packet_sequence(),
                result_block_id: "minecraft:air".into(),
                block_id: "minecraft:glass".into(),
                block_state_id: 21,
            },
        )
        .unwrap();
        let revision = gate
            .begin_rust_player_action_world_mutation(
                sequence,
                expectation.operation_sequence(),
                expectation.idempotency_key(),
                7,
                player_uuid,
                position,
                expectation.start_packet_sequence(),
                expectation.completion_packet_sequence(),
                "minecraft:glass".into(),
                21,
                true,
                true,
                true,
                0,
            )
            .unwrap();
        assert_eq!(revision, 1);
        let tx_idempotency_key = gate.active_transaction_idempotency_key(sequence).unwrap();
        assert_eq!(
            gate.lookup_committed_receipt_in_journal(epoch, revision, tx_idempotency_key),
            Ok(crate::m3_receipt_journal::JournalLookup::InFlight { sequence: revision })
        );

        gate.authorize_rust_player_action_world_write(
            sequence,
            gate.world_id(),
            epoch,
            "minecraft:overworld",
            position,
            "minecraft:glass",
            21,
            "minecraft:air",
            0,
        )
        .unwrap();
        record_player_action_snapshot_at(
            gate,
            sequence,
            &expectation,
            player_uuid,
            position,
            Instant::now(),
        )
        .unwrap();
        gate.record_world_commit_receipt(
            sequence,
            revision,
            "minecraft:overworld".into(),
            position.0,
            position.1,
            position.2,
            "minecraft:glass".into(),
            21,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        complete_test_rust_world_time_tick(gate, sequence);
        let save_started_at = Instant::now();
        assert!(gate.acknowledge_tick_at(sequence, 1, save_started_at));

        (epoch, revision, tx_idempotency_key, save_started_at)
    }

    #[test]
    fn restored_baseline_sets_journal_already_committed_high_water() {
        use crate::m3_receipt_journal::JournalLookup;

        let directory = TestDirectory::new("m3-tick-gate-journal-baseline");
        let prepared = prepare_world_root(&directory, "m3-journal-baseline").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new(&authority).unwrap();
        register_test_marker(&gate);
        let epoch = gate.epoch().unwrap();

        let baseline = M3WorldCommitReceipt::new(
            authority.world_id(),
            Uuid::from_u128(30),
            Uuid::from_u128(31),
            240,
            40,
            "minecraft:overworld".into(),
            TEST_MARKER_POSITION.0,
            TEST_MARKER_POSITION.1,
            TEST_MARKER_POSITION.2,
            "minecraft:glass".into(),
            519,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        gate.restore_world_commit_baseline(baseline.clone())
            .unwrap();

        assert_eq!(
            gate.lookup_committed_receipt_in_journal(epoch, 40, Uuid::from_u128(31)),
            Ok(JournalLookup::AlreadyCommitted {
                sequence: 40,
                current_revision: 40,
                snapshot_refresh_required: true,
            })
        );
        let aged_out = M3WorldCommitReceipt::new(
            authority.world_id(),
            epoch,
            Uuid::from_u128(22),
            239,
            39,
            "minecraft:overworld".into(),
            TEST_MARKER_POSITION.0,
            TEST_MARKER_POSITION.1,
            TEST_MARKER_POSITION.2,
            "minecraft:glass".into(),
            519,
            "minecraft:air".into(),
            0,
        )
        .unwrap();
        assert_eq!(
            gate.record_world_durable_receipt(aged_out),
            Ok(super::DurableReceiptOutcome::SnapshotRefreshRequired {
                current_revision: 40
            })
        );
        assert_eq!(
            gate.failure(),
            Some(TickGateFault::WorldCommitSnapshotRefreshRequired)
        );
        assert!(gate.epoch().is_none());
        assert_eq!(gate.granted_ticks(), 0);
        assert_eq!(gate.durable_world_revision(), 40);
        let summary = gate.receipt_journal_summary().unwrap();
        assert_eq!(summary.committed_high_water, 40);
        assert_eq!(summary.current_revision, 40);
        assert_eq!(summary.retained_records, 0);

        assert!(!summary.admission_open);

        let restarted = M3TickGate::new(&authority).unwrap();
        register_test_marker(&restarted);
        restarted
            .restore_world_commit_baseline(baseline.clone())
            .unwrap();
        assert_eq!(
            restarted.record_world_durable_receipt(baseline),
            Err(TickGateFault::StaleEpoch)
        );
        assert_eq!(restarted.failure(), Some(TickGateFault::StaleEpoch));
        assert_eq!(restarted.durable_world_revision(), 40);
        assert_eq!(
            restarted
                .receipt_journal_summary()
                .unwrap()
                .retained_records,
            0
        );
        drop(restarted);

        gate.cleanup_receipt_journal_files();
        drop(gate);
        drop(authority);
    }
}
