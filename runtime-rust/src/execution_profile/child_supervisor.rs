use super::{
    drain_child_authority_readiness, drain_child_output, try_write_stderr_line, ChildOutputChunk,
    ChildOutputStream,
};
use crate::world_authority::WorldAuthorityLease;

use std::{
    fs::File,
    io::Read,
    process::{Child, ExitStatus},
    sync::{
        atomic::{AtomicBool, AtomicUsize, Ordering},
        mpsc, Arc,
    },
    thread,
    time::{Duration, Instant},
};

pub(super) static SUPERVISOR_SHUTDOWN_SIGNALS: AtomicUsize = AtomicUsize::new(0);
pub(super) static SUPERVISOR_THREAD_DUMP_SIGNALS: AtomicUsize = AtomicUsize::new(0);
#[cfg(feature = "jvm-callback")]
pub(super) static SUPERVISOR_M3_DEADLINE_SIGNALS: AtomicUsize = AtomicUsize::new(0);

pub(super) unsafe extern "C" fn record_supervisor_shutdown_signal(_: libc::c_int) {
    let _ =
        SUPERVISOR_SHUTDOWN_SIGNALS.fetch_update(Ordering::SeqCst, Ordering::SeqCst, |signals| {
            Some(signals.saturating_add(1))
        });
}

pub(super) unsafe extern "C" fn record_supervisor_thread_dump_signal(_: libc::c_int) {
    let _ = SUPERVISOR_THREAD_DUMP_SIGNALS.fetch_update(
        Ordering::SeqCst,
        Ordering::SeqCst,
        |signals| Some(signals.saturating_add(1)),
    );
}

#[cfg(feature = "jvm-callback")]
pub(super) unsafe extern "C" fn record_supervisor_m3_deadline_signal(_: libc::c_int) {
    let _ = SUPERVISOR_M3_DEADLINE_SIGNALS.fetch_update(
        Ordering::SeqCst,
        Ordering::SeqCst,
        |signals| Some(signals.saturating_add(1)),
    );
}

pub(super) struct SupervisorSignalGuard {
    previous_interrupt: libc::sigaction,
    previous_terminate: libc::sigaction,
}

impl SupervisorSignalGuard {
    pub(super) fn install() -> Result<Self, String> {
        SUPERVISOR_SHUTDOWN_SIGNALS.store(0, Ordering::SeqCst);
        // SAFETY: zero is a valid initial sigaction value; the handler and
        // empty mask are filled before installing it.
        let mut action: libc::sigaction = unsafe { std::mem::zeroed() };
        action.sa_sigaction = record_supervisor_shutdown_signal as *const () as usize;
        action.sa_flags = libc::SA_RESTART;
        // SAFETY: action is initialized and owned by this function.
        if unsafe { libc::sigemptyset(&mut action.sa_mask) } == -1 {
            return Err(format!(
                "cannot initialize supervisor shutdown signal mask: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: these outputs are initialized by sigaction.
        let mut previous_interrupt: libc::sigaction = unsafe { std::mem::zeroed() };
        let mut previous_terminate: libc::sigaction = unsafe { std::mem::zeroed() };
        if unsafe { libc::sigaction(libc::SIGINT, &action, &mut previous_interrupt) } == -1 {
            return Err(format!(
                "cannot install supervisor SIGINT handler: {}",
                std::io::Error::last_os_error()
            ));
        }
        if unsafe { libc::sigaction(libc::SIGTERM, &action, &mut previous_terminate) } == -1 {
            let error = std::io::Error::last_os_error();
            // SAFETY: restore the SIGINT handler installed above.
            unsafe {
                libc::sigaction(libc::SIGINT, &previous_interrupt, std::ptr::null_mut());
            }
            return Err(format!(
                "cannot install supervisor SIGTERM handler: {error}"
            ));
        }
        Ok(Self {
            previous_interrupt,
            previous_terminate,
        })
    }
}

impl Drop for SupervisorSignalGuard {
    fn drop(&mut self) {
        // SAFETY: these are the original handlers returned by sigaction.
        unsafe {
            libc::sigaction(
                libc::SIGTERM,
                &self.previous_terminate,
                std::ptr::null_mut(),
            );
            libc::sigaction(libc::SIGINT, &self.previous_interrupt, std::ptr::null_mut());
        }
        SUPERVISOR_SHUTDOWN_SIGNALS.store(0, Ordering::SeqCst);
    }
}

#[cfg(feature = "jvm-callback")]
pub(super) struct M3DeadlineSignalGuard {
    previous_m3_deadline: libc::sigaction,
}

#[cfg(feature = "jvm-callback")]
impl M3DeadlineSignalGuard {
    pub(super) fn install() -> Result<Self, String> {
        SUPERVISOR_M3_DEADLINE_SIGNALS.store(0, Ordering::SeqCst);
        // SAFETY: zero is a valid initial sigaction value; all fields are
        // initialized before the handler is installed.
        let mut action: libc::sigaction = unsafe { std::mem::zeroed() };
        action.sa_sigaction = record_supervisor_m3_deadline_signal as *const () as usize;
        action.sa_flags = libc::SA_RESTART;
        // SAFETY: action is initialized and owned by this function.
        if unsafe { libc::sigemptyset(&mut action.sa_mask) } == -1 {
            return Err(format!(
                "cannot initialize supervisor M3 deadline signal mask: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: this output is initialized by sigaction.
        let mut previous_m3_deadline: libc::sigaction = unsafe { std::mem::zeroed() };
        if unsafe { libc::sigaction(libc::SIGUSR1, &action, &mut previous_m3_deadline) } == -1 {
            return Err(format!(
                "cannot install supervisor M3 deadline handler: {}",
                std::io::Error::last_os_error()
            ));
        }
        Ok(Self {
            previous_m3_deadline,
        })
    }
}

#[cfg(feature = "jvm-callback")]
impl Drop for M3DeadlineSignalGuard {
    fn drop(&mut self) {
        // SAFETY: this is the original handler returned by sigaction.
        unsafe {
            libc::sigaction(
                libc::SIGUSR1,
                &self.previous_m3_deadline,
                std::ptr::null_mut(),
            );
        }
        SUPERVISOR_M3_DEADLINE_SIGNALS.store(0, Ordering::SeqCst);
    }
}

pub(super) struct SupervisorThreadDumpSignalGuard {
    previous_quit: libc::sigaction,
}

impl SupervisorThreadDumpSignalGuard {
    pub(super) fn install() -> Result<Self, String> {
        SUPERVISOR_THREAD_DUMP_SIGNALS.store(0, Ordering::SeqCst);
        // SAFETY: zero is a valid initial sigaction value; the handler and
        // empty mask are filled before installing it.
        let mut action: libc::sigaction = unsafe { std::mem::zeroed() };
        action.sa_sigaction = record_supervisor_thread_dump_signal as *const () as usize;
        action.sa_flags = libc::SA_RESTART;
        // SAFETY: action is initialized and owned by this function.
        if unsafe { libc::sigemptyset(&mut action.sa_mask) } == -1 {
            return Err(format!(
                "cannot initialize supervisor thread-dump signal mask: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: this output is initialized by sigaction.
        let mut previous_quit: libc::sigaction = unsafe { std::mem::zeroed() };
        if unsafe { libc::sigaction(libc::SIGQUIT, &action, &mut previous_quit) } == -1 {
            return Err(format!(
                "cannot install supervisor SIGQUIT handler: {}",
                std::io::Error::last_os_error()
            ));
        }
        Ok(Self { previous_quit })
    }
}

impl Drop for SupervisorThreadDumpSignalGuard {
    fn drop(&mut self) {
        // SAFETY: this is the original handler returned by sigaction.
        unsafe {
            libc::sigaction(libc::SIGQUIT, &self.previous_quit, std::ptr::null_mut());
        }
        SUPERVISOR_THREAD_DUMP_SIGNALS.store(0, Ordering::SeqCst);
    }
}

const UNWIND_OUTPUT_DRAIN_BATCH_LIMIT: usize = 32;
pub(super) const CHILD_GRACEFUL_STOP_TIMEOUT: Duration = Duration::from_secs(300);
#[cfg(feature = "jvm-callback")]
pub(super) const CHILD_FORCE_REAP_TIMEOUT: Duration = Duration::from_secs(2);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum ChildStopOutcome {
    AlreadyExited,
    Graceful,
    Forced,
}

#[cfg(feature = "jvm-callback")]
pub(super) enum BoundedForceStopOutcome {
    Reaped(ExitStatus),
    StillRunning { pid: u32 },
}

struct PendingChildReader<R> {
    input: Option<mpsc::SyncSender<R>>,
    worker: Option<thread::JoinHandle<()>>,
}

impl<R: Send + 'static> PendingChildReader<R> {
    fn spawn(name: &'static str, read: impl FnOnce(R) + Send + 'static) -> std::io::Result<Self> {
        let (input_sender, input_receiver) = mpsc::sync_channel(1);
        let (ready_sender, ready_receiver) = mpsc::sync_channel(0);
        let worker = thread::Builder::new().name(name.into()).spawn(move || {
            let _ = ready_sender.send(());
            if let Ok(input) = input_receiver.recv() {
                read(input);
            }
        })?;
        ready_receiver.recv().map_err(|_| {
            std::io::Error::other(format!("reader worker {name} exited before becoming ready"))
        })?;
        Ok(Self {
            input: Some(input_sender),
            worker: Some(worker),
        })
    }

    fn attach(&mut self, input: R) -> Result<thread::JoinHandle<()>, String> {
        let input_sender = self
            .input
            .take()
            .ok_or_else(|| "child reader input was already attached".to_string())?;
        input_sender
            .send(input)
            .map_err(|_| "child reader worker exited before receiving its pipe".to_string())?;
        self.worker
            .take()
            .ok_or_else(|| "child reader worker handle was already consumed".to_string())
    }

    fn detach(&mut self) {
        self.input.take();
        self.worker.take();
    }
}

impl<R> Drop for PendingChildReader<R> {
    fn drop(&mut self) {
        self.input.take();
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

struct PendingChildReaders {
    stdout: PendingChildReader<Box<dyn Read + Send>>,
    stderr: PendingChildReader<Box<dyn Read + Send>>,
    readiness: PendingChildReader<File>,
    readiness_input: Option<File>,
    readiness_running: Arc<AtomicBool>,
    detach_on_drop: bool,
}

pub(super) struct ActiveChildReaders {
    pub(super) stdout: thread::JoinHandle<()>,
    pub(super) stderr: thread::JoinHandle<()>,
    pub(super) readiness: thread::JoinHandle<()>,
    pub(super) readiness_running: Arc<AtomicBool>,
}

/// Owns the child and the exclusive world lease as one unwind boundary. If
/// supervision exits unexpectedly, stop the JVM through its normal save path,
/// reap it, and only then release world authority.
pub(super) struct ChildAuthorityGuard {
    child: Child,
    world_authority: Option<WorldAuthorityLease>,
    output_receiver: mpsc::Receiver<ChildOutputChunk>,
    reaped: bool,
    #[cfg(feature = "jvm-callback")]
    detached: bool,
    #[cfg(feature = "jvm-callback")]
    child_inherits_world_authority: bool,
    #[cfg(feature = "jvm-callback")]
    inherited_worker_graceful_timeout: Option<Duration>,
}

impl ChildAuthorityGuard {
    pub(super) fn new(
        child: Child,
        world_authority: WorldAuthorityLease,
        output_receiver: mpsc::Receiver<ChildOutputChunk>,
    ) -> Self {
        Self {
            child,
            world_authority: Some(world_authority),
            output_receiver,
            reaped: false,
            #[cfg(feature = "jvm-callback")]
            detached: false,
            #[cfg(feature = "jvm-callback")]
            child_inherits_world_authority: false,
            #[cfg(feature = "jvm-callback")]
            inherited_worker_graceful_timeout: None,
        }
    }

    /// Creates a guard for a worker started with the exact inherited world
    /// descriptor and a SIGKILL parent-death signal. This permits bounded
    /// supervisor exit while the worker is stuck in uninterruptible kernel
    /// I/O: the worker's descriptor continues holding the same flock after
    /// the supervisor exits.
    #[cfg(feature = "jvm-callback")]
    pub(super) fn new_with_inherited_world_authority_worker(
        child: Child,
        world_authority: WorldAuthorityLease,
        output_receiver: mpsc::Receiver<ChildOutputChunk>,
        graceful_timeout: Duration,
    ) -> Self {
        Self {
            child,
            world_authority: Some(world_authority),
            output_receiver,
            reaped: false,
            #[cfg(feature = "jvm-callback")]
            detached: false,
            child_inherits_world_authority: true,
            inherited_worker_graceful_timeout: Some(graceful_timeout),
        }
    }

    pub(super) fn id(&self) -> u32 {
        self.child.id()
    }

    pub(super) fn child(&self) -> &Child {
        &self.child
    }

    pub(super) fn child_mut(&mut self) -> &mut Child {
        &mut self.child
    }

    pub(super) fn output_receiver(&self) -> &mpsc::Receiver<ChildOutputChunk> {
        &self.output_receiver
    }

    pub(super) fn mark_reaped(&mut self) {
        self.reaped = true;
    }

    pub(super) fn release_authority_after_reap(&mut self) -> Result<(), String> {
        if !self.reaped {
            return Err("cannot release world authority before the Java child is reaped".into());
        }
        self.world_authority.take();
        Ok(())
    }

    pub(super) fn stop_reap_and_release_authority(&mut self, graceful_timeout: Duration) -> bool {
        if self.reaped {
            self.world_authority.take();
            return false;
        }

        let outcome =
            graceful_stop_and_reap_child(&mut self.child, &self.output_receiver, graceful_timeout);
        self.reaped = true;
        if outcome == ChildStopOutcome::Forced {
            if let Some(world_authority) = self.world_authority.take() {
                // A forced JVM termination gives no evidence that Minecraft
                // completed its save path. Keep the world locked until this
                // parent process exits, when the kernel closes the lease fd.
                std::mem::forget(world_authority);
            }
            try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED reason=forced_child_termination release=parent_exit"
            ));
        } else {
            self.world_authority.take();
        }
        outcome == ChildStopOutcome::Forced
    }

    pub(super) fn force_stop_reap_and_quarantine_authority(&mut self) -> ExitStatus {
        let status = force_stop_and_reap_child(&mut self.child);
        self.reaped = true;
        if let Some(world_authority) = self.world_authority.take() {
            // Once a shutdown deadline expires, there is no proof that the
            // server completed its save path. Keep the lease until this
            // supervisor exits, even if the child stopped during the force
            // request itself.
            std::mem::forget(world_authority);
        }
        try_write_stderr_line(format_args!(
            "RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED reason=forced_child_termination release=parent_exit"
        ));
        status
    }

    /// Sends SIGKILL, then waits only for `reap_timeout`. If the worker remains
    /// alive, detach its process handle and quarantine the world until the
    /// inherited worker descriptor closes. The caller must terminate this
    /// supervisor immediately afterward; its own lease copy is deliberately
    /// retained until process exit.
    #[cfg(feature = "jvm-callback")]
    pub(super) fn force_stop_and_quarantine_authority_bounded(
        &mut self,
        reap_timeout: Duration,
    ) -> Result<BoundedForceStopOutcome, String> {
        if !self.child_inherits_world_authority {
            return Err("bounded child detach requires an inherited world-authority worker".into());
        }
        if self.reaped {
            return Err("cannot force-stop a child that has already been reaped".into());
        }

        let pid = self.child.id();
        match self.child.try_wait() {
            Ok(Some(status)) => {
                self.reaped = true;
                self.quarantine_authority_until_supervisor_exit();
                return Ok(BoundedForceStopOutcome::Reaped(status));
            }
            Ok(None) => {}
            Err(error) => try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_STOP_STATUS_BEFORE_FORCE_FAILED pid={pid} error={error} world_authority=held"
            )),
        }

        if let Err(error) = self.child.kill() {
            try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_STOP_FORCE_REQUEST_FAILED pid={pid} error={error} world_authority=held"
            ));
        }

        let deadline = Instant::now() + reap_timeout;
        let mut last_status_error = None;
        loop {
            match self.child.try_wait() {
                Ok(Some(status)) => {
                    self.reaped = true;
                    self.quarantine_authority_until_supervisor_exit();
                    return Ok(BoundedForceStopOutcome::Reaped(status));
                }
                Ok(None) => last_status_error = None,
                Err(error) => {
                    let detail = error.to_string();
                    if last_status_error.as_deref() != Some(detail.as_str()) {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_CHILD_STOP_STATUS_RETRY pid={pid} error={error} world_authority=held"
                        ));
                    }
                    last_status_error = Some(detail);
                }
            }

            let now = Instant::now();
            if now >= deadline {
                self.detach_inherited_worker_after_force(pid);
                return Ok(BoundedForceStopOutcome::StillRunning { pid });
            }
            thread::sleep((deadline - now).min(Duration::from_millis(10)));
        }
    }

    #[cfg(feature = "jvm-callback")]
    fn stop_inherited_worker_and_quarantine_authority(
        &mut self,
        graceful_timeout: Duration,
        reap_timeout: Duration,
    ) {
        if !self.child_inherits_world_authority || self.reaped || self.detached {
            return;
        }

        let pid = self.child.id();
        let pid_t = match libc::pid_t::try_from(pid) {
            Ok(pid_t) => pid_t,
            Err(error) => {
                try_write_stderr_line(format_args!(
                    "RS_FABRIC_CHILD_UNWIND_PID_INVALID detail={error}"
                ));
                self.detach_inherited_worker_after_force(pid);
                return;
            }
        };
        if unsafe { libc::kill(pid_t, libc::SIGTERM) } == -1 {
            let error = std::io::Error::last_os_error();
            if error.raw_os_error() != Some(libc::ESRCH) {
                try_write_stderr_line(format_args!(
                    "RS_FABRIC_CHILD_UNWIND_GRACEFUL_STOP_FAILED error={error}"
                ));
            }
        }

        let deadline = Instant::now() + graceful_timeout;
        let mut last_status_error = None;
        loop {
            match self.child.try_wait() {
                Ok(Some(status)) => {
                    self.reaped = true;
                    self.quarantine_authority_until_supervisor_exit();
                    try_write_stderr_line(format_args!(
                        "RS_FABRIC_CHILD_UNWIND_INHERITED_WORKER_EXITED status={status} authority=quarantined"
                    ));
                    return;
                }
                Ok(None) => last_status_error = None,
                Err(error) => {
                    let detail = error.to_string();
                    if last_status_error.as_deref() != Some(detail.as_str()) {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_CHILD_UNWIND_STATUS_RETRY error={error} world_authority=held"
                        ));
                    }
                    last_status_error = Some(detail);
                }
            }

            let now = Instant::now();
            if now >= deadline {
                match self.force_stop_and_quarantine_authority_bounded(reap_timeout) {
                    Ok(BoundedForceStopOutcome::Reaped(status)) => {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_CHILD_UNWIND_INHERITED_WORKER_FORCE_STOPPED status={status} authority=quarantined"
                        ));
                    }
                    Ok(BoundedForceStopOutcome::StillRunning { pid }) => {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_CHILD_UNWIND_INHERITED_WORKER_DETACHED pid={pid} authority=inherited-descriptor parent_exit=required"
                        ));
                    }
                    Err(error) => {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_CHILD_UNWIND_BOUNDED_REAP_FAILED error={error} action=kill-and-detach world_authority=held"
                        ));
                        let _ = self.child.kill();
                        self.detach_inherited_worker_after_force(pid);
                    }
                }
                return;
            }
            thread::sleep((deadline - now).min(Duration::from_millis(10)));
        }
    }

    #[cfg(feature = "jvm-callback")]
    fn detach_inherited_worker_after_force(&mut self, pid: u32) {
        self.detached = true;
        if let Some(world_authority) = self.world_authority.take() {
            std::mem::forget(world_authority);
        }
        try_write_stderr_line(format_args!(
            "RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED reason=forced_child_unreaped release=inherited_worker_descriptor pid={pid} parent_exit=required"
        ));
    }

    /// Keeps an already-reaped child's authority quarantined until the parent
    /// exits. Used when the child was terminated without a normal server-stop
    /// result and the supervisor must itself terminate immediately afterward.
    #[cfg(feature = "jvm-callback")]
    pub(super) fn quarantine_authority_until_supervisor_exit(&mut self) {
        if let Some(world_authority) = self.world_authority.take() {
            std::mem::forget(world_authority);
        }
        try_write_stderr_line(format_args!(
            "RS_FABRIC_CHILD_WORLD_AUTHORITY_QUARANTINED reason=worker_terminated_without_normal_exit release=supervisor_exit"
        ));
    }
}

impl Drop for ChildAuthorityGuard {
    fn drop(&mut self) {
        #[cfg(feature = "jvm-callback")]
        if self.detached {
            self.world_authority.take();
            return;
        }

        if !self.reaped {
            #[cfg(feature = "jvm-callback")]
            if let Some(graceful_timeout) = self.inherited_worker_graceful_timeout {
                self.stop_inherited_worker_and_quarantine_authority(
                    graceful_timeout,
                    CHILD_FORCE_REAP_TIMEOUT,
                );
                return;
            }

            self.stop_reap_and_release_authority(CHILD_GRACEFUL_STOP_TIMEOUT);
        } else {
            self.world_authority.take();
        }
    }
}

fn graceful_stop_and_reap_child(
    child: &mut Child,
    output_receiver: &mpsc::Receiver<ChildOutputChunk>,
    graceful_timeout: Duration,
) -> ChildStopOutcome {
    if matches!(child.try_wait(), Ok(Some(_))) {
        return ChildStopOutcome::AlreadyExited;
    }

    let pid = match libc::pid_t::try_from(child.id()) {
        Ok(pid) => pid,
        Err(error) => {
            try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_UNWIND_PID_INVALID detail={error}"
            ));
            let _ = force_stop_and_reap_child(child);
            return ChildStopOutcome::Forced;
        }
    };
    if unsafe { libc::kill(pid, libc::SIGTERM) } == -1 {
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() != Some(libc::ESRCH) {
            try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_UNWIND_GRACEFUL_STOP_FAILED error={error}"
            ));
        }
    }

    let graceful_deadline = Instant::now() + graceful_timeout;
    loop {
        drain_unwind_output_batch(output_receiver);
        match child.try_wait() {
            Ok(Some(_)) => return ChildStopOutcome::Graceful,
            Ok(None) => {}
            Err(error) => try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_UNWIND_STATUS_RETRY error={error}"
            )),
        }
        if Instant::now() >= graceful_deadline {
            try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_UNWIND_GRACEFUL_TIMEOUT action=force-stop world_authority=held"
            ));
            let _ = force_stop_and_reap_child(child);
            return ChildStopOutcome::Forced;
        }
        if matches!(
            output_receiver.recv_timeout(Duration::from_millis(50)),
            Err(mpsc::RecvTimeoutError::Disconnected)
        ) {
            thread::sleep(Duration::from_millis(50));
        }
    }
}

pub(super) fn drain_unwind_output_batch(
    output_receiver: &mpsc::Receiver<ChildOutputChunk>,
) -> usize {
    let mut drained = 0;
    while drained < UNWIND_OUTPUT_DRAIN_BATCH_LIMIT && output_receiver.try_recv().is_ok() {
        drained += 1;
    }
    drained
}

impl PendingChildReaders {
    fn prepare(readiness: File) -> Result<(Self, mpsc::Receiver<ChildOutputChunk>), String> {
        let (sender, receiver) = mpsc::sync_channel(32);
        let stdout_sender = sender.clone();
        let stdout = PendingChildReader::spawn("rs-fabric-child-stdout", move |output| {
            drain_child_output(ChildOutputStream::Stdout, output, stdout_sender)
        })
        .map_err(|error| format!("cannot prepare child stdout reader: {error}"))?;
        let stderr_sender = sender.clone();
        let stderr = PendingChildReader::spawn("rs-fabric-child-stderr", move |output| {
            drain_child_output(ChildOutputStream::Stderr, output, stderr_sender)
        })
        .map_err(|error| format!("cannot prepare child stderr reader: {error}"))?;
        let readiness_running = Arc::new(AtomicBool::new(true));
        let readiness_sender = sender;
        let running = readiness_running.clone();
        let readiness_reader =
            PendingChildReader::spawn("rs-fabric-child-readiness", move |reader| {
                drain_child_authority_readiness(reader, readiness_sender, running)
            })
            .map_err(|error| format!("cannot prepare child readiness reader: {error}"))?;
        Ok((
            Self {
                stdout,
                stderr,
                readiness: readiness_reader,
                readiness_input: Some(readiness),
                readiness_running,
                detach_on_drop: false,
            },
            receiver,
        ))
    }

    fn attach(&mut self, child: &mut Child) -> Result<ActiveChildReaders, String> {
        let child_stdout = child
            .stdout
            .take()
            .ok_or_else(|| "supervised child stdout was not captured".to_string())?;
        let child_stderr = child
            .stderr
            .take()
            .ok_or_else(|| "supervised child stderr was not captured".to_string())?;
        let stdout = self.stdout.attach(Box::new(child_stdout))?;
        let stderr = self.stderr.attach(Box::new(child_stderr))?;
        let readiness_input = self
            .readiness_input
            .take()
            .ok_or_else(|| "child readiness pipe was already attached".to_string())?;
        let readiness = self.readiness.attach(readiness_input)?;
        Ok(ActiveChildReaders {
            stdout,
            stderr,
            readiness,
            readiness_running: Arc::clone(&self.readiness_running),
        })
    }
}

impl Drop for PendingChildReaders {
    fn drop(&mut self) {
        if self.detach_on_drop {
            self.stdout.detach();
            self.stderr.detach();
            self.readiness.detach();
            self.readiness_input.take();
        }
    }
}

pub(super) fn spawn_child_with_readers(
    readiness: File,
    world_authority: WorldAuthorityLease,
    spawn: impl FnOnce(&WorldAuthorityLease) -> Result<Child, String>,
) -> Result<(ChildAuthorityGuard, ActiveChildReaders), String> {
    let (mut pending_readers, output_receiver) = PendingChildReaders::prepare(readiness)?;
    let child = spawn(&world_authority)?;
    pending_readers.detach_on_drop = true;
    let mut child = ChildAuthorityGuard::new(child, world_authority, output_receiver);
    match pending_readers.attach(child.child_mut()) {
        Ok(readers) => Ok((child, readers)),
        Err(error) => {
            // Drop the guard while pending readers still exist so graceful
            // shutdown can drain their output before their handles detach.
            drop(child);
            drop(pending_readers);
            Err(format!(
                "cannot attach child readers: {error}; spawned child was stopped and reaped"
            ))
        }
    }
}

pub(super) fn force_stop_and_reap_child(child: &mut Child) -> ExitStatus {
    let mut retry_diagnostics = Vec::new();
    let mut next_report = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(status)) => return status,
            Ok(None) => {}
            Err(error) => retry_diagnostics.push(format!("status check failed: {error}")),
        }
        if let Err(error) = child.kill() {
            retry_diagnostics.push(format!("forced stop failed: {error}"));
        }
        match child.wait() {
            Ok(status) => return status,
            Err(error) => retry_diagnostics.push(format!("reap failed: {error}")),
        }
        if !retry_diagnostics.is_empty() && Instant::now() >= next_report {
            try_write_stderr_line(format_args!(
                "RS_FABRIC_CHILD_STOP_REAP_RETRY detail={} world_authority=held",
                retry_diagnostics.join("; ")
            ));
            retry_diagnostics.clear();
            next_report = Instant::now() + Duration::from_secs(5);
        }
        thread::sleep(Duration::from_millis(50));
    }
}
