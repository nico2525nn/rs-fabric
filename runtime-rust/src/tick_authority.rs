use std::marker::PhantomData;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use uuid::Uuid;

use crate::{
    m3_world_owner::{M3LoadedWorldSet, M3WorldOwnerMap},
    world_authority::WorldAuthorityLease,
};

/// A Rust grant must arrive strictly before this monotonic deadline.
pub const TICK_PERMIT_DEADLINE: Duration = Duration::from_secs(2);

/// Hybrid authority issues no more than one tick opportunity per 50 ms and
/// discards overdue opportunities instead of replaying them in a catch-up burst.
pub const RUST_TICK_INTERVAL: Duration = Duration::from_millis(50);

/// Monotonic source for Rust-owned tick permits at the live Java tick gate.
///
/// This clock emits at most one opportunity when polled, even if the caller
/// was paused across multiple intervals. A caller may retain one unconsumed
/// opportunity while Java reaches the tick gate, but must drop further pulses
/// instead of accumulating a catch-up queue.
#[derive(Debug)]
pub struct RustTickPermitScheduler {
    next_tick_at: Duration,
    issued_opportunities: u64,
    last_granted_opportunity: u64,
    last_granted_at: Option<Duration>,
}

impl Default for RustTickPermitScheduler {
    fn default() -> Self {
        Self {
            next_tick_at: RUST_TICK_INTERVAL,
            issued_opportunities: 0,
            last_granted_opportunity: 0,
            last_granted_at: None,
        }
    }
}

impl RustTickPermitScheduler {
    /// Emits one tick opportunity when `elapsed` reaches the scheduled time.
    /// The next deadline is based on the observed monotonic time, so delay
    /// cannot accumulate into multiple immediate opportunities.
    pub fn poll(&mut self, elapsed: Duration) -> Option<u64> {
        if elapsed < self.next_tick_at {
            return None;
        }

        self.issued_opportunities = self.issued_opportunities.saturating_add(1);
        self.next_tick_at = elapsed.saturating_add(RUST_TICK_INTERVAL);
        Some(self.issued_opportunities)
    }

    /// Restarts the interval after a deliberate or operational scheduler pause.
    pub fn resume_after_pause(&mut self, elapsed: Duration) {
        self.next_tick_at = elapsed.saturating_add(RUST_TICK_INTERVAL);
    }

    /// Anchors the next opportunity at least one full interval after a
    /// successful permit grant. The caller supplies monotonic time measured
    /// after grant service completes, so bridge-call time cannot shorten the
    /// interval between real ticks.
    pub fn record_granted_opportunity(&mut self, opportunity: u64, elapsed: Duration) -> bool {
        if opportunity == 0
            || opportunity != self.issued_opportunities
            || opportunity <= self.last_granted_opportunity
            || self
                .last_granted_at
                .is_some_and(|last_granted_at| elapsed < last_granted_at)
        {
            return false;
        }

        self.last_granted_opportunity = opportunity;
        self.last_granted_at = Some(elapsed);
        self.next_tick_at = elapsed.saturating_add(RUST_TICK_INTERVAL);
        true
    }

    pub fn issued_opportunities(&self) -> u64 {
        self.issued_opportunities
    }
}

/// The transaction contract reserves at most 1 MiB for one tick's inputs.
pub const MAX_TICK_INPUT_BYTES: usize = 1024 * 1024;

#[cfg(test)]
fn test_world_id() -> Uuid {
    Uuid::from_u128(0x3ac9_5ed2_5598_4d72_80e7_47fe_0000)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum TickGateFault {
    Cancelled,
    InvalidEpoch,
    InvalidWorldIdentity,
    InvalidMarkerPosition,
    InvalidProtocolVersion,
    MarkerPositionAlreadyRegistered,
    MarkerPositionNotRegistered,
    MarkerPositionNotRequired,
    MarkerPositionRegisteredTooLate,
    StaleEpoch,
    WorldIdentityMismatch,
    ProtocolVersionMismatch,
    ConcurrentRequest,
    TickCounterMismatch,
    SequenceExhausted,
    SequenceMismatch,
    IdempotencyKeyMismatch,
    MissingPendingRequest,
    PermitDeadlineExpired,
    TransactionCallbackDeadlineExpired,
    TransactionSaveDeadlineExpired,
    TickRequestedDuringTransactionSave,
    WorldCommitSnapshotRefreshRequired,
    InputBatchTooLarge,
    MissingPermit,
    TickCounterDidNotAdvanceOnce,
    InvalidWorldSnapshot,
    WorldSnapshotOutsideActiveTick,
    WorldSnapshotSequenceMismatch,
    DuplicateWorldSnapshot,
    InvalidWorldOwnerMap,
    MissingWorldCommitReceipt,
    DuplicateWorldCommitReceipt,
    WorldCommitReceiptOutsideActiveTick,
    WorldCommitSequenceMismatch,
    WorldCommitRevisionMismatch,
    InvalidWorldCommitReceipt,
    InvalidPlayerDataReadbackReceipt,
    MissingPlayerDataReadbackReceipt,
    PreviousPlayerDataCommitNotDurable,
    WorldTimeOutsideActiveTick,
    WorldTimeSequenceMismatch,
    WorldTimeStateDiverged,
    WorldTimeRuntimeEvidenceChanged,
    WorldTimeAuthorityStateLimitExceeded,
    WorldTimePhaseMismatch,
    WorldTimeCommitMismatch,
    DuplicateWorldTimeTransition,
    MissingWorldTimeTransition,
    MissingWorldTimeStateValidation,
    InvalidWorldTimeTransaction,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum TickCoordinatorError {
    AdmissionClosed,
    Fault(TickGateFault),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct TickRequest {
    identity: TickInputIdentity,
    pub tick_counter_before: u32,
    pub deadline: Instant,
}

/// Identity binding for one immutable cross-language tick input batch.
///
/// A batch is valid only for the persisted world, negotiated protocol, fresh
/// process epoch, tick sequence, and idempotency key that created its request.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct TickInputIdentity {
    world_id: Uuid,
    protocol_version: u32,
    epoch: Uuid,
    sequence: u64,
    idempotency_key: Uuid,
}

impl TickRequest {
    pub fn input_identity(&self) -> TickInputIdentity {
        self.identity
    }

    pub fn sequence(&self) -> u64 {
        self.identity.sequence
    }

    pub fn idempotency_key(&self) -> Uuid {
        self.identity.idempotency_key
    }

    pub(crate) fn remaining_until_deadline(&self) -> Duration {
        self.deadline.saturating_duration_since(Instant::now())
    }
}

impl TickInputIdentity {
    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub fn protocol_version(&self) -> u32 {
        self.protocol_version
    }

    pub fn epoch(&self) -> Uuid {
        self.epoch
    }

    pub fn sequence(&self) -> u64 {
        self.sequence
    }

    pub fn idempotency_key(&self) -> Uuid {
        self.idempotency_key
    }
}

/// A protocol-validated immutable tick input batch.
///
/// The identity must be extracted from the complete encoded request, including
/// its protocol metadata and framing. The fields and constructor stay private
/// so callers cannot label raw wire bytes as validated input. The bounded
/// protocol validator will be the only production constructor when the
/// cross-language transaction path is wired.
#[derive(Debug, Eq, PartialEq)]
pub struct ValidatedTickInputBatch {
    identity: TickInputIdentity,
    bytes: Box<[u8]>,
}

impl ValidatedTickInputBatch {
    pub fn as_bytes(&self) -> &[u8] {
        &self.bytes
    }

    pub fn identity(&self) -> TickInputIdentity {
        self.identity
    }

    #[cfg(test)]
    fn for_test(identity: TickInputIdentity, bytes: Vec<u8>) -> Self {
        Self {
            identity,
            bytes: bytes.into_boxed_slice(),
        }
    }
}

/// Builds and validates the bounded block-marker transaction used by the
/// isolated M3 tick-gate fixture. It deliberately carries no player/network
/// input and is not a production gameplay transaction constructor.
pub(crate) fn block_marker_batch_for_tick_gate(
    request: TickRequest,
    marker_position: (i32, i32, i32),
    revision: u64,
) -> Result<ValidatedTickInputBatch, TickGateFault> {
    const FORMAT_VERSION: &str = "4";
    if revision == 0 {
        return Err(TickGateFault::WorldCommitRevisionMismatch);
    }
    let block_id = if request.identity.sequence % 2 == 1 {
        "minecraft:gold_block"
    } else {
        "minecraft:iron_block"
    };
    let text = format!(
        "RSFT|{FORMAT_VERSION}|{}|{}|{}|{}|{}|{}|1|SET_BLOCK|minecraft:overworld|{}|{}|{}|{}|{}",
        request.identity.protocol_version,
        request.identity.world_id,
        request.identity.epoch,
        request.identity.sequence,
        request.identity.idempotency_key,
        request.tick_counter_before,
        marker_position.0,
        marker_position.1,
        marker_position.2,
        block_id,
        revision,
    );
    let bytes = text.into_bytes();
    if bytes.len() > MAX_TICK_INPUT_BYTES {
        return Err(TickGateFault::InputBatchTooLarge);
    }
    let text = std::str::from_utf8(&bytes).map_err(|_| TickGateFault::InvalidProtocolVersion)?;
    let fields: Vec<_> = text.split('|').collect();
    if fields.len() != 16 || fields[0] != "RSFT" || fields[1] != FORMAT_VERSION {
        return Err(TickGateFault::InvalidProtocolVersion);
    }
    if fields[2] != request.identity.protocol_version.to_string() {
        return Err(TickGateFault::ProtocolVersionMismatch);
    }
    if fields[3] != request.identity.world_id.to_string() {
        return Err(TickGateFault::WorldIdentityMismatch);
    }
    if fields[4] != request.identity.epoch.to_string()
        || fields[5] != request.identity.sequence.to_string()
    {
        return Err(TickGateFault::SequenceMismatch);
    }
    if fields[6] != request.identity.idempotency_key.to_string() {
        return Err(TickGateFault::IdempotencyKeyMismatch);
    }
    if fields[7] != request.tick_counter_before.to_string() {
        return Err(TickGateFault::TickCounterMismatch);
    }
    if fields[8] != "1"
        || fields[9] != "SET_BLOCK"
        || fields[10] != "minecraft:overworld"
        || fields[11] != marker_position.0.to_string()
        || fields[12] != marker_position.1.to_string()
        || fields[13] != marker_position.2.to_string()
        || fields[14] != block_id
        || fields[15] != revision.to_string()
    {
        return Err(TickGateFault::InputBatchTooLarge);
    }
    Ok(ValidatedTickInputBatch {
        identity: request.identity,
        bytes: bytes.into_boxed_slice(),
    })
}

/// Builds a versioned, identity-bound zero-operation batch for a tick whose
/// world state remains entirely Java-owned. Its per-dimension owner map is
/// derived from the exact loaded-world snapshot and authorizes no Rust world
/// operation.
pub(crate) fn java_world_empty_batch_for_tick_gate(
    request: TickRequest,
    loaded_worlds: &M3LoadedWorldSet,
) -> Result<ValidatedTickInputBatch, TickGateFault> {
    world_domain_batch_for_tick_gate(request, &M3WorldOwnerMap::java_owned_worlds(loaded_worlds))
}

/// Builds the opt-in domain permit that assigns only the Overworld time transition to Rust.
pub(crate) fn rust_world_time_batch_for_tick_gate(
    request: TickRequest,
    owners: &M3WorldOwnerMap,
) -> Result<ValidatedTickInputBatch, TickGateFault> {
    world_domain_batch_for_tick_gate(request, owners)
}

fn world_domain_batch_for_tick_gate(
    request: TickRequest,
    owners: &M3WorldOwnerMap,
) -> Result<ValidatedTickInputBatch, TickGateFault> {
    const FORMAT_VERSION: &str = "5";
    owners
        .validate()
        .map_err(|_| TickGateFault::InvalidWorldOwnerMap)?;
    let mut text = format!(
        "RSFT|{FORMAT_VERSION}|{}|{}|{}|{}|{}|{}|0|{}",
        request.identity.protocol_version,
        request.identity.world_id,
        request.identity.epoch,
        request.identity.sequence,
        request.identity.idempotency_key,
        request.tick_counter_before,
        owners.assignments().len(),
    );
    for assignment in owners.assignments() {
        text.push('|');
        text.push_str(assignment.dimension_id());
        text.push('|');
        text.push_str(&assignment.rust_owned_mask().to_string());
        text.push('|');
        text.push_str(&assignment.java_owned_mask().to_string());
    }
    let bytes = text.into_bytes();
    if bytes.len() > MAX_TICK_INPUT_BYTES {
        return Err(TickGateFault::InputBatchTooLarge);
    }
    let text = std::str::from_utf8(&bytes).map_err(|_| TickGateFault::InvalidProtocolVersion)?;
    let fields: Vec<_> = text.split('|').collect();
    let expected_field_count = 10 + 3 * owners.assignments().len();
    if fields.len() != expected_field_count
        || fields[0] != "RSFT"
        || fields[1] != FORMAT_VERSION
        || fields[8] != "0"
        || fields[9] != owners.assignments().len().to_string()
    {
        return Err(TickGateFault::InvalidProtocolVersion);
    }
    if fields[2] != request.identity.protocol_version.to_string() {
        return Err(TickGateFault::ProtocolVersionMismatch);
    }
    if fields[3] != request.identity.world_id.to_string() {
        return Err(TickGateFault::WorldIdentityMismatch);
    }
    if fields[4] != request.identity.epoch.to_string()
        || fields[5] != request.identity.sequence.to_string()
    {
        return Err(TickGateFault::SequenceMismatch);
    }
    if fields[6] != request.identity.idempotency_key.to_string() {
        return Err(TickGateFault::IdempotencyKeyMismatch);
    }
    if fields[7] != request.tick_counter_before.to_string() {
        return Err(TickGateFault::TickCounterMismatch);
    }
    for (index, assignment) in owners.assignments().iter().enumerate() {
        let field_index = 10 + index * 3;
        if fields[field_index] != assignment.dimension_id()
            || fields[field_index + 1] != assignment.rust_owned_mask().to_string()
            || fields[field_index + 2] != assignment.java_owned_mask().to_string()
        {
            return Err(TickGateFault::InvalidWorldOwnerMap);
        }
    }
    Ok(ValidatedTickInputBatch {
        identity: request.identity,
        bytes: bytes.into_boxed_slice(),
    })
}

/// One immutable input batch granted for exactly one Java lifecycle tick.
/// Its type lifetime keeps the active world lease alive for the permit's full
/// lifetime and prevents widening a permit beyond that authority boundary.
///
/// ```compile_fail
/// use rs_fabric_runtime::tick_authority::TickPermit;
///
/// fn outlive_lease<'lease>(permit: TickPermit<'lease>) -> TickPermit<'static> {
///     permit
/// }
/// ```
#[must_use = "a granted tick permit must be started and acknowledged before another tick is requested"]
#[derive(Debug)]
pub struct TickPermit<'world> {
    identity: TickInputIdentity,
    tick_counter_before: u32,
    input_batch: Box<[u8]>,
    lifecycle: Arc<Mutex<PermitLifecycle>>,
    _world_authority: PhantomData<&'world WorldAuthorityLease>,
}

impl PartialEq for TickPermit<'_> {
    fn eq(&self, other: &Self) -> bool {
        self.identity == other.identity
            && self.tick_counter_before == other.tick_counter_before
            && self.input_batch == other.input_batch
    }
}

impl Eq for TickPermit<'_> {}

impl TickPermit<'_> {
    pub fn epoch(&self) -> Uuid {
        self.identity.epoch
    }

    pub fn world_id(&self) -> Uuid {
        self.identity.world_id
    }

    pub fn protocol_version(&self) -> u32 {
        self.identity.protocol_version
    }

    pub fn idempotency_key(&self) -> Uuid {
        self.identity.idempotency_key
    }

    pub fn sequence(&self) -> u64 {
        self.identity.sequence
    }

    pub fn tick_counter_before(&self) -> u32 {
        self.tick_counter_before
    }

    pub fn input_batch(&self) -> &[u8] {
        &self.input_batch
    }

    /// Claims this grant as the one tick about to mutate the world.
    /// The transition is ordered against coordinator shutdown.
    pub fn try_begin_tick(&self) -> bool {
        let mut lifecycle = lock_lifecycle(&self.lifecycle);
        if lifecycle.closed {
            return false;
        }
        let Some(active) = lifecycle.active.as_mut() else {
            return false;
        };
        if active.identity != self.identity || active.phase != PermitPhase::Granted {
            return false;
        }
        active.phase = PermitPhase::Started;
        true
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum PermitPhase {
    Granted,
    Started,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct ActivePermit {
    identity: TickInputIdentity,
    phase: PermitPhase,
}

#[derive(Debug, Default)]
struct PermitLifecycle {
    closed: bool,
    active: Option<ActivePermit>,
}

fn lock_lifecycle(lifecycle: &Mutex<PermitLifecycle>) -> MutexGuard<'_, PermitLifecycle> {
    lifecycle
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct InFlightTick {
    identity: TickInputIdentity,
    tick_counter_before: u32,
}

/// Serializes Rust-issued tick permits against the one Java server tick loop.
///
/// This state machine does not run a clock. The Java server requests a permit
/// at its real tick entry; Rust grants at most one permit and cannot issue the
/// next sequence until the matching Java tick counter acknowledgement arrives.
#[derive(Debug)]
pub struct TickPermitCoordinator<'world> {
    world_id: Uuid,
    protocol_version: u32,
    _world_authority: PhantomData<&'world WorldAuthorityLease>,
    epoch: Option<Uuid>,
    next_sequence: Option<u64>,
    last_acknowledged_tick_counter: Option<u32>,
    pending_request: Option<TickRequest>,
    in_flight: Option<InFlightTick>,
    lifecycle: Arc<Mutex<PermitLifecycle>>,
    failure: Option<TickGateFault>,
}

impl Drop for TickPermitCoordinator<'_> {
    fn drop(&mut self) {
        self.close_with(TickGateFault::Cancelled);
    }
}

impl<'world> TickPermitCoordinator<'world> {
    /// Creates a coordinator bound to the active persisted world identity and
    /// negotiated cross-language protocol version.
    ///
    /// The runtime must retain `world_authority` for the full lifetime of the
    /// server and coordinator.
    pub fn new(
        world_authority: &'world WorldAuthorityLease,
        protocol_version: u32,
    ) -> Result<Self, TickCoordinatorError> {
        Self::from_context(world_authority.world_id(), protocol_version, Uuid::new_v4())
    }

    fn from_context(
        world_id: Uuid,
        protocol_version: u32,
        epoch: Uuid,
    ) -> Result<Self, TickCoordinatorError> {
        if world_id.is_nil() {
            return Err(TickCoordinatorError::Fault(
                TickGateFault::InvalidWorldIdentity,
            ));
        }
        if protocol_version == 0 {
            return Err(TickCoordinatorError::Fault(
                TickGateFault::InvalidProtocolVersion,
            ));
        }
        if epoch.is_nil() {
            return Err(TickCoordinatorError::Fault(TickGateFault::InvalidEpoch));
        }
        Ok(Self {
            world_id,
            protocol_version,
            _world_authority: PhantomData,
            epoch: Some(epoch),
            next_sequence: Some(1),
            last_acknowledged_tick_counter: None,
            pending_request: None,
            in_flight: None,
            lifecycle: Arc::new(Mutex::new(PermitLifecycle::default())),
            failure: None,
        })
    }

    #[cfg(test)]
    fn from_epoch(epoch: Uuid) -> Result<Self, TickCoordinatorError> {
        Self::from_context(test_world_id(), 1, epoch)
    }

    #[cfg(test)]
    fn with_epoch(epoch: Uuid) -> Result<Self, TickCoordinatorError> {
        Self::from_epoch(epoch)
    }

    pub fn epoch(&self) -> Option<Uuid> {
        self.epoch
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    pub fn is_admitted(&self) -> bool {
        self.epoch.is_some()
    }

    pub fn failure(&self) -> Option<TickGateFault> {
        self.failure
    }

    pub fn request_tick(
        &mut self,
        epoch: Uuid,
        tick_counter_before: u32,
    ) -> Result<TickRequest, TickCoordinatorError> {
        self.request_tick_with_clock(epoch, tick_counter_before, Instant::now)
    }

    #[cfg(test)]
    fn request_tick_at(
        &mut self,
        epoch: Uuid,
        tick_counter_before: u32,
        now: Instant,
    ) -> Result<TickRequest, TickCoordinatorError> {
        self.request_tick_with_clock(epoch, tick_counter_before, || now)
    }

    fn request_tick_with_clock(
        &mut self,
        epoch: Uuid,
        tick_counter_before: u32,
        now: impl FnOnce() -> Instant,
    ) -> Result<TickRequest, TickCoordinatorError> {
        self.require_admission()?;
        if self.epoch != Some(epoch) {
            return self.reject(TickGateFault::StaleEpoch);
        }
        if self.pending_request.is_some() || self.in_flight.is_some() {
            return self.reject(TickGateFault::ConcurrentRequest);
        }
        if let Some(last_counter) = self.last_acknowledged_tick_counter {
            if tick_counter_before != last_counter {
                return self.reject(TickGateFault::TickCounterMismatch);
            }
        }
        let Some(sequence) = self.next_sequence else {
            return self.reject(TickGateFault::SequenceExhausted);
        };
        let now = now();
        let Some(deadline) = now.checked_add(TICK_PERMIT_DEADLINE) else {
            return self.reject(TickGateFault::PermitDeadlineExpired);
        };
        let identity = TickInputIdentity {
            world_id: self.world_id,
            protocol_version: self.protocol_version,
            epoch,
            sequence,
            idempotency_key: Uuid::new_v4(),
        };
        let request = TickRequest {
            identity,
            tick_counter_before,
            deadline,
        };
        self.pending_request = Some(request);
        Ok(request)
    }

    pub fn grant(
        &mut self,
        input_batch: ValidatedTickInputBatch,
    ) -> Result<TickPermit<'world>, TickCoordinatorError> {
        self.grant_with_clock(input_batch, Instant::now)
    }

    #[cfg(test)]
    fn grant_at(
        &mut self,
        epoch: Uuid,
        sequence: u64,
        now: Instant,
        input_batch: Vec<u8>,
    ) -> Result<TickPermit<'world>, TickCoordinatorError> {
        self.require_admission()?;
        let Some(request) = self.pending_request else {
            return self.reject(TickGateFault::MissingPendingRequest);
        };
        let mut identity = request.input_identity();
        identity.epoch = epoch;
        identity.sequence = sequence;
        self.grant_with_clock(
            ValidatedTickInputBatch::for_test(identity, input_batch),
            || now,
        )
    }

    fn grant_with_clock(
        &mut self,
        input_batch: ValidatedTickInputBatch,
        now: impl FnOnce() -> Instant,
    ) -> Result<TickPermit<'world>, TickCoordinatorError> {
        self.require_admission()?;
        if input_batch.identity.world_id != self.world_id {
            return self.reject(TickGateFault::WorldIdentityMismatch);
        }
        if input_batch.identity.protocol_version != self.protocol_version {
            return self.reject(TickGateFault::ProtocolVersionMismatch);
        }
        if self.epoch != Some(input_batch.identity.epoch) {
            return self.reject(TickGateFault::StaleEpoch);
        }
        let Some(request) = self.pending_request else {
            return self.reject(TickGateFault::MissingPendingRequest);
        };
        if request.identity.epoch != input_batch.identity.epoch
            || request.identity.sequence != input_batch.identity.sequence
        {
            return self.reject(TickGateFault::SequenceMismatch);
        }
        if request.identity.idempotency_key != input_batch.identity.idempotency_key {
            return self.reject(TickGateFault::IdempotencyKeyMismatch);
        }
        if input_batch.bytes.len() > MAX_TICK_INPUT_BYTES {
            return self.reject(TickGateFault::InputBatchTooLarge);
        }

        let grant_fault = {
            let mut lifecycle = lock_lifecycle(&self.lifecycle);
            if lifecycle.closed || lifecycle.active.is_some() {
                Some(TickGateFault::MissingPermit)
            } else if now() >= request.deadline {
                Some(TickGateFault::PermitDeadlineExpired)
            } else {
                lifecycle.active = Some(ActivePermit {
                    identity: input_batch.identity,
                    phase: PermitPhase::Granted,
                });
                None
            }
        };
        if let Some(fault) = grant_fault {
            return self.reject(fault);
        }
        self.pending_request = None;
        self.in_flight = Some(InFlightTick {
            identity: input_batch.identity,
            tick_counter_before: request.tick_counter_before,
        });
        Ok(TickPermit {
            identity: input_batch.identity,
            tick_counter_before: request.tick_counter_before,
            input_batch: input_batch.bytes,
            lifecycle: Arc::clone(&self.lifecycle),
            _world_authority: PhantomData,
        })
    }

    /// Closes admission when the Java waiter reaches the deadline without a grant.
    /// The boundary is intentionally inclusive: `now == deadline` is expired.
    pub fn expire_pending(&mut self) -> bool {
        let expired = self
            .pending_request
            .is_some_and(|request| Instant::now() >= request.deadline);
        self.finish_expiration(expired)
    }

    #[cfg(test)]
    fn expire_pending_at(&mut self, now: Instant) -> bool {
        let expired = self
            .pending_request
            .is_some_and(|request| now >= request.deadline);
        self.finish_expiration(expired)
    }

    fn finish_expiration(&mut self, expired: bool) -> bool {
        if expired {
            self.close_with(TickGateFault::PermitDeadlineExpired);
            true
        } else {
            false
        }
    }

    pub fn acknowledge(
        &mut self,
        epoch: Uuid,
        sequence: u64,
        tick_counter_after: u32,
    ) -> Result<(), TickCoordinatorError> {
        let Some(in_flight) = self.in_flight else {
            self.require_admission()?;
            return self.reject(TickGateFault::MissingPermit);
        };
        if in_flight.identity.epoch != epoch {
            return self.reject(TickGateFault::StaleEpoch);
        }
        if in_flight.identity.sequence != sequence {
            return self.reject(TickGateFault::SequenceMismatch);
        }
        if lock_lifecycle(&self.lifecycle).active
            != Some(ActivePermit {
                identity: in_flight.identity,
                phase: PermitPhase::Started,
            })
        {
            return self.reject(TickGateFault::MissingPermit);
        }
        // Minecraft 1.20.1 stores this counter in an `int`; preserve its raw
        // 32-bit progression across Java's specified integer wraparound.
        let expected_tick_counter = in_flight.tick_counter_before.wrapping_add(1);
        if tick_counter_after != expected_tick_counter {
            return self.reject(TickGateFault::TickCounterDidNotAdvanceOnce);
        }

        let active_permit_changed = {
            let mut lifecycle = lock_lifecycle(&self.lifecycle);
            if lifecycle.active
                != Some(ActivePermit {
                    identity: in_flight.identity,
                    phase: PermitPhase::Started,
                })
            {
                true
            } else {
                lifecycle.active = None;
                false
            }
        };
        if active_permit_changed {
            return self.reject(TickGateFault::MissingPermit);
        }
        self.in_flight = None;
        if self.epoch.is_some() {
            self.last_acknowledged_tick_counter = Some(tick_counter_after);
            self.next_sequence = sequence.checked_add(1);
        }
        Ok(())
    }

    /// Invalidates this process epoch and discards every pending grant.
    pub fn close(&mut self) {
        self.close_with(TickGateFault::Cancelled);
    }

    pub(crate) fn fail_with(&mut self, fault: TickGateFault) {
        self.close_with(fault);
    }

    /// Ends an orderly server lifecycle without recording a failure.
    ///
    /// An outstanding request or permit makes the shutdown incomplete and
    /// closes admission with `Cancelled`; an already closed epoch keeps its
    /// original failure for diagnostics.
    pub fn close_cleanly(&mut self) -> bool {
        if self.epoch.is_none() {
            return true;
        }
        if self.pending_request.is_some() || self.in_flight.is_some() {
            self.close_with(TickGateFault::Cancelled);
            return false;
        }

        let mut lifecycle = lock_lifecycle(&self.lifecycle);
        if lifecycle.active.is_some() {
            drop(lifecycle);
            self.close_with(TickGateFault::Cancelled);
            return false;
        }
        lifecycle.closed = true;
        self.epoch = None;
        self.next_sequence = None;
        self.last_acknowledged_tick_counter = None;
        true
    }

    fn require_admission(&self) -> Result<(), TickCoordinatorError> {
        if self.epoch.is_some() {
            Ok(())
        } else {
            Err(TickCoordinatorError::AdmissionClosed)
        }
    }

    fn reject<T>(&mut self, fault: TickGateFault) -> Result<T, TickCoordinatorError> {
        self.close_with(fault);
        Err(TickCoordinatorError::Fault(fault))
    }

    fn close_with(&mut self, fault: TickGateFault) {
        let preserve_started_tick = {
            let mut lifecycle = lock_lifecycle(&self.lifecycle);
            lifecycle.closed = true;
            match lifecycle.active {
                Some(active) if active.phase == PermitPhase::Granted => {
                    lifecycle.active = None;
                    false
                }
                Some(active) if active.phase == PermitPhase::Started => true,
                _ => false,
            }
        };
        if self.epoch.is_some() {
            self.epoch = None;
            self.pending_request = None;
            if !preserve_started_tick {
                self.in_flight = None;
            }
            self.failure = Some(fault);
        }
    }
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Barrier, Mutex};
    use std::time::{Duration, Instant};

    use uuid::Uuid;

    use crate::{test_support::TestDirectory, world_authority::WorldAuthorityLease};

    use super::{
        test_world_id, RustTickPermitScheduler, TickCoordinatorError, TickGateFault,
        TickPermitCoordinator, ValidatedTickInputBatch, MAX_TICK_INPUT_BYTES, RUST_TICK_INTERVAL,
        TICK_PERMIT_DEADLINE,
    };

    fn epoch() -> Uuid {
        Uuid::from_u128(0x3ac9_5ed2_5598_4d72_80e7_47fe_47d1_0001)
    }

    fn start() -> Instant {
        Instant::now()
    }

    #[test]
    fn rust_tick_permit_scheduler_emits_one_opportunity_and_drops_overdue_ticks() {
        let mut scheduler = RustTickPermitScheduler::default();

        assert_eq!(
            scheduler.poll(RUST_TICK_INTERVAL - Duration::from_nanos(1)),
            None
        );
        assert_eq!(scheduler.poll(RUST_TICK_INTERVAL), Some(1));
        assert_eq!(scheduler.poll(RUST_TICK_INTERVAL), None);

        let delayed = Duration::from_millis(420);
        assert_eq!(scheduler.poll(delayed), Some(2));
        assert_eq!(scheduler.poll(delayed), None);
        assert_eq!(
            scheduler.poll(delayed + RUST_TICK_INTERVAL - Duration::from_nanos(1)),
            None
        );
        assert_eq!(scheduler.poll(delayed + RUST_TICK_INTERVAL), Some(3));
        assert_eq!(scheduler.issued_opportunities(), 3);
    }

    #[test]
    fn rust_tick_permit_scheduler_does_not_replay_startup_intervals() {
        let mut scheduler = RustTickPermitScheduler::default();
        let first_java_request = Duration::from_secs(20);

        assert_eq!(scheduler.poll(first_java_request), Some(1));
        assert_eq!(scheduler.poll(first_java_request), None);
        assert_eq!(
            scheduler.poll(first_java_request + RUST_TICK_INTERVAL),
            Some(2)
        );
    }

    #[test]
    fn rust_tick_permit_scheduler_restarts_full_interval_after_pause() {
        let mut scheduler = RustTickPermitScheduler::default();
        let pause_ends = Duration::from_secs(3);

        assert_eq!(scheduler.poll(RUST_TICK_INTERVAL), Some(1));
        scheduler.resume_after_pause(pause_ends);

        assert_eq!(scheduler.poll(pause_ends), None);
        assert_eq!(scheduler.poll(pause_ends + RUST_TICK_INTERVAL), Some(2));
    }

    #[test]
    fn granted_tick_starts_a_full_interval_after_grant_completion() {
        let mut scheduler = RustTickPermitScheduler::default();
        let first_opportunity = scheduler.poll(RUST_TICK_INTERVAL).unwrap();
        let first_grant_completed = RUST_TICK_INTERVAL + Duration::from_millis(8);

        assert!(scheduler.record_granted_opportunity(first_opportunity, first_grant_completed));
        assert!(!scheduler.record_granted_opportunity(first_opportunity, first_grant_completed));
        assert_eq!(
            scheduler.poll(first_grant_completed + RUST_TICK_INTERVAL - Duration::from_nanos(1)),
            None
        );
        assert_eq!(
            scheduler.poll(first_grant_completed + RUST_TICK_INTERVAL),
            Some(2)
        );
        assert!(!scheduler
            .record_granted_opportunity(2, first_grant_completed - Duration::from_nanos(1)));
        assert!(scheduler.record_granted_opportunity(2, first_grant_completed + RUST_TICK_INTERVAL));
    }

    #[test]
    fn production_constructor_binds_the_world_lease_and_rejects_unnegotiated_version() {
        let world_root = TestDirectory::new("tick-authority-test");
        let world_authority = WorldAuthorityLease::acquire(&world_root).unwrap();
        let coordinator = TickPermitCoordinator::new(&world_authority, 7).unwrap();
        let next_process_epoch = TickPermitCoordinator::new(&world_authority, 7).unwrap();

        assert_eq!(coordinator.world_id, world_authority.world_id());
        assert_eq!(coordinator.protocol_version, 7);
        assert!(!coordinator.epoch.unwrap().is_nil());
        assert_ne!(coordinator.epoch, next_process_epoch.epoch);
        assert_eq!(
            TickPermitCoordinator::new(&world_authority, 0).err(),
            Some(TickCoordinatorError::Fault(
                TickGateFault::InvalidProtocolVersion
            ))
        );

        drop(coordinator);
        drop(next_process_epoch);
        drop(world_authority);
    }

    #[test]
    fn test_coordinator_context_rejects_nil_world_and_epoch() {
        assert_eq!(
            TickPermitCoordinator::from_context(Uuid::nil(), 1, epoch()).err(),
            Some(TickCoordinatorError::Fault(
                TickGateFault::InvalidWorldIdentity
            ))
        );
        assert_eq!(
            TickPermitCoordinator::from_context(test_world_id(), 1, Uuid::nil()).err(),
            Some(TickCoordinatorError::Fault(TickGateFault::InvalidEpoch))
        );
    }

    #[test]
    fn one_rust_permit_matches_one_java_tick_before_next_sequence() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 90, now).unwrap();
        assert_eq!(request.sequence(), 1);

        let permit = gate
            .grant_at(
                epoch(),
                request.sequence(),
                now + Duration::from_millis(1),
                vec![1, 2, 3],
            )
            .unwrap();
        assert_eq!(permit.sequence(), 1);
        assert_eq!(permit.tick_counter_before, 90);
        assert_eq!(permit.input_batch(), [1, 2, 3]);
        assert_eq!(
            gate.request_tick_at(epoch(), 90, now + Duration::from_millis(2)),
            Err(TickCoordinatorError::Fault(
                TickGateFault::ConcurrentRequest
            ))
        );
        assert!(!gate.is_admitted());
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn next_sequence_requires_the_previous_exact_tick_acknowledgement() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 90, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence(), 91).unwrap();

        let next = gate
            .request_tick_at(epoch(), 91, now + Duration::from_millis(50))
            .unwrap();
        assert_eq!(next.sequence(), 2);
        assert!(gate
            .grant_at(
                epoch(),
                next.sequence(),
                now + Duration::from_millis(50),
                Vec::new(),
            )
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), next.sequence(), 92).unwrap();
    }

    #[test]
    fn permit_published_strictly_before_deadline_is_accepted() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        let permit = gate
            .grant_at(
                epoch(),
                request.sequence(),
                request.deadline - Duration::from_nanos(1),
                Vec::new(),
            )
            .unwrap();
        assert_eq!(permit.sequence(), 1);
        assert!(gate.is_admitted());
    }

    #[test]
    fn permit_at_exact_deadline_is_rejected_and_invalidates_epoch() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        assert_eq!(request.deadline, now + TICK_PERMIT_DEADLINE);
        assert_eq!(
            gate.grant_at(epoch(), request.sequence(), request.deadline, Vec::new()),
            Err(TickCoordinatorError::Fault(
                TickGateFault::PermitDeadlineExpired
            ))
        );
        assert_eq!(gate.failure(), Some(TickGateFault::PermitDeadlineExpired));
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn permit_after_deadline_is_rejected() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        assert_eq!(
            gate.grant_at(
                epoch(),
                request.sequence(),
                request.deadline + Duration::from_nanos(1),
                Vec::new()
            ),
            Err(TickCoordinatorError::Fault(
                TickGateFault::PermitDeadlineExpired
            ))
        );
    }

    #[test]
    fn public_grant_uses_current_time_after_pending_deadline() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, Instant::now()).unwrap();
        gate.pending_request.as_mut().unwrap().deadline = Instant::now() - Duration::from_nanos(1);

        assert_eq!(
            gate.grant(ValidatedTickInputBatch::for_test(
                request.input_identity(),
                Vec::new()
            ),),
            Err(TickCoordinatorError::Fault(
                TickGateFault::PermitDeadlineExpired
            ))
        );
    }

    #[test]
    fn acknowledgement_requires_a_successfully_started_permit() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 10, now).unwrap();
        let _permit = gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap();

        assert_eq!(
            gate.acknowledge(epoch(), request.sequence(), 11),
            Err(TickCoordinatorError::Fault(TickGateFault::MissingPermit))
        );
        assert_eq!(gate.failure(), Some(TickGateFault::MissingPermit));
    }

    #[test]
    fn close_revokes_a_granted_permit_before_it_can_begin() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 10, now).unwrap();
        let permit = gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap();

        gate.close();

        assert!(!permit.try_begin_tick());
        assert_eq!(gate.in_flight, None);
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence(), 11),
            Err(TickCoordinatorError::AdmissionClosed)
        );
    }

    #[test]
    fn dropping_coordinator_revokes_an_unstarted_permit() {
        let now = start();
        let (gate, permit) = {
            let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
            let request = gate.request_tick_at(epoch(), 10, now).unwrap();
            let permit = gate
                .grant_at(epoch(), request.sequence(), now, Vec::new())
                .unwrap();
            (gate, permit)
        };
        drop(gate);

        assert!(!permit.try_begin_tick());
    }

    #[test]
    fn permit_can_begin_once_and_old_permit_cannot_start_a_later_tick() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let first_request = gate.request_tick_at(epoch(), 10, now).unwrap();
        let first = gate
            .grant_at(epoch(), first_request.sequence(), now, Vec::new())
            .unwrap();
        assert!(first.try_begin_tick());
        assert!(!first.try_begin_tick());
        gate.acknowledge(epoch(), first_request.sequence(), 11)
            .unwrap();

        let next = gate.request_tick_at(epoch(), 11, now).unwrap();
        let second = gate
            .grant_at(epoch(), next.sequence(), now, Vec::new())
            .unwrap();
        assert!(!first.try_begin_tick());
        assert!(second.try_begin_tick());
    }

    #[test]
    fn close_after_begin_allows_only_that_started_tick_to_acknowledge() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 10, now).unwrap();
        let permit = gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap();
        assert!(permit.try_begin_tick());

        gate.close();

        assert!(!permit.try_begin_tick());
        gate.acknowledge(epoch(), request.sequence(), 11).unwrap();
        assert!(!gate.is_admitted());
        assert_eq!(gate.in_flight, None);
    }

    #[test]
    fn close_and_begin_race_has_one_linearized_outcome() {
        for _ in 0..32 {
            let gate = Arc::new(Mutex::new(
                TickPermitCoordinator::with_epoch(epoch()).unwrap(),
            ));
            let permit = {
                let mut gate = gate.lock().unwrap();
                let request = gate.request_tick(epoch(), 10).unwrap();
                Arc::new(
                    gate.grant(ValidatedTickInputBatch::for_test(
                        request.input_identity(),
                        Vec::new(),
                    ))
                    .unwrap(),
                )
            };
            let barrier = Arc::new(Barrier::new(3));

            let begin_barrier = Arc::clone(&barrier);
            let begin_permit = std::thread::spawn({
                let permit = Arc::clone(&permit);
                move || {
                    begin_barrier.wait();
                    permit.try_begin_tick()
                }
            });
            let close_barrier = Arc::clone(&barrier);
            let close_gate = Arc::clone(&gate);
            let close_thread = std::thread::spawn(move || {
                close_barrier.wait();
                close_gate.lock().unwrap().close();
            });

            barrier.wait();
            let began = begin_permit.join().unwrap();
            close_thread.join().unwrap();

            let mut gate = gate.lock().unwrap();
            if began {
                gate.acknowledge(epoch(), permit.sequence(), 11).unwrap();
            } else {
                assert_eq!(
                    gate.acknowledge(epoch(), permit.sequence(), 11),
                    Err(TickCoordinatorError::AdmissionClosed)
                );
            }
            assert!(!gate.is_admitted());
        }
    }

    #[test]
    fn waiting_java_tick_expires_at_the_inclusive_deadline() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        assert!(!gate.expire_pending_at(request.deadline - Duration::from_nanos(1)));
        assert!(gate.expire_pending_at(request.deadline));
        assert_eq!(gate.failure(), Some(TickGateFault::PermitDeadlineExpired));
        assert_eq!(
            gate.grant_at(epoch(), request.sequence(), request.deadline, Vec::new()),
            Err(TickCoordinatorError::AdmissionClosed)
        );
    }

    #[test]
    fn duplicate_request_closes_admission_before_a_second_permit() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        gate.request_tick_at(epoch(), 0, now).unwrap();
        assert_eq!(
            gate.request_tick_at(epoch(), 0, now),
            Err(TickCoordinatorError::Fault(
                TickGateFault::ConcurrentRequest
            ))
        );
        assert_eq!(gate.failure(), Some(TickGateFault::ConcurrentRequest));
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn stale_epoch_closes_admission() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let stale = Uuid::from_u128(0x3ac9_5ed2_5598_4d72_80e7_47fe_0002);
        assert_eq!(
            gate.request_tick_at(stale, 0, start()),
            Err(TickCoordinatorError::Fault(TickGateFault::StaleEpoch))
        );
        assert_eq!(gate.failure(), Some(TickGateFault::StaleEpoch));
    }

    #[test]
    fn validated_batch_cannot_be_replayed_into_a_later_sequence() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let first_request = gate.request_tick_at(epoch(), 0, now).unwrap();
        let stale_batch =
            ValidatedTickInputBatch::for_test(first_request.input_identity(), vec![1, 2, 3]);
        assert!(gate
            .grant_at(epoch(), first_request.sequence(), now, vec![1, 2, 3])
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), first_request.sequence(), 1)
            .unwrap();

        let second_request = gate.request_tick_at(epoch(), 1, now).unwrap();
        assert_eq!(second_request.sequence(), first_request.sequence() + 1);
        assert_ne!(
            second_request.idempotency_key(),
            first_request.idempotency_key()
        );
        assert_eq!(
            gate.grant(stale_batch),
            Err(TickCoordinatorError::Fault(TickGateFault::SequenceMismatch))
        );
        assert_eq!(gate.failure(), Some(TickGateFault::SequenceMismatch));
    }

    #[test]
    fn validated_batch_identity_can_be_consumed_only_once() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        let duplicate = ValidatedTickInputBatch::for_test(request.input_identity(), Vec::new());
        let permit = gate
            .grant_at(epoch(), request.sequence(), start(), Vec::new())
            .unwrap();
        assert!(permit.try_begin_tick());
        assert_eq!(
            gate.grant(duplicate),
            Err(TickCoordinatorError::Fault(
                TickGateFault::MissingPendingRequest
            ))
        );
        gate.acknowledge(epoch(), request.sequence(), 1).unwrap();
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn validated_batch_must_match_persisted_world_and_negotiated_protocol() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        let mut identity = request.input_identity();
        identity.world_id = Uuid::from_u128(0x3ac9_5ed2_5598_4d72_80e7_47fe_0003);
        assert_eq!(
            gate.grant(ValidatedTickInputBatch::for_test(identity, Vec::new())),
            Err(TickCoordinatorError::Fault(
                TickGateFault::WorldIdentityMismatch
            ))
        );

        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        let mut identity = request.input_identity();
        identity.protocol_version += 1;
        assert_eq!(
            gate.grant(ValidatedTickInputBatch::for_test(identity, Vec::new())),
            Err(TickCoordinatorError::Fault(
                TickGateFault::ProtocolVersionMismatch
            ))
        );
    }

    #[test]
    fn validated_batch_must_match_request_idempotency_key() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        let mut identity = request.input_identity();
        identity.idempotency_key = Uuid::new_v4();
        assert_eq!(
            gate.grant(ValidatedTickInputBatch::for_test(identity, Vec::new())),
            Err(TickCoordinatorError::Fault(
                TickGateFault::IdempotencyKeyMismatch
            ))
        );
    }

    #[test]
    fn sequence_mismatch_closes_pending_request() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        gate.request_tick_at(epoch(), 0, now).unwrap();
        assert_eq!(
            gate.grant_at(epoch(), 2, now, Vec::new()),
            Err(TickCoordinatorError::Fault(TickGateFault::SequenceMismatch))
        );
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn duplicate_or_missing_acknowledgement_closes_admission() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        assert_eq!(
            gate.acknowledge(epoch(), 1, 1),
            Err(TickCoordinatorError::Fault(TickGateFault::MissingPermit))
        );

        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 5, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence(), 6).unwrap();
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence(), 6),
            Err(TickCoordinatorError::Fault(TickGateFault::MissingPermit))
        );
    }

    #[test]
    fn wrong_tick_counter_closes_admission() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 5, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap()
            .try_begin_tick());
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence(), 7),
            Err(TickCoordinatorError::Fault(
                TickGateFault::TickCounterDidNotAdvanceOnce
            ))
        );
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn oversized_input_is_rejected_before_a_permit_is_published() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        assert_eq!(
            gate.grant_at(
                epoch(),
                request.sequence(),
                now,
                vec![0; MAX_TICK_INPUT_BYTES + 1]
            ),
            Err(TickCoordinatorError::Fault(
                TickGateFault::InputBatchTooLarge
            ))
        );
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn maximum_sized_input_batch_is_accepted() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        let permit = gate
            .grant_at(
                epoch(),
                request.sequence(),
                now,
                vec![0; MAX_TICK_INPUT_BYTES],
            )
            .unwrap();
        assert_eq!(permit.input_batch().len(), MAX_TICK_INPUT_BYTES);
    }

    #[test]
    fn nil_epoch_is_rejected_without_panicking() {
        assert_eq!(
            TickPermitCoordinator::with_epoch(Uuid::nil()).err(),
            Some(TickCoordinatorError::Fault(TickGateFault::InvalidEpoch))
        );
    }

    #[test]
    fn sequence_exhaustion_closes_before_sequence_reuse() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        gate.next_sequence = Some(u64::MAX);
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence(), 1).unwrap();
        assert_eq!(gate.next_sequence, None);
        assert_eq!(
            gate.request_tick_at(epoch(), 1, now),
            Err(TickCoordinatorError::Fault(
                TickGateFault::SequenceExhausted
            ))
        );
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn minecraft_tick_counter_wraps_without_reusing_tick_sequence() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), u32::MAX, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence(), now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence(), 0).unwrap();
        assert_eq!(gate.last_acknowledged_tick_counter, Some(0));
        assert_eq!(gate.next_sequence, Some(2));
        let next = gate.request_tick_at(epoch(), 0, now).unwrap();
        assert_eq!(next.sequence(), 2);
    }

    #[test]
    fn close_invalidates_epoch_and_discards_request() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        gate.close();
        assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        assert_eq!(gate.epoch(), None);
        assert_eq!(
            gate.grant_at(epoch(), request.sequence(), start(), Vec::new()),
            Err(TickCoordinatorError::AdmissionClosed)
        );
    }
}
