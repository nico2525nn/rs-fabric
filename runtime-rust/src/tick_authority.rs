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

/// One immutable input batch granted for exactly one Java lifecycle tick.
#[derive(Debug, Eq, PartialEq)]
pub struct TickPermit {
    pub epoch: Uuid,
    pub sequence: u64,
    pub tick_counter_before: u64,
    input_batch: Box<[u8]>,
}

impl TickPermit {
    pub fn input_batch(&self) -> &[u8] {
        &self.input_batch
    }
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
    failure: Option<TickGateFault>,
}

impl Default for TickPermitCoordinator {
    fn default() -> Self {
        Self::new()
    }
}

impl TickPermitCoordinator {
    pub fn new() -> Self {
        Self::with_epoch(Uuid::new_v4())
            .unwrap_or_else(|_| unreachable!("version-4 UUID cannot be nil"))
    }

    pub fn with_epoch(epoch: Uuid) -> Result<Self, TickCoordinatorError> {
        if epoch.is_nil() {
            return Err(TickCoordinatorError::Fault(TickGateFault::InvalidEpoch));
        }
        Ok(Self {
            epoch: Some(epoch),
            next_sequence: Some(1),
            last_acknowledged_tick_counter: None,
            pending_request: None,
            in_flight: None,
            failure: None,
        })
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
        now: Instant,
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
        now: Instant,
        input_batch: Vec<u8>,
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
        if now >= request.deadline {
            return self.reject(TickGateFault::PermitDeadlineExpired);
        }
        if input_batch.len() > MAX_TICK_INPUT_BYTES {
            return self.reject(TickGateFault::InputBatchTooLarge);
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
            input_batch: input_batch.into_boxed_slice(),
        })
    }

    /// Closes admission when the Java waiter reaches the deadline without a grant.
    /// The boundary is intentionally inclusive: `now == deadline` is expired.
    pub fn expire_pending_at(&mut self, now: Instant) -> bool {
        if self
            .pending_request
            .is_some_and(|request| now >= request.deadline)
        {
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
        self.require_admission()?;
        if self.epoch != Some(epoch) {
            return self.reject(TickGateFault::StaleEpoch);
        }
        let Some(in_flight) = self.in_flight else {
            return self.reject(TickGateFault::MissingPermit);
        };
        if in_flight.epoch != epoch || in_flight.sequence != sequence {
            return self.reject(TickGateFault::SequenceMismatch);
        }
        let Some(expected_tick_counter) = in_flight.tick_counter_before.checked_add(1) else {
            return self.reject(TickGateFault::TickCounterDidNotAdvanceOnce);
        };
        if tick_counter_after != expected_tick_counter {
            return self.reject(TickGateFault::TickCounterDidNotAdvanceOnce);
        }

        self.in_flight = None;
        self.last_acknowledged_tick_counter = Some(tick_counter_after);
        self.next_sequence = sequence.checked_add(1);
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
        if self.epoch.is_some() {
            self.epoch = None;
            self.pending_request = None;
            self.in_flight = None;
            self.failure = Some(fault);
        }
    }
}

#[cfg(test)]
mod tests {
    use std::time::{Duration, Instant};

    use uuid::Uuid;

    use super::{
        TickCoordinatorError, TickGateFault, TickPermitCoordinator, MAX_TICK_INPUT_BYTES,
        TICK_PERMIT_DEADLINE,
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
        let request = gate.request_tick(epoch(), 90, now).unwrap();
        assert_eq!(request.sequence, 1);

        let permit = gate
            .grant(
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
            gate.request_tick(epoch(), 90, now + Duration::from_millis(2)),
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
        let request = gate.request_tick(epoch(), 90, now).unwrap();
        gate.grant(epoch(), request.sequence, now, Vec::new())
            .unwrap();
        gate.acknowledge(epoch(), request.sequence, 91).unwrap();

        let next = gate
            .request_tick(epoch(), 91, now + Duration::from_millis(50))
            .unwrap();
        assert_eq!(next.sequence, 2);
        gate.grant(
            epoch(),
            next.sequence,
            now + Duration::from_millis(50),
            Vec::new(),
        )
        .unwrap();
        gate.acknowledge(epoch(), next.sequence, 92).unwrap();
    }

    #[test]
    fn permit_published_strictly_before_deadline_is_accepted() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        let request = gate.request_tick(epoch(), 0, now).unwrap();
        let permit = gate
            .grant(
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
        let request = gate.request_tick(epoch(), 0, now).unwrap();
        assert_eq!(request.deadline, now + TICK_PERMIT_DEADLINE);
        assert_eq!(
            gate.grant(epoch(), request.sequence, request.deadline, Vec::new()),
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
        let request = gate.request_tick(epoch(), 0, start()).unwrap();
        assert_eq!(
            gate.grant(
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
    fn waiting_java_tick_expires_at_the_inclusive_deadline() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let request = gate.request_tick(epoch(), 0, start()).unwrap();
        assert!(!gate.expire_pending_at(request.deadline - Duration::from_nanos(1)));
        assert!(gate.expire_pending_at(request.deadline));
        assert_eq!(gate.failure(), Some(TickGateFault::PermitDeadlineExpired));
        assert_eq!(
            gate.grant(epoch(), request.sequence, request.deadline, Vec::new()),
            Err(TickCoordinatorError::AdmissionClosed)
        );
    }

    #[test]
    fn duplicate_request_closes_admission_before_a_second_permit() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        gate.request_tick(epoch(), 0, now).unwrap();
        assert_eq!(
            gate.request_tick(epoch(), 0, now),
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
            gate.request_tick(stale, 0, start()),
            Err(TickCoordinatorError::Fault(TickGateFault::StaleEpoch))
        );
        assert_eq!(gate.failure(), Some(TickGateFault::StaleEpoch));
    }

    #[test]
    fn sequence_mismatch_closes_pending_request() {
        let mut gate = TickPermitCoordinator::with_epoch(epoch()).unwrap();
        let now = start();
        gate.request_tick(epoch(), 0, now).unwrap();
        assert_eq!(
            gate.grant(epoch(), 2, now, Vec::new()),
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
        let request = gate.request_tick(epoch(), 5, now).unwrap();
        gate.grant(epoch(), request.sequence, now, Vec::new())
            .unwrap();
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
        let request = gate.request_tick(epoch(), 5, now).unwrap();
        gate.grant(epoch(), request.sequence, now, Vec::new())
            .unwrap();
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
        let request = gate.request_tick(epoch(), 0, now).unwrap();
        assert_eq!(
            gate.grant(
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
        let request = gate.request_tick(epoch(), 0, now).unwrap();
        let permit = gate
            .grant(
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
        let request = gate.request_tick(epoch(), 0, now).unwrap();
        gate.grant(epoch(), request.sequence, now, Vec::new())
            .unwrap();
        gate.acknowledge(epoch(), request.sequence, 1).unwrap();
        assert_eq!(gate.next_sequence, None);
        assert_eq!(
            gate.request_tick(epoch(), 1, now),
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
        let request = gate.request_tick(epoch(), u64::MAX, now).unwrap();
        gate.grant(epoch(), request.sequence, now, Vec::new())
            .unwrap();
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
        let request = gate.request_tick(epoch(), 0, start()).unwrap();
        gate.close();
        assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        assert_eq!(gate.epoch(), None);
        assert_eq!(
            gate.grant(epoch(), request.sequence, start(), Vec::new()),
            Err(TickCoordinatorError::AdmissionClosed)
        );
    }
}
