use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use uuid::Uuid;

/// A Rust grant must arrive strictly before this monotonic deadline.
pub const TICK_PERMIT_DEADLINE: Duration = Duration::from_secs(2);

/// The transaction contract reserves at most 1 MiB for one tick's inputs.
pub const MAX_TICK_INPUT_BYTES: usize = 1024 * 1024;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum TickGateFault {
    Cancelled,
    InvalidEpoch,
    StaleEpoch,
    ConcurrentRequest,
    TickCounterMismatch,
    SequenceExhausted,
    SequenceMismatch,
    MissingPendingRequest,
    PermitDeadlineExpired,
    InputBatchTooLarge,
    MissingPermit,
    TickCounterDidNotAdvanceOnce,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum TickCoordinatorError {
    AdmissionClosed,
    Fault(TickGateFault),
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct TickRequest {
    pub epoch: Uuid,
    pub sequence: u64,
    pub tick_counter_before: u64,
    pub deadline: Instant,
}

/// A protocol-validated immutable tick input batch.
///
/// The fields and constructor stay private so callers cannot admit raw wire
/// bytes as validated input. The protocol validator will be the only
/// production constructor when the cross-language transaction path is wired.
#[derive(Debug, Eq, PartialEq)]
pub struct ValidatedTickInputBatch {
    bytes: Box<[u8]>,
}

impl ValidatedTickInputBatch {
    pub fn as_bytes(&self) -> &[u8] {
        &self.bytes
    }

    #[cfg(test)]
    fn for_test(bytes: Vec<u8>) -> Self {
        Self {
            bytes: bytes.into_boxed_slice(),
        }
    }
}

/// One immutable input batch granted for exactly one Java lifecycle tick.
#[derive(Debug)]
pub struct TickPermit {
    epoch: Uuid,
    sequence: u64,
    tick_counter_before: u64,
    input_batch: Box<[u8]>,
    lifecycle: Arc<Mutex<PermitLifecycle>>,
}

impl PartialEq for TickPermit {
    fn eq(&self, other: &Self) -> bool {
        self.epoch == other.epoch
            && self.sequence == other.sequence
            && self.tick_counter_before == other.tick_counter_before
            && self.input_batch == other.input_batch
    }
}

impl Eq for TickPermit {}

impl TickPermit {
    pub fn epoch(&self) -> Uuid {
        self.epoch
    }

    pub fn sequence(&self) -> u64 {
        self.sequence
    }

    pub fn tick_counter_before(&self) -> u64 {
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
        if active.epoch != self.epoch
            || active.sequence != self.sequence
            || active.phase != PermitPhase::Granted
        {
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
    epoch: Uuid,
    sequence: u64,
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
    epoch: Uuid,
    sequence: u64,
    tick_counter_before: u64,
}

/// Serializes Rust-issued tick permits against the one Java server tick loop.
///
/// This state machine does not run a clock. The Java server requests a permit
/// at its real tick entry; Rust grants at most one permit and cannot issue the
/// next sequence until the matching Java tick counter acknowledgement arrives.
#[derive(Debug)]
pub struct TickPermitCoordinator {
    epoch: Option<Uuid>,
    next_sequence: Option<u64>,
    last_acknowledged_tick_counter: Option<u64>,
    pending_request: Option<TickRequest>,
    in_flight: Option<InFlightTick>,
    lifecycle: Arc<Mutex<PermitLifecycle>>,
    failure: Option<TickGateFault>,
}

impl Default for TickPermitCoordinator {
    fn default() -> Self {
        Self::new()
    }
}

impl Drop for TickPermitCoordinator {
    fn drop(&mut self) {
        self.close_with(TickGateFault::Cancelled);
    }
}

impl TickPermitCoordinator {
    pub fn new() -> Self {
        Self {
            epoch: Some(Uuid::new_v4()),
            next_sequence: Some(1),
            last_acknowledged_tick_counter: None,
            pending_request: None,
            in_flight: None,
            lifecycle: Arc::new(Mutex::new(PermitLifecycle::default())),
            failure: None,
        }
    }

    #[cfg(test)]
    fn from_epoch(epoch: Uuid) -> Result<Self, TickCoordinatorError> {
        if epoch.is_nil() {
            return Err(TickCoordinatorError::Fault(TickGateFault::InvalidEpoch));
        }
        Ok(Self {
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
    fn with_epoch(epoch: Uuid) -> Result<Self, TickCoordinatorError> {
        Self::from_epoch(epoch)
    }

    pub fn epoch(&self) -> Option<Uuid> {
        self.epoch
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
        tick_counter_before: u64,
    ) -> Result<TickRequest, TickCoordinatorError> {
        self.request_tick_with_clock(epoch, tick_counter_before, Instant::now)
    }

    #[cfg(test)]
    fn request_tick_at(
        &mut self,
        epoch: Uuid,
        tick_counter_before: u64,
        now: Instant,
    ) -> Result<TickRequest, TickCoordinatorError> {
        self.request_tick_with_clock(epoch, tick_counter_before, || now)
    }

    fn request_tick_with_clock(
        &mut self,
        epoch: Uuid,
        tick_counter_before: u64,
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
        let request = TickRequest {
            epoch,
            sequence,
            tick_counter_before,
            deadline,
        };
        self.pending_request = Some(request);
        Ok(request)
    }

    pub fn grant(
        &mut self,
        epoch: Uuid,
        sequence: u64,
        input_batch: ValidatedTickInputBatch,
    ) -> Result<TickPermit, TickCoordinatorError> {
        self.grant_with_clock(epoch, sequence, input_batch, Instant::now)
    }

    #[cfg(test)]
    fn grant_at(
        &mut self,
        epoch: Uuid,
        sequence: u64,
        now: Instant,
        input_batch: Vec<u8>,
    ) -> Result<TickPermit, TickCoordinatorError> {
        self.grant_with_clock(
            epoch,
            sequence,
            ValidatedTickInputBatch::for_test(input_batch),
            || now,
        )
    }

    fn grant_with_clock(
        &mut self,
        epoch: Uuid,
        sequence: u64,
        input_batch: ValidatedTickInputBatch,
        now: impl FnOnce() -> Instant,
    ) -> Result<TickPermit, TickCoordinatorError> {
        self.require_admission()?;
        if self.epoch != Some(epoch) {
            return self.reject(TickGateFault::StaleEpoch);
        }
        let Some(request) = self.pending_request else {
            return self.reject(TickGateFault::MissingPendingRequest);
        };
        if request.epoch != epoch || request.sequence != sequence {
            return self.reject(TickGateFault::SequenceMismatch);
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
                    epoch,
                    sequence,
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
            epoch,
            sequence,
            tick_counter_before: request.tick_counter_before,
        });
        Ok(TickPermit {
            epoch,
            sequence,
            tick_counter_before: request.tick_counter_before,
            input_batch: input_batch.bytes,
            lifecycle: Arc::clone(&self.lifecycle),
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
        tick_counter_after: u64,
    ) -> Result<(), TickCoordinatorError> {
        let Some(in_flight) = self.in_flight else {
            self.require_admission()?;
            return self.reject(TickGateFault::MissingPermit);
        };
        if in_flight.epoch != epoch {
            return self.reject(TickGateFault::StaleEpoch);
        }
        if in_flight.sequence != sequence {
            return self.reject(TickGateFault::SequenceMismatch);
        }
        if lock_lifecycle(&self.lifecycle).active
            != Some(ActivePermit {
                epoch,
                sequence,
                phase: PermitPhase::Started,
            })
        {
            return self.reject(TickGateFault::MissingPermit);
        }
        let Some(expected_tick_counter) = in_flight.tick_counter_before.checked_add(1) else {
            return self.reject(TickGateFault::TickCounterDidNotAdvanceOnce);
        };
        if tick_counter_after != expected_tick_counter {
            return self.reject(TickGateFault::TickCounterDidNotAdvanceOnce);
        }

        let active_permit_changed = {
            let mut lifecycle = lock_lifecycle(&self.lifecycle);
            if lifecycle.active
                != Some(ActivePermit {
                    epoch,
                    sequence,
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

    use super::{
        TickCoordinatorError, TickGateFault, TickPermitCoordinator, ValidatedTickInputBatch,
        MAX_TICK_INPUT_BYTES, TICK_PERMIT_DEADLINE,
    };

    fn epoch() -> Uuid {
        Uuid::from_u128(0x3ac9_5ed2_5598_4d72_80e7_47fe_47d1_0001)
    }

    fn start() -> Instant {
        Instant::now()
    }

    #[test]
    fn one_rust_permit_matches_one_java_tick_before_next_sequence() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 90, now).unwrap();
        assert_eq!(request.sequence, 1);

        let permit = gate
            .grant_at(
                epoch(),
                request.sequence,
                now + Duration::from_millis(1),
                vec![1, 2, 3],
            )
            .unwrap();
        assert_eq!(permit.sequence, 1);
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
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence, 91).unwrap();

        let next = gate
            .request_tick_at(epoch(), 91, now + Duration::from_millis(50))
            .unwrap();
        assert_eq!(next.sequence, 2);
        assert!(gate
            .grant_at(
                epoch(),
                next.sequence,
                now + Duration::from_millis(50),
                Vec::new(),
            )
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), next.sequence, 92).unwrap();
    }

    #[test]
    fn permit_published_strictly_before_deadline_is_accepted() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        let permit = gate
            .grant_at(
                epoch(),
                request.sequence,
                request.deadline - Duration::from_nanos(1),
                Vec::new(),
            )
            .unwrap();
        assert_eq!(permit.sequence, 1);
        assert!(gate.is_admitted());
    }

    #[test]
    fn permit_at_exact_deadline_is_rejected_and_invalidates_epoch() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 0, now).unwrap();
        assert_eq!(request.deadline, now + TICK_PERMIT_DEADLINE);
        assert_eq!(
            gate.grant_at(epoch(), request.sequence, request.deadline, Vec::new()),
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
                request.sequence,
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
            gate.grant(
                epoch(),
                request.sequence,
                ValidatedTickInputBatch::for_test(Vec::new()),
            ),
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
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap();

        assert_eq!(
            gate.acknowledge(epoch(), request.sequence, 11),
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
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap();

        gate.close();

        assert!(!permit.try_begin_tick());
        assert_eq!(gate.in_flight, None);
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence, 11),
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
                .grant_at(epoch(), request.sequence, now, Vec::new())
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
            .grant_at(epoch(), first_request.sequence, now, Vec::new())
            .unwrap();
        assert!(first.try_begin_tick());
        assert!(!first.try_begin_tick());
        gate.acknowledge(epoch(), first_request.sequence, 11)
            .unwrap();

        let next = gate.request_tick_at(epoch(), 11, now).unwrap();
        let second = gate
            .grant_at(epoch(), next.sequence, now, Vec::new())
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
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap();
        assert!(permit.try_begin_tick());

        gate.close();

        assert!(!permit.try_begin_tick());
        gate.acknowledge(epoch(), request.sequence, 11).unwrap();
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
                    gate.grant(
                        epoch(),
                        request.sequence,
                        ValidatedTickInputBatch::for_test(Vec::new()),
                    )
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
            gate.grant_at(epoch(), request.sequence, request.deadline, Vec::new()),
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
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence, 6).unwrap();
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence, 6),
            Err(TickCoordinatorError::Fault(TickGateFault::MissingPermit))
        );
    }

    #[test]
    fn wrong_tick_counter_closes_admission() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), 5, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap()
            .try_begin_tick());
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence, 7),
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
                request.sequence,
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
                request.sequence,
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
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap()
            .try_begin_tick());
        gate.acknowledge(epoch(), request.sequence, 1).unwrap();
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
    fn tick_counter_overflow_closes_without_wrapping() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick_at(epoch(), u64::MAX, now).unwrap();
        assert!(gate
            .grant_at(epoch(), request.sequence, now, Vec::new())
            .unwrap()
            .try_begin_tick());
        assert_eq!(
            gate.acknowledge(epoch(), request.sequence, 0),
            Err(TickCoordinatorError::Fault(
                TickGateFault::TickCounterDidNotAdvanceOnce
            ))
        );
        assert_eq!(gate.epoch(), None);
    }

    #[test]
    fn close_invalidates_epoch_and_discards_request() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick_at(epoch(), 0, start()).unwrap();
        gate.close();
        assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        assert_eq!(gate.epoch(), None);
        assert_eq!(
            gate.grant_at(epoch(), request.sequence, start(), Vec::new()),
            Err(TickCoordinatorError::AdmissionClosed)
        );
    }
}
