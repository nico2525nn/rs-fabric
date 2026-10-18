use super::{
    drain_child_authority_readiness, drain_child_output, ChildOutputChunk, ChildOutputStream,
};

use std::{
    fs::File,
    io::Read,
    process::{Child, ExitStatus},
    sync::{atomic::AtomicBool, mpsc, Arc},
    thread,
    time::{Duration, Instant},
};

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

    fn attach(mut self, input: R) -> Result<thread::JoinHandle<()>, String> {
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
    receiver: mpsc::Receiver<ChildOutputChunk>,
    stdout: PendingChildReader<Box<dyn Read + Send>>,
    stderr: PendingChildReader<Box<dyn Read + Send>>,
    readiness: PendingChildReader<File>,
    readiness_input: Option<File>,
    readiness_running: Arc<AtomicBool>,
}

pub(super) struct ActiveChildReaders {
    pub(super) receiver: mpsc::Receiver<ChildOutputChunk>,
    pub(super) stdout: thread::JoinHandle<()>,
    pub(super) stderr: thread::JoinHandle<()>,
    pub(super) readiness: thread::JoinHandle<()>,
    pub(super) readiness_running: Arc<AtomicBool>,
}

impl PendingChildReaders {
    fn prepare(readiness: File) -> Result<Self, String> {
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
        Ok(Self {
            receiver,
            stdout,
            stderr,
            readiness: readiness_reader,
            readiness_input: Some(readiness),
            readiness_running,
        })
    }

    fn attach(mut self, child: &mut Child) -> Result<ActiveChildReaders, String> {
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
            receiver: self.receiver,
            stdout,
            stderr,
            readiness,
            readiness_running: self.readiness_running,
        })
    }
}

pub(super) fn spawn_child_with_readers(
    readiness: File,
    spawn: impl FnOnce() -> Result<Child, String>,
) -> Result<(Child, ActiveChildReaders), String> {
    let pending_readers = PendingChildReaders::prepare(readiness)?;
    let mut child = spawn()?;
    let readers = match pending_readers.attach(&mut child) {
        Ok(readers) => readers,
        Err(error) => {
            let status = force_stop_and_reap_child(&mut child);
            return Err(format!(
                "cannot attach child readers: {error}; spawned child was stopped and reaped with {status}"
            ));
        }
    };
    Ok((child, readers))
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
            eprintln!(
                "RS_FABRIC_CHILD_STOP_REAP_RETRY detail={} world_authority=held",
                retry_diagnostics.join("; ")
            );
            retry_diagnostics.clear();
            next_report = Instant::now() + Duration::from_secs(5);
        }
        thread::sleep(Duration::from_millis(50));
    }
}
