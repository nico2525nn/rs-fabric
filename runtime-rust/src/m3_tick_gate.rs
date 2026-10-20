use std::sync::{Condvar, Mutex, MutexGuard};

use crate::{
    tick_authority::{
        block_marker_batch_for_tick_gate, TickCoordinatorError, TickGateFault, TickPermit,
        TickPermitCoordinator, TickRequest,
    },
    world_authority::WorldAuthorityLease,
};

pub const M3_TICK_GATE_PROTOCOL_VERSION: u32 = 763;

struct GateState<'world> {
    coordinator: TickPermitCoordinator<'world>,
    pending_request: Option<TickRequest>,
    response: Option<Option<u64>>,
    permit: Option<TickPermit<'world>>,
    tick_started: bool,
    transaction_taken: bool,
    acknowledged_ticks: u64,
}

/// Cross-thread mailbox for the opt-in M3 transaction fixture.
///
/// The Minecraft server thread is the only source of tick requests. The Rust
/// process thread grants one bounded versioned block-marker transaction, which
/// the live Java world applies on its owner thread before the real
/// `MinecraftServer.tick` body. The Java thread must acknowledge that exact
/// sequence after the tick returns. This mailbox does not own a clock or world
/// state and remains an opt-in fixture, not a production Hybrid runtime.
pub struct M3TickGate<'world> {
    state: Mutex<GateState<'world>>,
    wake: Condvar,
}

impl<'world> M3TickGate<'world> {
    pub fn new(world_authority: &'world WorldAuthorityLease) -> Result<Self, TickCoordinatorError> {
        Ok(Self {
            state: Mutex::new(GateState {
                coordinator: TickPermitCoordinator::new(
                    world_authority,
                    M3_TICK_GATE_PROTOCOL_VERSION,
                )?,
                pending_request: None,
                response: None,
                permit: None,
                tick_started: false,
                transaction_taken: false,
                acknowledged_ticks: 0,
            }),
            wake: Condvar::new(),
        })
    }

    /// Called synchronously from `MinecraftServer.tick` at Mixin HEAD.
    /// Returns `None` when the Rust grant misses the coordinator's fixed
    /// monotonic deadline or admission has been closed.
    pub fn request_and_wait(&self, tick_counter_before: u32) -> Option<u64> {
        let mut state = lock_state(&self.state);
        let epoch = state.coordinator.epoch()?;
        let request = match state.coordinator.request_tick(epoch, tick_counter_before) {
            Ok(request) => request,
            Err(_) => return None,
        };
        state.pending_request = Some(request);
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
                return None;
            }
        }
    }

    /// Services one real Minecraft request. The bounded fixture transaction is
    /// framed and validated against the request identity before it reaches the
    /// coordinator.
    pub fn service_pending_request(&self) -> Result<bool, TickGateFault> {
        let mut state = lock_state(&self.state);
        let Some(request) = state.pending_request else {
            return Ok(false);
        };
        if state.response.is_some() {
            return Ok(false);
        }
        let batch = match block_marker_batch_for_tick_gate(request) {
            Ok(batch) => batch,
            Err(fault) => {
                state.pending_request = None;
                state.response = Some(None);
                self.wake.notify_all();
                return Err(fault);
            }
        };
        let permit = match state.coordinator.grant(batch) {
            Ok(permit) => permit,
            Err(error) => {
                state.pending_request = None;
                state.response = Some(None);
                self.wake.notify_all();
                return Err(coordinator_fault(error));
            }
        };
        let sequence = permit.sequence();
        state.permit = Some(permit);
        state.tick_started = false;
        state.transaction_taken = false;
        state.pending_request = None;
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

    /// Acknowledges a completed Java tick and releases its single-use permit.
    pub fn acknowledge_tick(&self, sequence: u64, tick_counter_after: u32) -> bool {
        let mut state = lock_state(&self.state);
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
        let epoch = permit.epoch();
        if state
            .coordinator
            .acknowledge(epoch, sequence, tick_counter_after)
            .is_err()
        {
            state.permit = None;
            return false;
        }
        state.permit = None;
        state.tick_started = false;
        state.transaction_taken = false;
        state.acknowledged_ticks = state.acknowledged_ticks.saturating_add(1);
        true
    }

    /// Closes admission when the captured Minecraft server finishes stopping.
    /// A clean stop preserves an empty failure state; an unacknowledged request
    /// or permit closes with `Cancelled` and wakes the Java waiter.
    pub fn close_after_server_stop(&self) -> bool {
        let mut state = lock_state(&self.state);
        let clean = state.coordinator.close_cleanly();
        if !clean {
            state.pending_request = None;
            state.response = Some(None);
            state.permit = None;
            state.tick_started = false;
            state.transaction_taken = false;
            self.wake.notify_all();
        }
        clean
    }

    pub fn acknowledged_ticks(&self) -> u64 {
        lock_state(&self.state).acknowledged_ticks
    }

    pub fn failure(&self) -> Option<TickGateFault> {
        lock_state(&self.state).coordinator.failure()
    }

    pub fn has_pending_request(&self) -> bool {
        lock_state(&self.state).pending_request.is_some()
    }
}

fn coordinator_fault(error: TickCoordinatorError) -> TickGateFault {
    match error {
        TickCoordinatorError::Fault(fault) => fault,
        TickCoordinatorError::AdmissionClosed => TickGateFault::Cancelled,
    }
}

fn lock_state<'state, 'world>(
    state: &'state Mutex<GateState<'world>>,
) -> MutexGuard<'state, GateState<'world>> {
    state
        .lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

#[cfg(test)]
mod tests {
    use std::{fs, sync::Arc, thread, time::Duration};

    use uuid::Uuid;

    use crate::{
        tick_authority::TickGateFault,
        world_authority::{prepare_world_root, WorldAuthorityLease},
    };

    use super::M3TickGate;

    #[test]
    fn java_request_waits_for_one_rust_grant_and_matching_acknowledgement() {
        let directory = std::env::temp_dir().join(format!(
            "rs-fabric-m3-tick-gate-test-{}-{}",
            std::process::id(),
            Uuid::new_v4()
        ));
        fs::create_dir(&directory).unwrap();
        let prepared = prepare_world_root(&directory, "m3-tick-gate").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());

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
            assert!(transaction.starts_with("RSFT|2|763|"));
            assert!(transaction
                .ends_with("|1|SET_BLOCK|minecraft:overworld|0|80|0|minecraft:gold_block"));
            assert!(gate.take_started_transaction(sequence).is_none());
            assert!(gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.acknowledged_ticks(), 1);
            assert_eq!(gate.failure(), None);
            assert!(gate.close_after_server_stop());
            assert_eq!(gate.failure(), None);
        });
        drop(gate);
        drop(authority);
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn tick_cannot_be_acknowledged_until_its_transaction_is_taken_once() {
        let directory = std::env::temp_dir().join(format!(
            "rs-fabric-m3-tick-gate-transaction-test-{}-{}",
            std::process::id(),
            Uuid::new_v4()
        ));
        fs::create_dir(&directory).unwrap();
        let prepared = prepare_world_root(&directory, "m3-tick-gate-transaction").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());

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
            assert!(!gate.acknowledge_tick(sequence, 1));
            assert_eq!(gate.acknowledged_ticks(), 0);
            assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        });

        drop(gate);
        drop(authority);
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn server_stop_closes_an_idle_gate_without_recording_a_failure() {
        let directory = std::env::temp_dir().join(format!(
            "rs-fabric-m3-tick-gate-stop-test-{}-{}",
            std::process::id(),
            Uuid::new_v4()
        ));
        fs::create_dir(&directory).unwrap();
        let prepared = prepare_world_root(&directory, "m3-tick-gate-stop").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = M3TickGate::new(&authority).unwrap();

        assert!(gate.close_after_server_stop());
        assert_eq!(gate.failure(), None);
        assert_eq!(gate.request_and_wait(0), None);

        drop(gate);
        drop(authority);
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn server_stop_cancels_and_wakes_an_unanswered_java_request() {
        let directory = std::env::temp_dir().join(format!(
            "rs-fabric-m3-tick-gate-cancel-test-{}-{}",
            std::process::id(),
            Uuid::new_v4()
        ));
        fs::create_dir(&directory).unwrap();
        let prepared = prepare_world_root(&directory, "m3-tick-gate-cancel").unwrap();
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
            assert!(!gate.close_after_server_stop());
            assert_eq!(waiter.join().unwrap(), None);
            assert_eq!(gate.failure(), Some(TickGateFault::Cancelled));
        });

        drop(gate);
        drop(authority);
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn server_stop_cancels_a_started_tick_that_was_never_acknowledged() {
        let directory = std::env::temp_dir().join(format!(
            "rs-fabric-m3-tick-gate-started-stop-test-{}-{}",
            std::process::id(),
            Uuid::new_v4()
        ));
        fs::create_dir(&directory).unwrap();
        let prepared = prepare_world_root(&directory, "m3-tick-gate-started-stop").unwrap();
        let authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let gate = Arc::new(M3TickGate::new(&authority).unwrap());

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
        fs::remove_dir_all(directory).unwrap();
    }
}
