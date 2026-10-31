use std::{
    fs::{self, Metadata},
    io::Read,
    net::{IpAddr, ToSocketAddrs},
    path::{Path, PathBuf},
    process::Command,
    time::SystemTime,
};
#[cfg(target_os = "linux")]
use std::{
    fs::{File, OpenOptions},
    io::Write,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt},
    process::{Child, ExitStatus, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc,
    },
    thread,
    time::{Duration, Instant},
};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[cfg(target_os = "linux")]
mod child_supervisor;

mod fabric_install;

#[cfg(target_os = "linux")]
mod launch_snapshot;

#[cfg(target_os = "linux")]
mod phase8;

#[cfg(target_os = "linux")]
use self::child_supervisor::{
    spawn_child_with_readers, ChildAuthorityGuard, CHILD_GRACEFUL_STOP_TIMEOUT,
    SUPERVISOR_SHUTDOWN_SIGNALS,
};

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
use self::child_supervisor::{
    BoundedForceStopOutcome, M3DeadlineSignalGuard, SupervisorSignalGuard,
    SupervisorThreadDumpSignalGuard, CHILD_FORCE_REAP_TIMEOUT, SUPERVISOR_M3_DEADLINE_SIGNALS,
    SUPERVISOR_THREAD_DUMP_SIGNALS,
};

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
use crate::m3_player_transport::M3_SERVER_STOP_TIMEOUT;

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
const M3_SUPERVISOR_STOP_HANDOFF_GRACE: std::time::Duration = std::time::Duration::from_secs(1);

#[cfg(target_os = "linux")]
use self::launch_snapshot::{
    persistent_user_cache_directory, LaunchArtifactInputs, LaunchArtifactSnapshot,
};

#[cfg(target_os = "linux")]
use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
use crate::{
    bounded_io::{open_regular_file, read_regular_file},
    java_properties::{parse_properties, MAX_PROPERTIES_BYTES},
    readiness_protocol::{
        AuthenticatedV2Event, AuthenticatedV2PropertiesReceipt, AuthenticatedV2ReadinessDecoder,
        ReadinessCapability, ReadinessProtocolManifest, ReadinessProtocolVersion,
    },
    world_authority::world_directory_for_level_name,
    TARGET_MINECRAFT_VERSION,
};

#[cfg(target_os = "linux")]
#[derive(Clone, Copy)]
enum ChildOutputStream {
    Stdout,
    Stderr,
    AuthorityReadiness,
    AuthorityReadinessEof,
}

#[cfg(target_os = "linux")]
struct ChildOutputChunk {
    stream: ChildOutputStream,
    bytes: Vec<u8>,
}

#[cfg(target_os = "linux")]
fn child_authority_readiness_pipe() -> Result<(File, OwnedFd), String> {
    let mut descriptors = [-1; 2];
    // SAFETY: pipe2 writes exactly two newly owned descriptors to this array.
    if unsafe { libc::pipe2(descriptors.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } == -1 {
        return Err(format!(
            "cannot create FULL_JAVA authority readiness pipe: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: both descriptors were returned by pipe2 and are each transferred
    // into one owner exactly once.
    let reader = unsafe { File::from_raw_fd(descriptors[0]) };
    let writer = unsafe { OwnedFd::from_raw_fd(descriptors[1]) };
    Ok((reader, writer))
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn m3_supervisor_jvm_signal_readiness_pipe() -> Result<(File, OwnedFd), String> {
    let mut descriptors = [-1; 2];
    // SAFETY: pipe2 writes exactly two newly owned descriptors to this array.
    if unsafe { libc::pipe2(descriptors.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } == -1 {
        return Err(format!(
            "cannot create M3 JVM signal-readiness pipe: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: both descriptors were returned by pipe2 and are each transferred
    // into one owner exactly once.
    let reader = unsafe { File::from_raw_fd(descriptors[0]) };
    let writer = unsafe { OwnedFd::from_raw_fd(descriptors[1]) };
    Ok((reader, writer))
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum M3JvmSignalReadiness {
    Pending,
    Ready,
    Closed,
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn read_m3_supervisor_jvm_signal_readiness(
    reader: &mut File,
) -> Result<M3JvmSignalReadiness, String> {
    let mut byte = [0_u8; 1];
    match reader.read(&mut byte) {
        Ok(0) => Ok(M3JvmSignalReadiness::Closed),
        Ok(1) if byte[0] == 1 => Ok(M3JvmSignalReadiness::Ready),
        Ok(_) => Err("M3 worker sent an invalid JVM signal-readiness marker".into()),
        Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
            Ok(M3JvmSignalReadiness::Pending)
        }
        Err(error) if error.kind() == std::io::ErrorKind::Interrupted => {
            Ok(M3JvmSignalReadiness::Pending)
        }
        Err(error) => Err(format!("cannot read M3 JVM signal-readiness pipe: {error}")),
    }
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn m3_supervisor_jvm_signal_readiness_descriptor() -> Result<i32, String> {
    if std::env::var(M3_SUPERVISED_WORKER_ENV).as_deref() != Ok("1") {
        return Err("JVM signal readiness requires the supervised M3 worker".into());
    }
    let raw_descriptor = std::env::var(M3_SUPERVISOR_JVM_SIGNAL_READY_FD_ENV).map_err(|error| {
        format!("supervised M3 worker has no JVM signal-readiness descriptor: {error}")
    })?;
    let descriptor = raw_descriptor.parse::<i32>().map_err(|error| {
        format!("supervised M3 worker has an invalid JVM signal-readiness descriptor: {error}")
    })?;
    if descriptor < 3 || descriptor.to_string() != raw_descriptor {
        return Err("supervised M3 worker JVM signal-readiness descriptor is not canonical".into());
    }
    Ok(descriptor)
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
pub fn prepare_m3_supervisor_jvm_signal_readiness_descriptor() -> Result<(), String> {
    let descriptor = m3_supervisor_jvm_signal_readiness_descriptor()?;
    // The inherited descriptor must survive this worker's exec, but must not
    // leak into any helper subprocess it starts before the JVM is created.
    // SAFETY: fcntl only reads and updates descriptor flags for this open fd.
    let flags = unsafe { libc::fcntl(descriptor, libc::F_GETFD) };
    if flags == -1 {
        return Err(format!(
            "cannot inspect M3 JVM signal-readiness descriptor: {}",
            std::io::Error::last_os_error()
        ));
    }
    if unsafe { libc::fcntl(descriptor, libc::F_SETFD, flags | libc::FD_CLOEXEC) } == -1 {
        return Err(format!(
            "cannot secure M3 JVM signal-readiness descriptor: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
pub(crate) fn notify_m3_supervisor_jvm_signal_handlers_ready() -> Result<(), String> {
    let descriptor = m3_supervisor_jvm_signal_readiness_descriptor()?;
    // SAFETY: the supervisor passed this owned descriptor only to this worker;
    // converting it to File closes it exactly once after the readiness byte.
    let mut writer = unsafe { File::from_raw_fd(descriptor) };
    writer
        .write_all(&[1])
        .map_err(|error| format!("cannot report M3 JVM signal readiness: {error}"))?;
    writer
        .flush()
        .map_err(|error| format!("cannot flush M3 JVM signal readiness: {error}"))?;
    Ok(())
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn monotonic_time_ns() -> Result<u128, String> {
    let mut timestamp = std::mem::MaybeUninit::<libc::timespec>::zeroed();
    // SAFETY: clock_gettime initializes the provided timespec on success.
    if unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, timestamp.as_mut_ptr()) } == -1 {
        return Err(format!(
            "cannot read monotonic clock: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: clock_gettime returned success and initialized the structure.
    let timestamp = unsafe { timestamp.assume_init() };
    Ok((timestamp.tv_sec as u128) * 1_000_000_000 + timestamp.tv_nsec as u128)
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn m3_test_supervisor_startup_window() -> Result<Option<u64>, String> {
    let value = match std::env::var(M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS_ENV) {
        Ok(value) => value,
        Err(std::env::VarError::NotPresent) => return Ok(None),
        Err(error) => {
            return Err(format!(
                "invalid M3 supervisor startup-window setting: {error}"
            ))
        }
    };
    let milliseconds = value.parse::<u64>().map_err(|error| {
        format!("invalid M3 supervisor startup-window duration {value:?}: {error}")
    })?;
    if milliseconds == 0 || milliseconds > 10_000 || milliseconds.to_string() != value {
        return Err(
            "M3 supervisor startup-window duration must be canonical and in 1..=10000 ms".into(),
        );
    }
    Ok(Some(milliseconds))
}

#[cfg(target_os = "linux")]
fn try_write_line(writer: &mut impl Write, message: std::fmt::Arguments<'_>) {
    let _ = writer.write_fmt(message);
    let _ = writer.write_all(b"\n");
    let _ = writer.flush();
}

#[cfg(target_os = "linux")]
fn try_write_stdout_line(message: std::fmt::Arguments<'_>) {
    let mut stdout = std::io::stdout().lock();
    try_write_line(&mut stdout, message);
}

#[cfg(target_os = "linux")]
pub(super) fn try_write_stderr_line(message: std::fmt::Arguments<'_>) {
    let mut stderr = std::io::stderr().lock();
    try_write_line(&mut stderr, message);
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn relay_m3_supervised_stdin(
    mut worker_stdin: std::process::ChildStdin,
) -> Result<thread::JoinHandle<()>, String> {
    thread::Builder::new()
        .name("m3-supervisor-stdin".into())
        .spawn(move || {
            let stdin = std::io::stdin();
            let mut supervisor_stdin = stdin.lock();
            forward_m3_supervised_stdin(&mut supervisor_stdin, &mut worker_stdin);
        })
        .map_err(|error| format!("cannot start M3 supervisor stdin relay: {error}"))
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn forward_m3_supervised_stdin(mut supervisor_stdin: impl Read, mut worker_stdin: impl Write) {
    let mut buffer = [0_u8; 4096];
    loop {
        match supervisor_stdin.read(&mut buffer) {
            Ok(0) | Err(_) => break,
            Ok(bytes_read) => {
                if worker_stdin.write_all(&buffer[..bytes_read]).is_err() {
                    break;
                }
            }
        }
    }
}

#[cfg(target_os = "linux")]
#[derive(Default)]
struct FullJavaReadinessDetector {
    pending_stdout_line: Vec<u8>,
    pending_stderr_line: Vec<u8>,
    minecraft_ready: bool,
    authority_records_seen: usize,
    authority_records_valid: bool,
    authenticated_v2_decoder: Option<AuthenticatedV2ReadinessDecoder>,
    authenticated_v2_failure: Option<String>,
    bind_verified: bool,
}

#[cfg(target_os = "linux")]
impl FullJavaReadinessDetector {
    fn new() -> Self {
        Self {
            pending_stdout_line: Vec::new(),
            pending_stderr_line: Vec::new(),
            minecraft_ready: false,
            authority_records_seen: 0,
            authority_records_valid: true,
            authenticated_v2_decoder: None,
            authenticated_v2_failure: None,
            bind_verified: true,
        }
    }

    fn authenticated_v2(expected_raw_properties_digest: [u8; 32]) -> Self {
        Self {
            authenticated_v2_decoder: Some(AuthenticatedV2ReadinessDecoder::new(
                expected_raw_properties_digest,
            )),
            bind_verified: false,
            ..Self::new()
        }
    }

    fn observe(&mut self, stream: ChildOutputStream, bytes: &[u8]) -> bool {
        const MAX_PARTIAL_LOG_LINE_BYTES: usize = 8 * 1024;
        let mut complete_lines = Vec::new();
        let partial_line = {
            let pending_line = match stream {
                ChildOutputStream::Stdout => &mut self.pending_stdout_line,
                ChildOutputStream::Stderr => &mut self.pending_stderr_line,
                ChildOutputStream::AuthorityReadiness
                | ChildOutputStream::AuthorityReadinessEof => return self.is_ready(),
            };
            pending_line.extend_from_slice(bytes);
            while let Some(newline) = pending_line.iter().position(|byte| *byte == b'\n') {
                let line = pending_line.drain(..=newline).collect::<Vec<_>>();
                complete_lines.push(String::from_utf8_lossy(&line).into_owned());
            }
            if pending_line.len() > MAX_PARTIAL_LOG_LINE_BYTES {
                let retain_from = pending_line.len() - MAX_PARTIAL_LOG_LINE_BYTES;
                pending_line.drain(..retain_from);
            }
            String::from_utf8_lossy(pending_line).into_owned()
        };
        for line in complete_lines {
            self.observe_line(&line);
        }
        self.observe_line(&partial_line);
        self.is_ready()
    }

    fn observe_line(&mut self, line: &str) {
        self.minecraft_ready |= is_full_java_server_ready_line(line);
    }

    fn is_ready(&self) -> bool {
        if let Some(decoder) = &self.authenticated_v2_decoder {
            decoder.is_ready() && self.bind_verified
        } else {
            self.minecraft_ready && self.authority_records_valid && self.authority_records_seen == 2
        }
    }

    fn observe_authority_readiness(&mut self, bytes: &[u8]) -> Vec<&'static str> {
        if let Some(decoder) = self.authenticated_v2_decoder.as_mut() {
            return match decoder.consume(bytes) {
                Ok(events) => events
                    .into_iter()
                    .map(|event| match event {
                        AuthenticatedV2Event::SessionHook => "HOOK",
                        AuthenticatedV2Event::SessionPath => "REDIRECT",
                        AuthenticatedV2Event::EffectiveProperties(_) => "PROPERTIES",
                        AuthenticatedV2Event::AuthenticatedBind(_) => "BIND",
                        AuthenticatedV2Event::ServerSetup => "SERVER_SETUP",
                        AuthenticatedV2Event::StartupStopRequested => "STARTUP_STOP_REQUESTED",
                    })
                    .collect(),
                Err(error) => {
                    self.authenticated_v2_failure = Some(error);
                    self.authority_records_valid = false;
                    Vec::new()
                }
            };
        }

        const EXPECTED_RECORDS: [u8; 2] = [b'H', b'R'];
        let mut observed = Vec::new();
        for byte in bytes {
            if !self.authority_records_valid {
                continue;
            }
            if EXPECTED_RECORDS.get(self.authority_records_seen) == Some(byte) {
                observed.push(if *byte == b'H' { "HOOK" } else { "REDIRECT" });
                self.authority_records_seen += 1;
            } else {
                self.authority_records_valid = false;
            }
        }
        observed
    }

    fn finish_authority_readiness(&mut self) {
        if let Some(decoder) = self.authenticated_v2_decoder.as_mut() {
            if let Err(error) = decoder.finish() {
                self.authenticated_v2_failure = Some(error);
                self.authority_records_valid = false;
            }
        }
    }

    fn authenticated_v2_failure(&self) -> Option<&str> {
        self.authenticated_v2_failure.as_deref()
    }

    fn properties_receipt(&self) -> Option<AuthenticatedV2PropertiesReceipt> {
        self.authenticated_v2_decoder
            .as_ref()
            .and_then(AuthenticatedV2ReadinessDecoder::properties_receipt)
    }

    fn bind_receipt(&self) -> Option<crate::readiness_protocol::AuthenticatedV2BindReceipt> {
        self.authenticated_v2_decoder
            .as_ref()
            .and_then(AuthenticatedV2ReadinessDecoder::bind_receipt)
    }

    fn bind_verified(&self) -> bool {
        self.bind_verified
    }

    fn authenticated_v2_terminal_ready(&self) -> bool {
        self.authenticated_v2_decoder
            .as_ref()
            .is_some_and(AuthenticatedV2ReadinessDecoder::is_ready)
    }

    fn authenticated_v2_startup_stop_requested(&self) -> bool {
        self.authenticated_v2_decoder
            .as_ref()
            .is_some_and(AuthenticatedV2ReadinessDecoder::startup_stop_requested)
    }

    fn mark_bind_verified(&mut self) {
        self.bind_verified = true;
    }

    fn diagnostics(&self) -> String {
        if let Some(decoder) = &self.authenticated_v2_decoder {
            format!(
                "protocol=authenticated-v2 ready={} valid={} complete={} stop_requested={} error={:?}",
                decoder.is_ready(),
                decoder.is_valid() && self.authority_records_valid,
                decoder.is_complete(),
                decoder.startup_stop_requested(),
                self.authenticated_v2_failure
            )
        } else {
            format!(
                "protocol=legacy-v1 minecraft_ready={} authority_readiness_records={} authority_readiness_valid={}",
                self.minecraft_ready, self.authority_records_seen, self.authority_records_valid
            )
        }
    }
}

#[cfg(target_os = "linux")]
#[derive(Debug)]
struct FullJavaStartupInputs {
    universe: String,
    temporary_directory: String,
    native_agent: String,
}

const MAX_LAUNCH_CONFIG_BYTES: u64 = 16 * 1024 * 1024;
const MAX_LAUNCH_ATTESTATION_BYTES: u64 = 64 * 1024;
const MAX_CLASSPATH_ENTRIES: usize = 4_096;
const MAX_CLASSPATH_TREE_ENTRIES: usize = 262_144;
const MAX_CLASSPATH_DIRECTORY_DEPTH: usize = 128;
const MAX_CLASSPATH_FILE_BYTES: u64 = 8 * 1024 * 1024 * 1024;
const MAX_CLASSPATH_CONTENT_BYTES: u64 = 16 * 1024 * 1024 * 1024;
const MAX_LAUNCH_AGENT_BYTES: u64 = 256 * 1024 * 1024;
const MAX_PROC_TCP_TABLE_BYTES: u64 = 16 * 1024 * 1024;
const MAX_MOD_FILES: usize = 16_384;
const MAX_MOD_DIRECTORY_ENTRIES: usize = 65_536;
const MAX_MOD_FILE_BYTES: u64 = 8 * 1024 * 1024 * 1024;
const MAX_MODPACK_BYTES: u64 = 16 * 1024 * 1024 * 1024;
const MAX_MOD_DIRECTORY_DEPTH: usize = 16;
const OBSERVER_OUTPUT_PROPERTY: &str = "rsfabric.observer.output";
const OBSERVER_REPORT_NAME_PREFIX: &str = "installed-observer-";
const OBSERVER_REPORT_DIRECTORY_NAME: &str = "rs-fabric-observer-reports";
const OBSERVER_REPORT_ALLOCATION_LOCK_NAME: &str = ".allocation-lock";
const OBSERVER_REPORT_LOCK_SUFFIX: &str = ".lock";
const MAX_OBSERVER_REPORTS: usize = 256;
const MAX_OBSERVER_REPORT_DIRECTORY_ENTRIES: usize = 4096;
const MAX_STALE_OBSERVER_REPORT_TEMP_AGE: std::time::Duration =
    std::time::Duration::from_secs(24 * 60 * 60);
const LOOM_SERVER_LAUNCHER: &str = "net.fabricmc.devlaunchinjector.Main";
const FABRIC_SERVER_MAIN: &str = "net.fabricmc.loader.impl.launch.knot.KnotServer";
const PHASE4_RUN_MARKER: &str = ".rs-fabric-phase4-generated";
const PHASE4_RUN_MARKER_CONTENT: &str = "generated by writeEmbeddedRuntimeConfig";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum StartupMode {
    FullJava,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum LaunchOutcome {
    FullJava {
        exit_code: i32,
        effective_properties_receipt: Option<AuthenticatedV2PropertiesReceipt>,
    },
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct ModFileFingerprint {
    relative_path: String,
    byte_length: u64,
    sha256: String,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct ModFileMetadataSnapshot {
    byte_length: u64,
    modified: Option<SystemTime>,
    #[cfg(unix)]
    device: u64,
    #[cfg(unix)]
    inode: u64,
    #[cfg(unix)]
    changed_seconds: i64,
    #[cfg(unix)]
    changed_nanoseconds: i64,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct ModpackFingerprint {
    minecraft_version: String,
    fabric_loader_version: String,
    fabric_api_version: String,
    files: Vec<ModFileFingerprint>,
    digest: String,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct FabricLaunchConfig {
    #[serde(default, rename = "launchKind")]
    launch_kind: LaunchKind,
    #[serde(rename = "mainClass")]
    main_class: String,
    classpath: String,
    #[serde(rename = "jvmArgs")]
    jvm_args: Vec<String>,
    #[serde(rename = "programArgs")]
    program_args: Vec<String>,
    #[serde(rename = "workingDirectory")]
    working_directory: PathBuf,
    #[serde(rename = "minecraftVersion")]
    minecraft_version: String,
    #[serde(rename = "fabricLoaderVersion")]
    fabric_loader_version: String,
    #[serde(rename = "fabricApiVersion")]
    fabric_api_version: String,
    #[serde(default, rename = "readinessProtocol")]
    readiness_protocol: ReadinessProtocolManifest,
}

#[derive(Clone, Copy, Debug, Default, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "kebab-case")]
enum LaunchKind {
    #[default]
    LoomDevelopment,
    FabricInstaller,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct GeneratedLaunchAttestation {
    #[serde(rename = "embeddedRuntimeConfigSha256")]
    embedded_runtime_config_sha256: String,
    #[serde(rename = "classpathSha256")]
    classpath_sha256: String,
    #[serde(rename = "classpathContentSha256")]
    classpath_content_sha256: String,
    #[serde(rename = "observerAgentSha256")]
    observer_agent_sha256: String,
    #[serde(rename = "worldAuthorityNativeAgentSha256")]
    world_authority_native_agent_sha256: Option<String>,
    #[serde(rename = "dliLaunchConfigPath")]
    dli_launch_config_path: PathBuf,
    #[serde(rename = "dliLaunchConfigSha256")]
    dli_launch_config_sha256: String,
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
struct ResolvedLaunch {
    config: FabricLaunchConfig,
    launch_config_bytes: Vec<u8>,
    game_directory: PathBuf,
    world_name: String,
    authorized_server_properties_input: Vec<u8>,
    authorized_raw_properties_digest: [u8; 32],
    dli_launch_config_bytes: Vec<u8>,
    classpath_content_sha256: String,
    observer_agent_path: PathBuf,
    observer_agent_sha256: String,
    world_authority_native_agent_path: Option<PathBuf>,
    world_authority_native_agent_sha256: Option<String>,
    pinned_server_jar: Option<(PathBuf, String)>,
    fingerprint: Option<ModpackFingerprint>,
    fingerprint_failure: Option<String>,
    expected_server_bind: Option<ExpectedServerBind>,
    _observer_report_lifetime_lock: Option<std::fs::File>,
}

#[cfg(feature = "jvm-callback")]
pub(crate) struct M3EmbeddedFabricLaunch {
    pub(crate) main_class: String,
    pub(crate) classpath: String,
    pub(crate) jvm_args: Vec<String>,
    pub(crate) program_args: Vec<String>,
    pub(crate) game_directory: PathBuf,
    pub(crate) world_name: String,
    pub(crate) expected_server_bind_address: String,
    pub(crate) expected_server_port: u16,
    pub(crate) java_online_mode: bool,
    pub(crate) expected_server_properties_sha256: String,
    pub(crate) authorized_server_properties_input: Vec<u8>,
    pub(crate) lifetime: M3EmbeddedFabricLaunchLifetime,
}

#[cfg(feature = "jvm-callback")]
pub(crate) struct M3EmbeddedFabricLaunchLifetime {
    #[cfg(all(feature = "jvm-callback", target_os = "linux"))]
    _artifact_snapshot: LaunchArtifactSnapshot,
    #[cfg(all(feature = "jvm-callback", target_os = "linux"))]
    _observer_report_lifetime_lock: Option<std::fs::File>,
}

/// Internal handoff marker for the dedicated process that runs an installed
/// M3 player-session profile. The supervisor owns the world lease; the worker
/// verifies and duplicates the inherited descriptor before starting Minecraft.
pub const M3_SUPERVISED_WORKER_ENV: &str = "RS_FABRIC_M3_SUPERVISED_WORKER";
pub const M3_SUPERVISOR_AUTHORITY_FD_ENV: &str = "RS_FABRIC_M3_SUPERVISOR_AUTHORITY_FD";
pub const M3_SUPERVISOR_WORLD_ROOT_ENV: &str = "RS_FABRIC_M3_SUPERVISOR_WORLD_ROOT";
pub const M3_SUPERVISOR_WORLD_ID_ENV: &str = "RS_FABRIC_M3_SUPERVISOR_WORLD_ID";
pub const M3_SUPERVISOR_PROPERTIES_SHA256_ENV: &str = "RS_FABRIC_M3_SUPERVISOR_PROPERTIES_SHA256";
#[cfg(feature = "jvm-callback")]
pub const M3_SUPERVISOR_JVM_SIGNAL_READY_FD_ENV: &str =
    "RS_FABRIC_M3_SUPERVISOR_JVM_SIGNAL_READY_FD";
#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
const M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS_ENV: &str =
    "RS_FABRIC_M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS";

#[cfg(target_os = "linux")]
struct Phase8PromotionStartupProbe {
    token: String,
    launch_identity_sha256: String,
    profile_sha256: String,
    world_id: uuid::Uuid,
    expected_sequence: u64,
    player_uuid: uuid::Uuid,
    expected_diamonds: i32,
}

#[derive(Debug)]
struct GeneratedLaunchInputs {
    dli_launch_config_bytes: Vec<u8>,
    classpath_content_sha256: String,
    observer_agent_path: PathBuf,
    observer_agent_sha256: String,
    world_authority_native_agent_path: Option<PathBuf>,
    world_authority_native_agent_sha256: Option<String>,
    pinned_server_jar: Option<(PathBuf, String)>,
    observer_report_lifetime_lock: Option<std::fs::File>,
}

struct InstalledObserverReportReservation {
    path: PathBuf,
    _lifetime_lock: std::fs::File,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct ExpectedServerBind {
    addresses: Option<Vec<IpAddr>>,
    port: u16,
}

#[cfg(target_os = "linux")]
pub(super) struct SealedBytesSnapshot {
    file: File,
}

#[cfg(target_os = "linux")]
impl SealedBytesSnapshot {
    pub(super) fn create(bytes: &[u8], name: &str) -> Result<Self, String> {
        const REQUIRED_SEALS: libc::c_int =
            libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
        let name = std::ffi::CString::new(name)
            .map_err(|_| "sealed snapshot name contains an interior NUL".to_string())?;
        // SAFETY: memfd_create reads the NUL-terminated name and returns one
        // owned descriptor or -1; the descriptor is immediately wrapped below.
        let descriptor = unsafe {
            libc::memfd_create(name.as_ptr(), libc::MFD_CLOEXEC | libc::MFD_ALLOW_SEALING)
        };
        if descriptor == -1 {
            return Err(format!(
                "cannot create sealed runtime input memfd: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: descriptor was returned by memfd_create and is transferred
        // into exactly one File owner.
        let mut file = unsafe { File::from_raw_fd(descriptor) };
        file.write_all(bytes)
            .map_err(|error| format!("cannot write sealed runtime input memfd: {error}"))?;
        // SAFETY: F_ADD_SEALS only changes immutable memfd metadata for this
        // valid descriptor; all requested seals are supported by Linux memfd.
        let sealed = unsafe { libc::fcntl(file.as_raw_fd(), libc::F_ADD_SEALS, REQUIRED_SEALS) };
        if sealed == -1 {
            return Err(format!(
                "cannot seal runtime input memfd: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: F_GET_SEALS reads the immutable-seal mask for this live memfd.
        let actual_seals = unsafe { libc::fcntl(file.as_raw_fd(), libc::F_GET_SEALS) };
        if actual_seals == -1 || actual_seals & REQUIRED_SEALS != REQUIRED_SEALS {
            return Err(
                "sealed runtime input memfd did not retain all required immutability seals".into(),
            );
        }
        Ok(Self { file })
    }

    pub(super) fn descriptor_number(&self) -> i32 {
        self.file.as_raw_fd()
    }

    pub(super) fn path(&self) -> PathBuf {
        PathBuf::from(format!("/proc/self/fd/{}", self.descriptor_number()))
    }
}

/// Resolves the startup mode before touching the world directory. The only
/// accepted non-Rust path today is FULL_JAVA; HYBRID remains disabled until a
/// complete compiled profile exists.
pub fn select_and_launch(config_path: &Path) -> Result<LaunchOutcome, String> {
    let resolved = resolve_launch(config_path)?;
    let mode = select_startup_mode(resolved.fingerprint.as_ref());
    match mode {
        StartupMode::FullJava => run_full_java(resolved),
    }
}

pub fn run_phase8_promotion_smoke(config_path: &Path) -> Result<LaunchOutcome, String> {
    #[cfg(not(feature = "jvm-callback"))]
    {
        let _ = config_path;
        Err("Phase 8 promotion smoke requires the `jvm-callback` Cargo feature".into())
    }
    #[cfg(all(feature = "jvm-callback", target_os = "linux"))]
    {
        phase8::run_phase8_promotion_smoke_linux(config_path)
    }
    #[cfg(all(feature = "jvm-callback", not(target_os = "linux")))]
    {
        let _ = config_path;
        Err("Phase 8 Hybrid-to-FullJava promotion proof currently requires Linux".into())
    }
}

#[cfg(target_os = "linux")]
pub fn authenticate_phase8_promotion_worker(
) -> Result<(WorldAuthorityLease, std::os::unix::net::UnixStream), String> {
    phase8::validate_phase8_promotion_worker_environment()?;
    let channel = phase8::authenticate_phase8_promotion_supervisor()?;
    let authority = phase8::validate_phase8_promotion_worker_entry()?;
    Ok((authority, channel))
}

#[cfg(not(target_os = "linux"))]
pub fn authenticate_phase8_promotion_worker() -> Result<(), String> {
    Err("Phase 8 Hybrid promotion workers require Linux".into())
}

fn resolve_launch(config_path: &Path) -> Result<ResolvedLaunch, String> {
    let input_metadata = fs::symlink_metadata(config_path).map_err(|error| {
        format!(
            "cannot inspect Fabric launch input {}: {error}",
            config_path.display()
        )
    })?;
    let (config, config_bytes, generated_launch_inputs) = if input_metadata.is_dir()
        && !input_metadata.file_type().is_symlink()
    {
        let game_directory = config_path.canonicalize().map_err(|error| {
            format!(
                "cannot resolve Fabric server directory {}: {error}",
                config_path.display()
            )
        })?;
        resolve_installed_fabric_server(&game_directory)?
    } else {
        if input_metadata.file_type().is_symlink() || !input_metadata.is_file() {
            return Err(format!(
                "Fabric launch input must be a regular config file or a real installed server directory: {}",
                config_path.display()
            ));
        }
        let config_bytes =
            read_regular_file(config_path, MAX_LAUNCH_CONFIG_BYTES, "Fabric launch config")?;
        let config: FabricLaunchConfig = serde_json::from_slice(&config_bytes)
            .map_err(|error| format!("invalid Fabric launch config: {error}"))?;
        if config.launch_kind != LaunchKind::LoomDevelopment {
            return Err(
                "Fabric installer launches are selected by passing the installed server directory"
                    .into(),
            );
        }
        validate_launch_config(&config)?;
        let launch_inputs = validate_generated_launch_config(config_path, &config, &config_bytes)?;
        (config, config_bytes, launch_inputs)
    };
    validate_launch_config(&config)?;

    let configured_game_directory = match (
        config.launch_kind,
        std::env::var_os("RS_FABRIC_GAME_DIRECTORY"),
    ) {
        (LaunchKind::LoomDevelopment, Some(directory)) => PathBuf::from(directory),
        (LaunchKind::FabricInstaller, Some(_)) => {
            return Err(
                "RS_FABRIC_GAME_DIRECTORY cannot override an installed Fabric server directory"
                    .into(),
            );
        }
        (_, None) => config.working_directory.clone(),
    };
    let game_metadata = fs::symlink_metadata(&configured_game_directory).map_err(|error| {
        format!(
            "cannot inspect Fabric game directory {}: {error}",
            configured_game_directory.display()
        )
    })?;
    if !game_metadata.is_dir() || game_metadata.file_type().is_symlink() {
        return Err(format!(
            "Fabric game directory must be a real existing directory: {}",
            configured_game_directory.display()
        ));
    }
    let game_directory = configured_game_directory.canonicalize().map_err(|error| {
        format!(
            "cannot resolve Fabric game directory {}: {error}",
            configured_game_directory.display()
        )
    })?;
    require_eula_acceptance(&game_directory)?;
    validate_mod_directory_tree(&game_directory.join("mods"))?;

    let fingerprint_result = fingerprint_modpack(
        &game_directory.join("mods"),
        &config.minecraft_version,
        &config.fabric_loader_version,
        &config.fabric_api_version,
    );
    let (fingerprint, fingerprint_failure) = match fingerprint_result {
        Ok(fingerprint) => (Some(fingerprint), None),
        Err(reason) if reason.contains("changed while fingerprinting") => return Err(reason),
        Err(reason) => (None, Some(reason)),
    };
    let properties_path = game_directory.join("server.properties");
    let (
        world_name,
        authorized_server_properties_input,
        authorized_raw_properties_digest,
        expected_server_bind,
    ) = server_properties_snapshot_with_input(&properties_path, config.readiness_protocol.version)?;
    world_directory_for_level_name(&game_directory, &world_name)?;
    Ok(ResolvedLaunch {
        config,
        launch_config_bytes: config_bytes,
        game_directory,
        world_name,
        authorized_server_properties_input,
        authorized_raw_properties_digest,
        dli_launch_config_bytes: generated_launch_inputs.dli_launch_config_bytes,
        classpath_content_sha256: generated_launch_inputs.classpath_content_sha256,
        observer_agent_path: generated_launch_inputs.observer_agent_path,
        observer_agent_sha256: generated_launch_inputs.observer_agent_sha256,
        world_authority_native_agent_path: generated_launch_inputs
            .world_authority_native_agent_path,
        world_authority_native_agent_sha256: generated_launch_inputs
            .world_authority_native_agent_sha256,
        pinned_server_jar: generated_launch_inputs.pinned_server_jar,
        fingerprint,
        fingerprint_failure,
        expected_server_bind,
        _observer_report_lifetime_lock: generated_launch_inputs.observer_report_lifetime_lock,
    })
}

fn resolve_installed_fabric_server(
    game_directory: &Path,
) -> Result<(FabricLaunchConfig, Vec<u8>, GeneratedLaunchInputs), String> {
    let installation = fabric_install::inspect(game_directory)?;
    let observer_agent_path = runtime_artifact_path("rs-fabric-frontend-agent.jar")?;
    let bridge_jar_path = runtime_artifact_path("rs-fabric-bridge.jar")?;
    let observer_report_reservation = installed_observer_report_path(game_directory)?;
    let observer_report_path = observer_report_reservation
        .path
        .to_str()
        .ok_or_else(|| "installed observer report path is not valid UTF-8".to_string())?;
    #[cfg(target_os = "linux")]
    let native_agent_path = Some(runtime_artifact_path("librs-fabric-world-authority.so")?);
    #[cfg(not(target_os = "linux"))]
    let native_agent_path: Option<PathBuf> = None;
    let classpath = installed_fabric_classpath_with_pinned_bridge_first(
        &installation.classpath,
        &bridge_jar_path,
    )?;
    let classpath_sha256 = classpath_content_sha256(&classpath)
        .map_err(|error| format!("cannot verify Fabric installer runtime classpath: {error}"))?;
    let config = FabricLaunchConfig {
        launch_kind: LaunchKind::FabricInstaller,
        main_class: installation.main_class,
        classpath,
        jvm_args: vec![format!(
            "-D{OBSERVER_OUTPUT_PROPERTY}={}",
            observer_report_path
        )],
        program_args: vec!["nogui".into()],
        working_directory: game_directory.to_path_buf(),
        minecraft_version: installation.minecraft_version,
        fabric_loader_version: installation.fabric_loader_version,
        fabric_api_version: installation.fabric_api_version,
        readiness_protocol: authenticated_v2_readiness_manifest(),
    };
    let config_bytes = serde_json::to_vec_pretty(&config)
        .map_err(|error| format!("cannot encode inspected Fabric installation: {error}"))?;
    let observer_agent_sha256 =
        launch_agent_sha256(&observer_agent_path, "post-Mixin observer agent")?;
    let world_authority_native_agent_sha256 = native_agent_path
        .as_ref()
        .map(|path| launch_agent_sha256(path, "world authority native agent"))
        .transpose()?;
    let inputs = GeneratedLaunchInputs {
        dli_launch_config_bytes: config_bytes.clone(),
        classpath_content_sha256: classpath_sha256,
        observer_agent_path,
        observer_agent_sha256,
        world_authority_native_agent_path: native_agent_path,
        world_authority_native_agent_sha256,
        pinned_server_jar: Some((installation.server_jar, installation.server_jar_sha256)),
        observer_report_lifetime_lock: Some(observer_report_reservation._lifetime_lock),
    };
    Ok((config, config_bytes, inputs))
}

#[cfg(feature = "jvm-callback")]
pub(crate) fn inspect_m3_embedded_fabric_installation(
    server_directory: &Path,
    java_online_mode: bool,
) -> Result<M3EmbeddedFabricLaunch, String> {
    #[cfg(not(target_os = "linux"))]
    {
        let _ = server_directory;
        let _ = java_online_mode;
        return Err(
            "installed M3 player transport currently requires Linux launch snapshots".into(),
        );
    }

    #[cfg(target_os = "linux")]
    inspect_m3_embedded_fabric_installation_linux(server_directory, java_online_mode)
}

#[cfg(all(feature = "jvm-callback", target_os = "linux"))]
fn inspect_m3_embedded_fabric_installation_linux(
    server_directory: &Path,
    java_online_mode: bool,
) -> Result<M3EmbeddedFabricLaunch, String> {
    let metadata = fs::symlink_metadata(server_directory).map_err(|error| {
        format!(
            "cannot inspect installed Fabric server directory {}: {error}",
            server_directory.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(format!(
            "installed Fabric server directory must be a real directory: {}",
            server_directory.display()
        ));
    }
    let game_directory = server_directory.canonicalize().map_err(|error| {
        format!(
            "cannot resolve installed Fabric server directory {}: {error}",
            server_directory.display()
        )
    })?;
    require_eula_acceptance(&game_directory)?;
    validate_mod_directory_tree(&game_directory.join("mods"))?;
    let _frontend_mod = fabric_install::require_m3_frontend_mod(&game_directory.join("mods"))?;
    let resolved = resolve_launch(server_directory)?;
    if resolved.config.launch_kind != LaunchKind::FabricInstaller {
        return Err("--m3-player-session requires a Fabric Installer server directory".into());
    }
    fabric_install::require_m3_bridge_artifact(&resolved.config.classpath)?;
    let (expected_server_bind_address, expected_server_port) =
        validate_m3_player_session_server_properties(
            &resolved.authorized_server_properties_input,
            java_online_mode,
        )?;
    let expected_server_properties_sha256 = encode_hex(&resolved.authorized_raw_properties_digest);
    let fingerprint = resolved.fingerprint.as_ref().ok_or_else(|| {
        format!(
            "installed M3 player transport requires a complete Modpack fingerprint: {}",
            resolved
                .fingerprint_failure
                .as_deref()
                .unwrap_or("fingerprint unavailable")
        )
    })?;
    let observer_agent = &resolved.observer_agent_path;
    let observer_agent_sha256 = &resolved.observer_agent_sha256;
    let native_agent = resolved
        .world_authority_native_agent_path
        .as_deref()
        .ok_or_else(|| {
            "installed M3 player transport requires the Linux world-authority agent".to_string()
        })?;
    let native_agent_sha256 = resolved
        .world_authority_native_agent_sha256
        .as_deref()
        .ok_or_else(|| "installed M3 player transport has no native-agent digest".to_string())?;
    let (server_jar, server_jar_sha256) = resolved.pinned_server_jar.as_ref().ok_or_else(|| {
        "installed M3 player transport requires the pinned server.jar".to_string()
    })?;
    let artifact_snapshot = LaunchArtifactSnapshot::create(LaunchArtifactInputs {
        classpath: &resolved.config.classpath,
        observer_agent,
        native_agent,
        expected_classpath_sha256: &resolved.classpath_content_sha256,
        expected_observer_sha256: observer_agent_sha256,
        expected_native_sha256: native_agent_sha256,
        pinned_server_jar: Some((server_jar, server_jar_sha256)),
        modpack: Some((&resolved.game_directory.join("mods"), &fingerprint.files)),
        expected_fabric_api_version: Some(resolved.config.fabric_api_version.as_str()),
    })?;
    validate_m3_frontend_launch_snapshot(&artifact_snapshot)?;
    let jvm_args = jvm_arguments_with_launch_snapshots(&resolved.config, None, &artifact_snapshot)?;

    Ok(M3EmbeddedFabricLaunch {
        main_class: resolved.config.main_class,
        classpath: artifact_snapshot.classpath().to_owned(),
        jvm_args,
        program_args: resolved.config.program_args,
        game_directory: resolved.game_directory,
        world_name: resolved.world_name,
        expected_server_bind_address,
        expected_server_port,
        java_online_mode,
        expected_server_properties_sha256,
        authorized_server_properties_input: resolved.authorized_server_properties_input,
        lifetime: M3EmbeddedFabricLaunchLifetime {
            _artifact_snapshot: artifact_snapshot,
            _observer_report_lifetime_lock: resolved._observer_report_lifetime_lock,
        },
    })
}

#[cfg(all(target_os = "linux", feature = "jvm-callback"))]
fn signal_m3_supervised_worker(child: &Child, signal: libc::c_int) -> Result<(), String> {
    let pid = libc::pid_t::try_from(child.id())
        .map_err(|error| format!("M3 supervised worker PID cannot be represented: {error}"))?;
    if unsafe { libc::kill(pid, signal) } == -1 {
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() != Some(libc::ESRCH) {
            return Err(format!(
                "cannot forward signal {signal} to M3 worker: {error}"
            ));
        }
    }
    Ok(())
}

/// Runs the embedded M3 Fabric runtime in a dedicated child process while
/// this parent retains the exact world-authority lease. This process boundary
/// lets the parent observe and reap a worker whose JVM is stuck in a save
/// callback without ever exposing the world to a second writer.
///
/// The child repeats M3 profile inspection and verifies the parent's sealed
/// world identity and server.properties digest before it starts the server.
/// The inherited directory descriptor names the same open-file description as
/// the parent's lease, so either process keeps the exclusive lock while alive.
pub fn supervise_m3_installed_player_session(
    server_directory: &Path,
    java_online_mode: bool,
    child_arguments: Vec<std::ffi::OsString>,
) -> Result<i32, String> {
    #[cfg(all(target_os = "linux", feature = "jvm-callback"))]
    {
        use std::os::unix::process::ExitStatusExt;

        let launch =
            inspect_m3_embedded_fabric_installation_linux(server_directory, java_online_mode)?;
        let game_directory = launch.game_directory.clone();
        let world_name = launch.world_name.clone();
        let properties_sha256 = launch.expected_server_properties_sha256.clone();
        drop(launch);
        let world_root = world_directory_for_level_name(&game_directory, &world_name)?;
        let prepared_world = prepare_world_root(&game_directory, &world_name)?;
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared_world)?;
        if world_authority.world_root() != world_root {
            return Err(format!(
                "M3 supervisor world path changed while acquiring authority: expected {}, acquired {}",
                world_root.display(),
                world_authority.world_root().display()
            ));
        }
        verify_m3_player_session_server_properties_snapshot(&game_directory, &properties_sha256)?;
        world_authority.verify_visible_path()?;
        let handoff = world_authority.prepare_child_handoff()?;
        let executable = std::env::current_exe()
            .map_err(|error| format!("cannot resolve M3 worker executable: {error}"))?;
        let _shutdown_signal_guard = SupervisorSignalGuard::install()?;
        let _m3_deadline_signal_guard = M3DeadlineSignalGuard::install()?;
        let _thread_dump_signal_guard = SupervisorThreadDumpSignalGuard::install()?;
        if let Some(delay_ms) = m3_test_supervisor_startup_window()? {
            eprintln!(
                "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_STARTED delay_ms={delay_ms} monotonic_ns={}",
                monotonic_time_ns()?,
            );
            std::thread::sleep(Duration::from_millis(delay_ms));
            eprintln!(
                "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTUP_SIGNAL_WINDOW_ENDED monotonic_ns={}",
                monotonic_time_ns()?,
            );
        }
        let (mut jvm_signal_readiness_reader, jvm_signal_readiness_writer) =
            m3_supervisor_jvm_signal_readiness_pipe()?;
        let mut command = Command::new(executable);
        use std::os::unix::process::CommandExt;
        // Terminal-generated SIGINT/SIGQUIT must reach only the supervisor;
        // SIGQUIT waits for the worker JVM's installed signal handlers.
        command.process_group(0);
        command
            .args(child_arguments)
            .stdin(Stdio::piped())
            .stdout(Stdio::inherit())
            .stderr(Stdio::inherit())
            .env(M3_SUPERVISED_WORKER_ENV, "1")
            .env(
                M3_SUPERVISOR_AUTHORITY_FD_ENV,
                handoff.descriptor_number().to_string(),
            )
            .env(M3_SUPERVISOR_WORLD_ROOT_ENV, world_authority.world_root())
            .env(
                M3_SUPERVISOR_WORLD_ID_ENV,
                world_authority.world_id().to_string(),
            )
            .env(M3_SUPERVISOR_PROPERTIES_SHA256_ENV, &properties_sha256)
            .env(
                M3_SUPERVISOR_JVM_SIGNAL_READY_FD_ENV,
                jvm_signal_readiness_writer.as_raw_fd().to_string(),
            )
            // This bounded delay exists only to exercise a signal received
            // before the worker process is created. Never expose it to the worker.
            .env_remove(M3_TEST_SUPERVISOR_STARTUP_WINDOW_MS_ENV);
        // Keep a process-group cleanup from orphaning this writer if it
        // SIGKILLs the supervisor before the supervisor can stop and reap it.
        let child = world_authority.spawn_child_with_inherited_fds_and_sigkill_on_parent_death(
            &mut command,
            &handoff,
            &[jvm_signal_readiness_writer.as_raw_fd()],
        )?;
        drop(jvm_signal_readiness_writer);
        let worker_pid = child.id() as libc::pid_t;
        let worker_process_group = unsafe { libc::getpgid(worker_pid) };
        let supervisor_process_group = unsafe { libc::getpgrp() };
        if worker_process_group != worker_pid || worker_process_group == supervisor_process_group {
            let detail = if worker_process_group == -1 {
                std::io::Error::last_os_error().to_string()
            } else {
                format!(
                    "worker pid={worker_pid} pgid={worker_process_group}, supervisor pgid={supervisor_process_group}"
                )
            };
            // The process-group boundary is part of signal correctness. Never
            // continue with a worker that could receive terminal signals too.
            unsafe {
                libc::kill(worker_pid, libc::SIGKILL);
            }
            let _ = child.wait_with_output();
            return Err(format!(
                "M3 worker process-group isolation failed: {detail}"
            ));
        }
        eprintln!(
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_PROCESS_GROUP_ISOLATED supervisor_pgid={} worker_pid={} worker_pgid={} parent_death=SIGKILL stdin=supervisor-relay",
            supervisor_process_group,
            worker_pid,
            worker_process_group,
        );
        drop(handoff);
        eprintln!(
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STARTED pid={} world_id={} worker=embedded-jvm lease=parent-and-worker",
            child.id(),
            world_authority.world_id(),
        );
        let (output_sender, output_receiver) = mpsc::channel();
        drop(output_sender);
        let mut child = ChildAuthorityGuard::new_with_inherited_world_authority_worker(
            child,
            world_authority,
            output_receiver,
            M3_SERVER_STOP_TIMEOUT,
        );
        let worker_stdin = child.child_mut().stdin.take().ok_or_else(|| {
            "M3 supervisor worker did not provide its configured stdin pipe".to_string()
        })?;
        let _stdin_relay = relay_m3_supervised_stdin(worker_stdin)?;
        let mut last_status_error = None;
        let mut next_wait_notice = Instant::now() + Duration::from_secs(5);
        let mut forwarded_thread_dump_signals = 0;
        let mut forwarded_shutdown_signals = 0;
        let mut shutdown_started = None;
        let mut worker_jvm_signal_handlers_ready = false;
        let mut readiness_channel_closed_at = None;
        let status = loop {
            if !worker_jvm_signal_handlers_ready {
                match read_m3_supervisor_jvm_signal_readiness(&mut jvm_signal_readiness_reader)? {
                    M3JvmSignalReadiness::Pending => {}
                    M3JvmSignalReadiness::Ready => {
                        worker_jvm_signal_handlers_ready = true;
                        eprintln!(
                            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_HANDLERS_READY worker_pid={} monotonic_ns={}",
                            child.id(),
                            monotonic_time_ns()?,
                        );
                    }
                    M3JvmSignalReadiness::Closed => {
                        let closed_at =
                            *readiness_channel_closed_at.get_or_insert_with(Instant::now);
                        if closed_at.elapsed() >= Duration::from_millis(250)
                            && matches!(child.child_mut().try_wait(), Ok(None))
                        {
                            let outcome = child
                                .force_stop_and_quarantine_authority_bounded(
                                    CHILD_FORCE_REAP_TIMEOUT,
                                )
                                .unwrap_or_else(|error| {
                                    eprintln!(
                                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_BOUNDED_REAP_UNAVAILABLE reason=jvm-signal-readiness detail={error}"
                                    );
                                    BoundedForceStopOutcome::Reaped(
                                        child.force_stop_reap_and_quarantine_authority(),
                                    )
                                });
                            match outcome {
                                BoundedForceStopOutcome::Reaped(status) => {
                                    eprintln!(
                                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_READINESS_CLOSED worker_status={status} action=force-stop-worker authority=quarantined"
                                    );
                                    return Err(
                                        "M3 worker closed the JVM signal-readiness channel before installing its handlers".into(),
                                    );
                                }
                                BoundedForceStopOutcome::StillRunning { pid } => {
                                    eprintln!(
                                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_JVM_SIGNAL_READINESS_CLOSED worker_pid={pid} action=force-stop-and-detach-worker authority=inherited-descriptor parent_exit=required"
                                    );
                                    let _ = std::io::stderr().flush();
                                    // SAFETY: the worker holds the shared world
                                    // lease and has a SIGKILL parent-death signal.
                                    unsafe {
                                        libc::kill(libc::getpid(), libc::SIGKILL);
                                    }
                                    std::process::abort();
                                }
                            }
                        }
                    }
                }
            }

            if worker_jvm_signal_handlers_ready {
                let thread_dump_signals = SUPERVISOR_THREAD_DUMP_SIGNALS.load(Ordering::SeqCst);
                while forwarded_thread_dump_signals < thread_dump_signals {
                    signal_m3_supervised_worker(child.child(), libc::SIGQUIT)?;
                    forwarded_thread_dump_signals += 1;
                    eprintln!(
                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=SIGQUIT worker_pid={} monotonic_ns={}",
                        child.id(),
                        monotonic_time_ns()?,
                    );
                }
            }

            if SUPERVISOR_M3_DEADLINE_SIGNALS.load(Ordering::SeqCst) > 0 {
                let outcome = match child
                    .force_stop_and_quarantine_authority_bounded(CHILD_FORCE_REAP_TIMEOUT)
                {
                    Ok(outcome) => outcome,
                    Err(error) => {
                        eprintln!(
                            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_BOUNDED_REAP_UNAVAILABLE reason=m3-deadline detail={error} action=kill-worker-and-exit"
                        );
                        let worker_pid = child.id();
                        let _ = child.child_mut().kill();
                        child.quarantine_authority_until_supervisor_exit();
                        BoundedForceStopOutcome::StillRunning { pid: worker_pid }
                    }
                };
                match outcome {
                    BoundedForceStopOutcome::Reaped(status) => eprintln!(
                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE action=force-stop-worker status={status} authority=quarantined"
                    ),
                    BoundedForceStopOutcome::StillRunning { pid } => eprintln!(
                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_M3_DEADLINE action=force-stop-and-detach-worker pid={pid} authority=inherited-descriptor parent_exit=required"
                    ),
                }
                let _ = std::io::stderr().flush();
                // SAFETY: the worker retains the inherited world lease while
                // the supervisor closes its copy by terminating immediately.
                unsafe {
                    libc::kill(libc::getpid(), libc::SIGKILL);
                }
                std::process::abort();
            }

            let shutdown_signals = SUPERVISOR_SHUTDOWN_SIGNALS.load(Ordering::SeqCst);
            if shutdown_signals > forwarded_shutdown_signals {
                if shutdown_signals > 1 {
                    let outcome = child
                        .force_stop_and_quarantine_authority_bounded(CHILD_FORCE_REAP_TIMEOUT)
                        .unwrap_or_else(|error| {
                            eprintln!(
                                "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_BOUNDED_REAP_UNAVAILABLE reason=repeated-shutdown detail={error}"
                            );
                            BoundedForceStopOutcome::Reaped(
                                child.force_stop_reap_and_quarantine_authority(),
                            )
                        });
                    match outcome {
                        BoundedForceStopOutcome::Reaped(status) => eprintln!(
                            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_REPEATED_SHUTDOWN_SIGNAL action=force-stop-worker status={status} authority=quarantined"
                        ),
                        BoundedForceStopOutcome::StillRunning { pid } => eprintln!(
                            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_REPEATED_SHUTDOWN_SIGNAL action=force-stop-and-detach-worker pid={pid} authority=inherited-descriptor parent_exit=required"
                        ),
                    }
                    let _ = std::io::stderr().flush();
                    // SAFETY: SIGKILL targets only this supervisor process.
                    unsafe {
                        libc::kill(libc::getpid(), libc::SIGKILL);
                    }
                    std::process::abort();
                }
                signal_m3_supervised_worker(child.child(), libc::SIGTERM)?;
                forwarded_shutdown_signals = shutdown_signals;
                shutdown_started = Some(Instant::now());
                eprintln!(
                    "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_SIGNAL_FORWARDED signal=shutdown worker_pid={} graceful_timeout_seconds={}",
                    child.id(),
                    M3_SERVER_STOP_TIMEOUT.as_secs(),
                );
            }

            if shutdown_started.is_some_and(|started| {
                Instant::now().saturating_duration_since(started)
                    >= M3_SERVER_STOP_TIMEOUT + M3_SUPERVISOR_STOP_HANDOFF_GRACE
            }) {
                let outcome = child
                    .force_stop_and_quarantine_authority_bounded(CHILD_FORCE_REAP_TIMEOUT)
                    .unwrap_or_else(|error| {
                        eprintln!(
                            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_BOUNDED_REAP_UNAVAILABLE reason=graceful-stop-timeout detail={error}"
                        );
                        BoundedForceStopOutcome::Reaped(
                            child.force_stop_reap_and_quarantine_authority(),
                        )
                    });
                match outcome {
                    BoundedForceStopOutcome::Reaped(status) => eprintln!(
                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_GRACEFUL_STOP_TIMEOUT action=force-stop-worker status={status} authority=quarantined"
                    ),
                    BoundedForceStopOutcome::StillRunning { pid } => eprintln!(
                        "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_GRACEFUL_STOP_TIMEOUT action=force-stop-and-detach-worker pid={pid} authority=inherited-descriptor parent_exit=required"
                    ),
                }
                let _ = std::io::stderr().flush();
                // SAFETY: SIGKILL targets only this supervisor process.
                unsafe {
                    libc::kill(libc::getpid(), libc::SIGKILL);
                }
                std::process::abort();
            }

            match child.child_mut().try_wait() {
                Ok(Some(status)) => {
                    child.mark_reaped();
                    if let Some(signal) = status.signal() {
                        child.quarantine_authority_until_supervisor_exit();
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_WORKER_SIGNAL_EXIT signal={signal} action=terminate-supervisor-with-SIGKILL"
                        ));
                        let _ = std::io::stderr().flush();
                        // Preserve the smoke profile's terminal signal result
                        // while retaining authority through the supervisor's
                        // own exit. The child is already reaped and cannot
                        // continue writing the world.
                        // SAFETY: SIGKILL targets only this supervisor process.
                        unsafe {
                            libc::kill(libc::getpid(), libc::SIGKILL);
                        }
                        std::process::abort();
                    }
                    child.release_authority_after_reap()?;
                    break status;
                }
                Ok(None) => last_status_error = None,
                Err(error) => {
                    let detail = format!("cannot inspect M3 worker status: {error}");
                    if last_status_error.as_deref() != Some(detail.as_str())
                        || Instant::now() >= next_wait_notice
                    {
                        eprintln!("RS_FABRIC_M3_EXTERNAL_SUPERVISOR_STATUS_RETRY {detail}");
                        last_status_error = Some(detail);
                        next_wait_notice = Instant::now() + Duration::from_secs(5);
                    }
                }
            }
            std::thread::sleep(Duration::from_millis(50));
        };
        let exit_code = status.code().unwrap_or_else(|| {
            status
                .signal()
                .map_or(1, |signal| 128_i32.saturating_add(signal))
        });
        eprintln!(
            "RS_FABRIC_M3_EXTERNAL_SUPERVISOR_WORKER_EXITED exit_code={} signal={:?} world_authority_released_after_reap=true",
            status.code().unwrap_or(exit_code),
            status.signal(),
        );
        Ok(exit_code)
    }
    #[cfg(not(all(target_os = "linux", feature = "jvm-callback")))]
    {
        let _ = (server_directory, java_online_mode, child_arguments);
        Err(
            "M3 installed player-session supervision requires Linux and the `jvm-callback` feature"
                .into(),
        )
    }
}

#[cfg(all(feature = "jvm-callback", target_os = "linux"))]
fn validate_m3_frontend_launch_snapshot(snapshot: &LaunchArtifactSnapshot) -> Result<(), String> {
    let mods_directory = snapshot.mods_directory().ok_or_else(|| {
        "installed M3 player transport launch snapshot has no immutable Mod directory".to_string()
    })?;
    fabric_install::require_m3_frontend_mod(mods_directory)?;
    fabric_install::require_m3_bridge_artifact(snapshot.classpath()).map(|_| ())
}

pub(crate) fn validate_m3_player_session_server_properties(
    properties_bytes: &[u8],
    expected_online_mode: bool,
) -> Result<(String, u16), String> {
    let properties = parse_properties(properties_bytes)?;
    let server_ip = properties
        .get("server-ip")?
        .filter(|value| !value.trim().is_empty())
        .ok_or_else(|| {
            "--m3-player-session requires server.properties server-ip to be an explicit loopback IP; an empty value binds all interfaces".to_string()
        })?;
    let server_ip = server_ip.parse::<IpAddr>().map_err(|error| {
        format!(
            "--m3-player-session requires server.properties server-ip to be a literal loopback IP, got {server_ip:?}: {error}"
        )
    })?;
    if !server_ip.is_loopback() {
        return Err(format!(
            "--m3-player-session requires a loopback Minecraft server-ip, got {server_ip}"
        ));
    }
    let online_mode = properties
        .get("online-mode")?
        .unwrap_or_else(|| "true".to_string());
    let expected_online_mode = if expected_online_mode {
        "true"
    } else {
        "false"
    };
    if !online_mode.eq_ignore_ascii_case(expected_online_mode) {
        return Err(format!(
            "--m3-player-session requires server.properties online-mode={expected_online_mode}"
        ));
    }
    for key in ["enable-rcon", "enable-query"] {
        if properties
            .get(key)?
            .is_some_and(|value| !value.eq_ignore_ascii_case("false"))
        {
            return Err(format!(
                "--m3-player-session requires server.properties {key}=false to keep auxiliary listeners disabled"
            ));
        }
    }
    let port = properties
        .get("server-port")?
        .unwrap_or_else(|| "25565".to_string())
        .parse::<u16>()
        .map_err(|error| {
            format!("--m3-player-session server.properties server-port is invalid: {error}")
        })?;
    if port == 0 {
        return Err("--m3-player-session server.properties server-port must be non-zero".into());
    }
    Ok((server_ip.to_string(), port))
}

pub(crate) fn verify_m3_player_session_server_properties_snapshot(
    game_directory: &Path,
    expected_sha256: &str,
) -> Result<(), String> {
    if expected_sha256.len() != 64
        || !expected_sha256
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    {
        return Err(
            "installed M3 server.properties digest is not canonical lowercase SHA-256".into(),
        );
    }
    let properties_path = game_directory.join("server.properties");
    let bytes = read_regular_file(
        &properties_path,
        MAX_PROPERTIES_BYTES,
        "installed M3 server properties",
    )?;
    let actual_sha256 = encode_hex(&Sha256::digest(&bytes));
    if actual_sha256 != expected_sha256 {
        return Err(format!(
            "installed M3 server.properties changed after profile inspection: expected {expected_sha256}, found {actual_sha256}"
        ));
    }
    Ok(())
}

fn runtime_artifact_path(file_name: &str) -> Result<PathBuf, String> {
    let directory = match std::env::var_os("RS_FABRIC_RUNTIME_ARTIFACTS_DIR") {
        Some(directory) => PathBuf::from(directory),
        None => {
            let executable = std::env::current_exe()
                .map_err(|error| format!("cannot locate RS-Fabric executable: {error}"))?;
            let binary_directory = executable
                .parent()
                .ok_or_else(|| "RS-Fabric executable has no parent directory".to_string())?;
            binary_directory
                .parent()
                .unwrap_or(binary_directory)
                .join("lib/rs-fabric")
        }
    };
    let path = directory.join(file_name);
    let metadata = fs::symlink_metadata(&path).map_err(|error| {
        format!(
            "cannot inspect required RS-Fabric runtime artifact {}: {error}; set RS_FABRIC_RUNTIME_ARTIFACTS_DIR to the bundled runtime artifact directory",
            path.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_file() {
        return Err(format!(
            "required RS-Fabric runtime artifact must be a regular non-symlink file: {}",
            path.display()
        ));
    }
    path.canonicalize().map_err(|error| {
        format!(
            "cannot resolve RS-Fabric runtime artifact {}: {error}",
            path.display()
        )
    })
}

#[cfg(target_os = "linux")]
fn installed_observer_report_path(
    game_directory: &Path,
) -> Result<InstalledObserverReportReservation, String> {
    let report_directory = installed_observer_report_directory()?;
    reserve_installed_observer_report_path_at(&report_directory, game_directory)
}

#[cfg(target_os = "linux")]
fn reserve_installed_observer_report_path_at(
    report_directory: &Path,
    game_directory: &Path,
) -> Result<InstalledObserverReportReservation, String> {
    let game_directory = game_directory.to_str().ok_or_else(|| {
        format!(
            "installed Fabric server directory is not valid UTF-8: {}",
            game_directory.display()
        )
    })?;
    let allocation_lock = installed_observer_report_allocation_lock(report_directory)?;
    reap_installed_observer_reports_locked(report_directory)?;
    let game_directory_digest = encode_hex(&Sha256::digest(game_directory.as_bytes()));
    for _ in 0..8 {
        let invocation_id = uuid::Uuid::new_v4();
        let report_path = report_directory.join(format!(
            "{OBSERVER_REPORT_NAME_PREFIX}{game_directory_digest}-{invocation_id}.json"
        ));
        match fs::symlink_metadata(&report_path) {
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Ok(_) => continue,
            Err(error) => {
                return Err(format!(
                    "cannot inspect unique installed observer report {}: {error}",
                    report_path.display()
                ));
            }
        }
        let reservation_path = installed_observer_report_lock_path(&report_path)?;
        let reservation = OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&reservation_path);
        match reservation {
            Ok(lifetime_lock) => {
                if let Err(error) =
                    lock_observer_report_file(&lifetime_lock, &reservation_path, false)
                {
                    drop(lifetime_lock);
                    let _ = fs::remove_file(&reservation_path);
                    return Err(error);
                }
                drop(allocation_lock);
                return Ok(InstalledObserverReportReservation {
                    path: report_path,
                    _lifetime_lock: lifetime_lock,
                });
            }
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(error) => {
                return Err(format!(
                    "cannot reserve installed observer report {}: {error}",
                    reservation_path.display()
                ));
            }
        }
    }
    Err("cannot allocate a unique installed observer report path".into())
}

#[cfg(target_os = "linux")]
fn installed_observer_report_allocation_lock(report_directory: &Path) -> Result<File, String> {
    let path = report_directory.join(OBSERVER_REPORT_ALLOCATION_LOCK_NAME);
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&path)
        .map_err(|error| {
            format!(
                "cannot open installed observer report allocation lock {}: {error}",
                path.display()
            )
        })?;
    validate_observer_report_lock_file(&file, &path)?;
    lock_observer_report_file(&file, &path, false)?;
    Ok(file)
}

#[cfg(target_os = "linux")]
fn installed_observer_report_lock_path(report_path: &Path) -> Result<PathBuf, String> {
    let file_name = report_path
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(|| {
            format!(
                "installed observer report path is not valid UTF-8: {}",
                report_path.display()
            )
        })?;
    Ok(report_path.with_file_name(format!("{file_name}{OBSERVER_REPORT_LOCK_SUFFIX}")))
}

#[cfg(target_os = "linux")]
fn validate_observer_report_lock_file(file: &File, path: &Path) -> Result<(), String> {
    let metadata = file.metadata().map_err(|error| {
        format!(
            "cannot inspect installed observer report lock {}: {error}",
            path.display()
        )
    })?;
    if !metadata.is_file()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.permissions().mode() & 0o077 != 0
    {
        return Err(format!(
            "installed observer report lock must be a private regular file owned by the current user: {}",
            path.display()
        ));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn lock_observer_report_file(file: &File, path: &Path, nonblocking: bool) -> Result<bool, String> {
    let mut operation = libc::LOCK_EX;
    if nonblocking {
        operation |= libc::LOCK_NB;
    }
    loop {
        // SAFETY: flock only observes the live descriptor owned by `file`.
        if unsafe { libc::flock(file.as_raw_fd(), operation) } == 0 {
            return Ok(true);
        }
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() == Some(libc::EINTR) {
            continue;
        }
        if nonblocking
            && (error.raw_os_error() == Some(libc::EWOULDBLOCK)
                || error.raw_os_error() == Some(libc::EAGAIN))
        {
            return Ok(false);
        }
        return Err(format!(
            "cannot lock installed observer report file {}: {error}",
            path.display()
        ));
    }
}

#[cfg(target_os = "linux")]
fn installed_observer_report_directory() -> Result<PathBuf, String> {
    let snapshot_directory = persistent_user_cache_directory()?;
    let cache_home = snapshot_directory.parent().ok_or_else(|| {
        format!(
            "launch snapshot cache has no parent directory: {}",
            snapshot_directory.display()
        )
    })?;
    let report_directory = cache_home.join(OBSERVER_REPORT_DIRECTORY_NAME);
    let mut builder = fs::DirBuilder::new();
    builder.mode(0o700);
    match builder.create(&report_directory) {
        Ok(()) => {}
        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {}
        Err(error) => {
            return Err(format!(
                "cannot prepare private installed observer report directory {}: {error}",
                report_directory.display()
            ));
        }
    }
    let metadata = fs::symlink_metadata(&report_directory).map_err(|error| {
        format!(
            "cannot inspect installed observer report directory {}: {error}",
            report_directory.display()
        )
    })?;
    if metadata.file_type().is_symlink()
        || !metadata.is_dir()
        || metadata.uid() != unsafe { libc::geteuid() }
        || metadata.permissions().mode() & 0o700 != 0o700
        || metadata.permissions().mode() & 0o077 != 0
    {
        return Err(format!(
            "installed observer report directory must be a private directory owned by the current user: {}",
            report_directory.display()
        ));
    }
    Ok(report_directory)
}

#[cfg(all(test, target_os = "linux"))]
fn reap_installed_observer_reports(report_directory: &Path) -> Result<(), String> {
    let _allocation_lock = installed_observer_report_allocation_lock(report_directory)?;
    reap_installed_observer_reports_locked(report_directory)
}

#[cfg(target_os = "linux")]
struct ObserverReportCandidate {
    report_path: PathBuf,
    lock_path: PathBuf,
    modified: SystemTime,
    report_exists: bool,
    lock_exists: bool,
    active: bool,
    // Keep a successfully acquired lock until all removals are complete.
    lock_guard: Option<File>,
}

#[cfg(target_os = "linux")]
fn reap_installed_observer_reports_locked(report_directory: &Path) -> Result<(), String> {
    let now = SystemTime::now();
    let mut report_paths = Vec::new();
    for (index, entry) in fs::read_dir(report_directory)
        .map_err(|error| {
            format!(
                "cannot scan installed observer report directory {}: {error}",
                report_directory.display()
            )
        })?
        .enumerate()
    {
        if index >= MAX_OBSERVER_REPORT_DIRECTORY_ENTRIES {
            return Err(format!(
                "installed observer report directory exceeds {MAX_OBSERVER_REPORT_DIRECTORY_ENTRIES} entries: {}",
                report_directory.display()
            ));
        }
        let entry = entry.map_err(|error| {
            format!(
                "cannot scan installed observer report directory {}: {error}",
                report_directory.display()
            )
        })?;
        let name = entry.file_name();
        let name = name.to_string_lossy();
        let is_report = name.starts_with(OBSERVER_REPORT_NAME_PREFIX)
            && name.ends_with(".json")
            && !name.ends_with(".json.lock");
        let is_lock = name.starts_with(OBSERVER_REPORT_NAME_PREFIX) && name.ends_with(".json.lock");
        let is_temporary =
            name.starts_with(OBSERVER_REPORT_NAME_PREFIX) && name.ends_with(".json.tmp");
        if !is_report && !is_lock && !is_temporary {
            continue;
        }
        let path = entry.path();
        if is_temporary {
            let metadata = inspect_observer_report_file(&path, "temporary")?.ok_or_else(|| {
                format!(
                    "installed observer report temporary disappeared: {}",
                    path.display()
                )
            })?;
            let modified = metadata.modified().map_err(|error| {
                format!(
                    "cannot read installed observer report timestamp {}: {error}",
                    path.display()
                )
            })?;
            let report_name = name.strip_suffix(".tmp").ok_or_else(|| {
                format!("invalid installed observer report temporary name: {name}")
            })?;
            let report_path = report_directory.join(report_name);
            let lock_path = installed_observer_report_lock_path(&report_path)?;
            let active = observer_report_lock_is_active(&lock_path)?;
            if !active
                && (lock_path.exists()
                    || now.duration_since(modified).unwrap_or_default()
                        >= MAX_STALE_OBSERVER_REPORT_TEMP_AGE)
            {
                fs::remove_file(&path).map_err(|error| {
                    format!(
                        "cannot remove stale installed observer report temporary {}: {error}",
                        path.display()
                    )
                })?;
            }
        } else {
            let report_path = if is_lock {
                let name = name
                    .strip_suffix(OBSERVER_REPORT_LOCK_SUFFIX)
                    .ok_or_else(|| {
                        format!("invalid installed observer report lock name: {name}")
                    })?;
                report_directory.join(name)
            } else {
                path
            };
            if !report_paths.contains(&report_path) {
                report_paths.push(report_path);
            }
        }
    }

    let mut candidates = Vec::with_capacity(report_paths.len());
    for report_path in report_paths {
        let lock_path = installed_observer_report_lock_path(&report_path)?;
        let report_metadata = inspect_observer_report_file(&report_path, "report")?;
        let lock_file = open_existing_observer_report_lock(&lock_path)?;
        let lock_exists = lock_file.is_some();
        let lock_metadata =
            lock_file
                .as_ref()
                .map(File::metadata)
                .transpose()
                .map_err(|error| {
                    format!(
                        "cannot inspect installed observer report lock {}: {error}",
                        lock_path.display()
                    )
                })?;
        let (active, lock_guard) = match lock_file {
            Some(lock_file) => {
                validate_observer_report_lock_file(&lock_file, &lock_path)?;
                match lock_observer_report_file(&lock_file, &lock_path, true)? {
                    true => (false, Some(lock_file)),
                    false => (true, None),
                }
            }
            None => (false, None),
        };
        let metadata = report_metadata.as_ref().or(lock_metadata.as_ref());
        let Some(metadata) = metadata else {
            continue;
        };
        let modified = metadata.modified().map_err(|error| {
            format!(
                "cannot read installed observer report timestamp {}: {error}",
                report_path.display()
            )
        })?;
        candidates.push(ObserverReportCandidate {
            report_path,
            lock_path,
            modified,
            report_exists: report_metadata.is_some(),
            lock_exists,
            active,
            lock_guard,
        });
    }

    // A process that crashed between reserving a report path and starting Java
    // leaves an unlocked sidecar but no report. It is safe to reclaim at once.
    for candidate in &mut candidates {
        if !candidate.report_exists && !candidate.active && candidate.lock_exists {
            fs::remove_file(&candidate.lock_path).map_err(|error| {
                format!(
                    "cannot remove abandoned installed observer report reservation {}: {error}",
                    candidate.lock_path.display()
                )
            })?;
            candidate.lock_exists = false;
            candidate.lock_guard.take();
        }
    }
    candidates.retain(|candidate| candidate.report_exists || candidate.active);
    candidates.sort_by(|first, second| {
        first
            .modified
            .cmp(&second.modified)
            .then_with(|| first.report_path.cmp(&second.report_path))
    });

    let active_count = candidates
        .iter()
        .filter(|candidate| candidate.active)
        .count();
    if active_count > MAX_OBSERVER_REPORTS - 1 {
        return Err(format!(
            "installed observer report capacity is exhausted by {active_count} active launches (limit {})",
            MAX_OBSERVER_REPORTS - 1
        ));
    }
    let mut excess = candidates.len().saturating_sub(MAX_OBSERVER_REPORTS - 1);
    for candidate in &mut candidates {
        if excess == 0 {
            break;
        }
        if candidate.active {
            continue;
        }
        if candidate.report_exists {
            fs::remove_file(&candidate.report_path).map_err(|error| {
                format!(
                    "cannot remove retained installed observer report {}: {error}",
                    candidate.report_path.display()
                )
            })?;
            candidate.report_exists = false;
        }
        if candidate.lock_exists {
            fs::remove_file(&candidate.lock_path).map_err(|error| {
                format!(
                    "cannot remove retained installed observer report lock {}: {error}",
                    candidate.lock_path.display()
                )
            })?;
            candidate.lock_exists = false;
            candidate.lock_guard.take();
        }
        excess -= 1;
    }
    if excess != 0 {
        return Err(format!(
            "installed observer report capacity cannot be reclaimed under {}",
            report_directory.display()
        ));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn inspect_observer_report_file(path: &Path, kind: &str) -> Result<Option<Metadata>, String> {
    let metadata = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => {
            return Err(format!(
                "cannot inspect installed observer report {kind} {}: {error}",
                path.display()
            ));
        }
    };
    if metadata.file_type().is_symlink()
        || !metadata.is_file()
        || metadata.uid() != unsafe { libc::geteuid() }
    {
        return Err(format!(
            "installed observer report {kind} must be a regular file owned by the current user under its private directory: {}",
            path.display()
        ));
    }
    Ok(Some(metadata))
}

#[cfg(target_os = "linux")]
fn open_existing_observer_report_lock(path: &Path) -> Result<Option<File>, String> {
    match OpenOptions::new()
        .read(true)
        .write(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)
    {
        Ok(file) => Ok(Some(file)),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
        Err(error) => Err(format!(
            "cannot open installed observer report lock {}: {error}",
            path.display()
        )),
    }
}

#[cfg(target_os = "linux")]
fn observer_report_lock_is_active(path: &Path) -> Result<bool, String> {
    let Some(file) = open_existing_observer_report_lock(path)? else {
        return Ok(false);
    };
    validate_observer_report_lock_file(&file, path)?;
    lock_observer_report_file(&file, path, true).map(|acquired| !acquired)
}

#[cfg(not(target_os = "linux"))]
fn installed_observer_report_path(
    _game_directory: &Path,
) -> Result<InstalledObserverReportReservation, String> {
    Err("installed Fabric FullJava launch currently requires Linux".into())
}

fn require_eula_acceptance(game_directory: &Path) -> Result<(), String> {
    let eula_path = game_directory.join("eula.txt");
    let eula_bytes = read_regular_file(&eula_path, 16 * 1024, "Minecraft EULA settings")
        .map_err(|error| {
            format!(
                "Minecraft EULA is not accepted in {}. Read Minecraft's EULA and set eula=true yourself; RS-Fabric never changes eula.txt. ({error})",
                eula_path.display()
            )
        })?;
    let eula = parse_properties(&eula_bytes)?;
    if eula.get("eula")?.as_deref() != Some("true") {
        return Err(format!(
            "Minecraft EULA is not accepted in {}. Read Minecraft's EULA and set eula=true yourself; RS-Fabric never changes eula.txt.",
            eula_path.display()
        ));
    }
    Ok(())
}

fn validate_mod_directory_tree(mods_directory: &Path) -> Result<(), String> {
    let root_metadata = match fs::symlink_metadata(mods_directory) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(format!("cannot inspect Mod directory: {error}")),
    };
    if root_metadata.file_type().is_symlink() || !root_metadata.is_dir() {
        return Err(format!(
            "Mod directory must be a real directory without symlinks: {}",
            mods_directory.display()
        ));
    }
    let mut pending = vec![(mods_directory.to_path_buf(), 0_usize)];
    let mut directory_entries = 0_usize;
    while let Some((directory, depth)) = pending.pop() {
        if depth > MAX_MOD_DIRECTORY_DEPTH {
            return Err(format!(
                "Mod directory nesting exceeds the safe path limit of {MAX_MOD_DIRECTORY_DEPTH}: {}",
                directory.display()
            ));
        }
        let entries = fs::read_dir(&directory).map_err(|error| {
            format!("cannot read Mod directory {}: {error}", directory.display())
        })?;
        for entry in entries {
            let entry = entry.map_err(|error| {
                format!(
                    "cannot enumerate Mod directory {}: {error}",
                    directory.display()
                )
            })?;
            increment_directory_entry_count(&mut directory_entries, MAX_MOD_DIRECTORY_ENTRIES)?;
            let path = entry.path();
            let metadata = fs::symlink_metadata(&path)
                .map_err(|error| format!("cannot inspect Mod input {}: {error}", path.display()))?;
            if metadata.file_type().is_symlink() {
                return Err(format!(
                    "Mod input must not be a symbolic link: {}",
                    path.display()
                ));
            }
            if metadata.is_dir() {
                pending.push((path, depth + 1));
            } else if !metadata.is_file() {
                return Err(format!(
                    "Mod input must be a regular file: {}",
                    path.display()
                ));
            }
        }
    }
    Ok(())
}

fn authenticated_v2_readiness_manifest() -> ReadinessProtocolManifest {
    ReadinessProtocolManifest {
        version: ReadinessProtocolVersion::AuthenticatedV2,
        capabilities: vec![
            ReadinessCapability::SessionPath,
            ReadinessCapability::EffectiveProperties,
            ReadinessCapability::AuthenticatedBind,
            ReadinessCapability::ServerSetup,
        ],
    }
}

fn validate_launch_config(config: &FabricLaunchConfig) -> Result<(), String> {
    config.readiness_protocol.validate_for_current_build()?;
    if config.minecraft_version != TARGET_MINECRAFT_VERSION {
        return Err(format!(
            "FULL_JAVA launch requires Minecraft {TARGET_MINECRAFT_VERSION}, got {:?}",
            config.minecraft_version
        ));
    }
    if config.fabric_loader_version.trim().is_empty() || config.fabric_api_version.trim().is_empty()
    {
        return Err(
            "Fabric Loader and Fabric API versions must be pinned in the launch config".into(),
        );
    }
    match config.launch_kind {
        LaunchKind::LoomDevelopment if config.main_class != LOOM_SERVER_LAUNCHER => {
            return Err(format!(
                "development launch requires the Loom server launcher {LOOM_SERVER_LAUNCHER:?}, got {:?}",
                config.main_class
            ));
        }
        LaunchKind::FabricInstaller if config.main_class != FABRIC_SERVER_MAIN => {
            return Err(format!(
                "Fabric Installer launch requires {FABRIC_SERVER_MAIN:?}, got {:?}",
                config.main_class
            ));
        }
        _ => {}
    }
    if config.launch_kind == LaunchKind::FabricInstaller
        && config.readiness_protocol.version != ReadinessProtocolVersion::AuthenticatedV2
    {
        return Err("Fabric Installer launch requires authenticated-v2 readiness".into());
    }
    if config.classpath.is_empty()
        || config.classpath.contains('\0')
        || config
            .jvm_args
            .iter()
            .any(|argument| argument.contains('\0'))
        || config
            .program_args
            .iter()
            .any(|argument| argument.contains('\0'))
    {
        return Err("Fabric launch config contains an empty or invalid JVM launch field".into());
    }
    for argument in &config.program_args {
        if argument == "--" {
            return Err(
                "Fabric launch config cannot terminate options before pinned world arguments"
                    .into(),
            );
        }
        reject_world_root_override(argument)?;
    }
    let expected_agent = (config.launch_kind == LaunchKind::LoomDevelopment)
        .then(|| expected_observer_agent(&config.working_directory))
        .transpose()?;
    let mut has_fabric_server_main = false;
    let mut has_observer_agent = false;
    let mut has_server_environment = false;
    let mut has_loom_config = false;
    for argument in &config.jvm_args {
        if argument == "-Drsfabric.readiness.protocol"
            || argument.starts_with("-Drsfabric.readiness.protocol=")
        {
            return Err(
                "Fabric launch config cannot override the runtime-selected readiness protocol"
                    .into(),
            );
        }
        if argument == "-Dfabric.gameJarPath" || argument.starts_with("-Dfabric.gameJarPath=") {
            return Err(
                "Fabric launch config cannot override the immutable pinned Minecraft server bundle"
                    .into(),
            );
        }
        if argument == "-Dfabric.modsFolder" || argument.starts_with("-Dfabric.modsFolder=") {
            return Err(
                "Fabric launch config cannot override the immutable verified Modpack snapshot"
                    .into(),
            );
        }
        if argument == "-Xrs"
            || argument == "-Xnohup"
            || argument.starts_with("-XX:+ReduceSignalUsage")
            || argument.starts_with("-XX:VMOptionsFile")
            || argument.starts_with("-XX:Flags")
        {
            return Err(format!(
                "Fabric launch config disables or bypasses the JVM shutdown-signal contract: {argument:?}"
            ));
        }
        if matches!(argument.as_str(), "-cp" | "-classpath" | "--class-path")
            || argument.starts_with("-cp=")
            || argument.starts_with("-Duser.dir=")
            || argument.starts_with("-Djava.io.tmpdir=")
        {
            return Err(format!(
                "Fabric launch config attempts to override the selected runtime root or classpath: {argument:?}"
            ));
        }
        if matches!(
            argument.as_str(),
            "-jar" | "-m" | "-p" | "--module" | "--module-path" | "--upgrade-module-path"
        ) || argument.starts_with("-m=")
            || argument.starts_with("-p=")
            || argument.starts_with("--module=")
            || argument.starts_with("--module-path=")
            || argument.starts_with("--upgrade-module-path=")
            || argument == "--source"
            || argument.starts_with("--source=")
            || argument.ends_with(".java")
            || argument.starts_with("-agentlib:")
            || argument.starts_with("-agentpath:")
            || argument.starts_with('@')
        {
            return Err(format!(
                "Fabric launch config attempts to change the Java launcher mode: {argument:?}"
            ));
        }
        if argument.starts_with("-Dfabric.dli.main=") {
            if argument != &format!("-Dfabric.dli.main={FABRIC_SERVER_MAIN}") {
                return Err(format!(
                    "Fabric launch config selects an unexpected server main class: {argument:?}"
                ));
            }
            if has_fabric_server_main {
                return Err("Fabric launch config repeats the DLI main-class option".into());
            }
            has_fabric_server_main = true;
        }
        if argument.starts_with("-Dfabric.dli.main") && !argument.starts_with("-Dfabric.dli.main=")
        {
            return Err(format!(
                "Fabric launch config has a malformed Fabric main-class option: {argument:?}"
            ));
        }
        if let Some(agent) = argument.strip_prefix("-javaagent:") {
            if config.launch_kind == LaunchKind::FabricInstaller {
                return Err(
                    "Fabric Installer config cannot supply Java agents; RS-Fabric supplies its bundled observer"
                        .into(),
                );
            }
            let configured_agent = Path::new(agent).canonicalize().map_err(|error| {
                format!("cannot resolve configured Java agent {agent:?}: {error}")
            })?;
            if Some(configured_agent.as_path()) != expected_agent.as_deref() {
                return Err(format!(
                    "Fabric launch config includes an unexpected Java agent: {}",
                    configured_agent.display()
                ));
            }
            if has_observer_agent {
                return Err("Fabric launch config repeats the post-Mixin observer agent".into());
            }
            has_observer_agent = true;
        }
        if let Some(launch_config) = argument.strip_prefix("-Dfabric.dli.config=") {
            if config.launch_kind == LaunchKind::FabricInstaller {
                return Err("Fabric Installer launch cannot use a Loom DLI config".into());
            }
            let configured_launch = Path::new(launch_config).canonicalize().map_err(|error| {
                format!("cannot resolve Fabric DLI config {launch_config:?}: {error}")
            })?;
            let build_directory = expected_build_directory(&config.working_directory)?;
            let project_directory = build_directory
                .parent()
                .ok_or_else(|| "generated Fabric build has no project parent".to_string())?;
            let expected_launch = project_directory
                .join(".gradle/loom-cache/launch.cfg")
                .canonicalize()
                .map_err(|error| format!("cannot resolve generated Fabric DLI config: {error}"))?;
            if configured_launch != expected_launch || has_loom_config {
                return Err(format!(
                    "Fabric launch config selects an unexpected or duplicate DLI config: {launch_config:?}"
                ));
            }
            has_loom_config = true;
        }
        if argument.starts_with("-Dfabric.dli.")
            && !argument.starts_with("-Dfabric.dli.config=")
            && !argument.starts_with("-Dfabric.dli.env=")
            && !argument.starts_with("-Dfabric.dli.main=")
        {
            return Err(format!(
                "Fabric launch config contains an unsupported Fabric launcher property: {argument:?}"
            ));
        }
        if argument == "-Dfabric.dli.env=server" {
            if has_server_environment {
                return Err("Fabric launch config repeats the DLI environment option".into());
            }
            has_server_environment = true;
            continue;
        }
        if argument.starts_with("-Dfabric.dli.env=") {
            return Err(format!(
                "Fabric launch config requires the server launcher environment: {argument:?}"
            ));
        }
    }
    match config.launch_kind {
        LaunchKind::LoomDevelopment => {
            if !has_fabric_server_main {
                return Err(format!(
                    "Fabric launch config must select {FABRIC_SERVER_MAIN:?} through the Loom launcher"
                ));
            }
            if !has_observer_agent {
                return Err(
                    "Fabric launch config is missing the generated post-Mixin observer agent"
                        .into(),
                );
            }
            if !has_server_environment || !has_loom_config {
                return Err(
                    "Fabric launch config is missing its generated Loom server environment or launch config".into(),
                );
            }
        }
        LaunchKind::FabricInstaller => {
            if has_fabric_server_main
                || has_observer_agent
                || has_server_environment
                || has_loom_config
            {
                return Err("Fabric Installer launch contains a Loom-only JVM argument".into());
            }
            if config.program_args.len() != 1 || config.program_args[0] != "nogui" {
                return Err(
                    "Fabric Installer launch may only add the fixed nogui server argument".into(),
                );
            }
        }
    }
    Ok(())
}

fn server_properties_snapshot_with_input(
    properties_path: &Path,
    readiness_protocol: ReadinessProtocolVersion,
) -> Result<(String, Vec<u8>, [u8; 32], Option<ExpectedServerBind>), String> {
    let properties_bytes = match fs::symlink_metadata(properties_path) {
        Ok(_) => Some(read_regular_file(
            properties_path,
            MAX_PROPERTIES_BYTES,
            "server properties",
        )?),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(error) => {
            return Err(format!(
                "cannot inspect server properties {}: {error}",
                properties_path.display()
            ));
        }
    };
    if properties_bytes.is_none() && readiness_protocol == ReadinessProtocolVersion::AuthenticatedV2
    {
        return Err(
            "authenticated-v2 requires an existing server.properties file to authorize its raw digest"
                .into(),
        );
    }
    let authorized_server_properties_input = properties_bytes.unwrap_or_default();
    let authorized_raw_properties_digest: [u8; 32] =
        Sha256::digest(&authorized_server_properties_input).into();
    let loaded_properties = parse_properties(&authorized_server_properties_input)?;
    let world_name = loaded_properties
        .get("level-name")?
        .unwrap_or_else(|| "world".into());
    let expected_server_bind = if readiness_protocol == ReadinessProtocolVersion::AuthenticatedV2 {
        let configured_address = loaded_properties.get("server-ip")?.unwrap_or_default();
        if configured_address.contains('%') {
            return Err("authenticated-v2 does not support scoped IPv6 server-ip addresses".into());
        }
        let addresses = if configured_address.is_empty() {
            None
        } else {
            let resolved = match configured_address.parse::<IpAddr>() {
                Ok(address) => vec![address],
                Err(_) => {
                    let mut addresses = (configured_address.as_str(), 0)
                        .to_socket_addrs()
                        .map_err(|error| {
                            format!(
                                "authenticated-v2 could not resolve server-ip for independent bind verification: {error}"
                            )
                        })?
                        .take(65)
                        .map(|address| address.ip())
                        .collect::<Vec<_>>();
                    if addresses.len() > 64 {
                        return Err(
                            "authenticated-v2 server-ip resolved to more than 64 addresses".into(),
                        );
                    }
                    addresses.sort_unstable();
                    addresses.dedup();
                    addresses
                }
            };
            if resolved.is_empty() {
                return Err("authenticated-v2 server-ip resolved to no bind addresses".into());
            }
            Some(resolved)
        };
        let port = loaded_properties
            .get("server-port")?
            .unwrap_or_else(|| "25565".into())
            .parse::<u16>()
            .map_err(|error| format!("authenticated-v2 server-port is not a TCP port: {error}"))?;
        Some(ExpectedServerBind { addresses, port })
    } else {
        None
    };
    Ok((
        world_name,
        authorized_server_properties_input,
        authorized_raw_properties_digest,
        expected_server_bind,
    ))
}

fn installed_fabric_classpath_with_pinned_bridge_first(
    manifest_classpath: &str,
    bridge_jar_path: &Path,
) -> Result<String, String> {
    let mut classpath_entries =
        std::env::split_paths(std::ffi::OsStr::new(manifest_classpath)).collect::<Vec<_>>();
    if classpath_entries.len() >= MAX_CLASSPATH_ENTRIES {
        return Err(format!(
            "Fabric Installer classpath plus the RS-Fabric bridge exceeds the {}-entry limit",
            MAX_CLASSPATH_ENTRIES
        ));
    }
    if classpath_entries
        .iter()
        .any(|entry| entry.as_path() == bridge_jar_path)
    {
        return Err("Fabric Installer classpath already contains the RS-Fabric bridge".into());
    }

    // JNI and the M3 Mixin resolve bridge classes through the system classloader, where the
    // first matching classpath entry wins. Keep the pinned bridge ahead of manifest-controlled
    // jars so an earlier duplicate cannot shadow the authorized implementation.
    classpath_entries.insert(0, bridge_jar_path.to_path_buf());
    std::env::join_paths(classpath_entries)
        .map_err(|error| format!("cannot encode Fabric installer runtime classpath: {error}"))?
        .into_string()
        .map_err(|_| "Fabric installer runtime classpath is not valid UTF-8".to_string())
}

#[cfg(test)]
fn server_properties_snapshot(
    properties_path: &Path,
    readiness_protocol: ReadinessProtocolVersion,
) -> Result<(String, [u8; 32], Option<ExpectedServerBind>), String> {
    let (world_name, _bytes, digest, bind) =
        server_properties_snapshot_with_input(properties_path, readiness_protocol)?;
    Ok((world_name, digest, bind))
}

fn expected_build_directory(working_directory: &Path) -> Result<PathBuf, String> {
    let working_directory = working_directory.canonicalize().map_err(|error| {
        format!(
            "cannot resolve generated Fabric working directory {}: {error}",
            working_directory.display()
        )
    })?;
    let phase4_runs = working_directory.parent().ok_or_else(|| {
        "generated Fabric working directory has no phase4-runs parent".to_string()
    })?;
    if phase4_runs.file_name().and_then(|name| name.to_str()) != Some("phase4-runs") {
        return Err(format!(
            "generated Fabric working directory is outside phase4-runs: {}",
            working_directory.display()
        ));
    }
    phase4_runs
        .parent()
        .map(Path::to_path_buf)
        .ok_or_else(|| "generated Fabric phase4-runs directory has no build parent".into())
}

fn expected_observer_agent(working_directory: &Path) -> Result<PathBuf, String> {
    let build_directory = expected_build_directory(working_directory)?;
    build_directory
        .join("libs/rs-fabric-frontend-agent.jar")
        .canonicalize()
        .map_err(|error| format!("cannot resolve generated post-Mixin observer agent: {error}"))
}

fn launch_agent_sha256(path: &Path, description: &str) -> Result<String, String> {
    let bytes = read_regular_file(path, MAX_LAUNCH_AGENT_BYTES, description)?;
    Ok(encode_hex(&Sha256::digest(&bytes)))
}

#[cfg(target_os = "linux")]
fn expected_world_authority_native_agent(working_directory: &Path) -> Result<PathBuf, String> {
    let build_directory = expected_build_directory(working_directory)?;
    build_directory
        .join("libs/librs-fabric-world-authority.so")
        .canonicalize()
        .map_err(|error| format!("cannot resolve generated world authority native agent: {error}"))
}

fn validate_generated_launch_config(
    config_path: &Path,
    config: &FabricLaunchConfig,
    config_bytes: &[u8],
) -> Result<GeneratedLaunchInputs, String> {
    let working_directory = config.working_directory.canonicalize().map_err(|error| {
        format!(
            "cannot resolve generated Fabric working directory {}: {error}",
            config.working_directory.display()
        )
    })?;
    let build_directory = expected_build_directory(&working_directory)?;
    let expected_config = build_directory
        .join("phase4/embedded-runtime.json")
        .canonicalize()
        .map_err(|error| format!("cannot resolve generated Loom launch config: {error}"))?;
    let configured_path = config_path
        .canonicalize()
        .map_err(|error| format!("cannot resolve Fabric launch config path: {error}"))?;
    if configured_path != expected_config {
        return Err(format!(
            "FULL_JAVA requires the Gradle-generated Loom config at {}",
            expected_config.display()
        ));
    }

    let marker_path = working_directory.join(PHASE4_RUN_MARKER);
    let marker_bytes = read_regular_file(
        &marker_path,
        PHASE4_RUN_MARKER_CONTENT.len() as u64 + 2,
        "generated Fabric run marker",
    )?;
    let marker = String::from_utf8(marker_bytes)
        .map_err(|error| format!("generated Fabric run marker is not UTF-8: {error}"))?;
    if marker.trim_end_matches(['\r', '\n']) != PHASE4_RUN_MARKER_CONTENT {
        return Err(format!(
            "generated Fabric run marker has unexpected contents: {}",
            marker_path.display()
        ));
    }

    let mut configured_dli_path = None;
    for argument in &config.jvm_args {
        if let Some(path) = argument.strip_prefix("-Dfabric.dli.config=") {
            configured_dli_path = Some(Path::new(path).canonicalize().map_err(|error| {
                format!("cannot resolve generated Fabric DLI config {path:?}: {error}")
            })?);
            break;
        }
    }
    validate_generated_launch_attestation(
        config,
        config_bytes,
        configured_dli_path.ok_or_else(|| {
            "Fabric launch config is missing its generated Loom launch config".to_string()
        })?,
        &build_directory,
    )
}

fn validate_generated_launch_attestation(
    config: &FabricLaunchConfig,
    config_bytes: &[u8],
    dli_launch_path: PathBuf,
    build_directory: &Path,
) -> Result<GeneratedLaunchInputs, String> {
    let attestation_path = build_directory.join("phase4/embedded-runtime.attestation.json");
    let attestation_bytes = read_regular_file(
        &attestation_path,
        MAX_LAUNCH_ATTESTATION_BYTES,
        "generated Fabric launch attestation",
    )?;
    let attestation: GeneratedLaunchAttestation = serde_json::from_slice(&attestation_bytes)
        .map_err(|error| format!("invalid generated Fabric launch attestation: {error}"))?;

    let config_digest = encode_hex(&Sha256::digest(config_bytes));
    if attestation.embedded_runtime_config_sha256 != config_digest {
        return Err("generated Fabric launch config does not match its build attestation".into());
    }
    let classpath_digest = encode_hex(&Sha256::digest(config.classpath.as_bytes()));
    if attestation.classpath_sha256 != classpath_digest {
        return Err("generated Fabric classpath does not match its build attestation".into());
    }
    let classpath_content_digest =
        classpath_content_sha256(&config.classpath).map_err(|error| {
            format!("cannot verify generated Fabric classpath artifact content: {error}")
        })?;
    if attestation.classpath_content_sha256 != classpath_content_digest {
        return Err(
            "generated Fabric classpath artifact content does not match its build attestation"
                .into(),
        );
    }
    let observer_agent = expected_observer_agent(&config.working_directory)?;
    let observer_agent_digest = launch_agent_sha256(&observer_agent, "post-Mixin observer agent")?;
    if attestation.observer_agent_sha256 != observer_agent_digest {
        return Err(
            "generated post-Mixin observer agent does not match its build attestation".into(),
        );
    }
    #[cfg(target_os = "linux")]
    let world_authority_native_agent_path = Some(expected_world_authority_native_agent(
        &config.working_directory,
    )?);
    #[cfg(not(target_os = "linux"))]
    let world_authority_native_agent_path: Option<PathBuf> = None;
    let world_authority_native_agent_digest = world_authority_native_agent_path
        .as_ref()
        .map(|path| launch_agent_sha256(path, "world authority native agent"))
        .transpose()?;
    if attestation.world_authority_native_agent_sha256 != world_authority_native_agent_digest {
        return Err(
            "generated world authority native agent does not match its build attestation".into(),
        );
    }
    let attested_dli_path = attestation
        .dli_launch_config_path
        .canonicalize()
        .map_err(|error| {
            format!(
                "cannot resolve attested Loom launch config {}: {error}",
                attestation.dli_launch_config_path.display()
            )
        })?;
    if attested_dli_path != dli_launch_path {
        return Err(
            "generated Loom launch config path does not match its build attestation".into(),
        );
    }
    let dli_bytes = read_regular_file(
        &dli_launch_path,
        MAX_LAUNCH_CONFIG_BYTES,
        "generated Loom launch config",
    )?;
    let dli_digest = encode_hex(&Sha256::digest(&dli_bytes));
    if attestation.dli_launch_config_sha256 != dli_digest {
        return Err("generated Loom launch config does not match its build attestation".into());
    }

    Ok(GeneratedLaunchInputs {
        dli_launch_config_bytes: dli_bytes,
        classpath_content_sha256: classpath_content_digest,
        observer_agent_path: observer_agent,
        observer_agent_sha256: observer_agent_digest,
        world_authority_native_agent_path,
        world_authority_native_agent_sha256: world_authority_native_agent_digest,
        pinned_server_jar: None,
        observer_report_lifetime_lock: None,
    })
}
fn classpath_content_sha256(classpath: &str) -> Result<String, String> {
    let entries = std::env::split_paths(std::ffi::OsStr::new(classpath)).collect::<Vec<_>>();
    classpath_content_sha256_for_entries(&entries, &entries)
}

fn classpath_content_sha256_for_entries(
    identity_entries: &[PathBuf],
    content_entries: &[PathBuf],
) -> Result<String, String> {
    if identity_entries.len() != content_entries.len() {
        return Err("classpath identity and content entry counts differ".into());
    }
    let entries = content_entries;
    if entries.is_empty() || entries.len() > MAX_CLASSPATH_ENTRIES {
        return Err(format!(
            "classpath has {} entries; expected 1 to {MAX_CLASSPATH_ENTRIES}",
            entries.len()
        ));
    }

    let mut hasher = Sha256::new();
    hash_field(&mut hasher, b"rs-fabric-classpath-content-v1");
    let mut total_bytes = 0_u64;
    let mut tree_entries = 0_usize;

    for (identity_entry, entry) in identity_entries.iter().zip(entries) {
        let entry_name = identity_entry.to_str().ok_or_else(|| {
            format!(
                "generated classpath entry is not valid UTF-8: {}",
                identity_entry.display()
            )
        })?;
        if entry_name.is_empty() || !identity_entry.is_absolute() || !entry.is_absolute() {
            return Err(format!(
                "generated classpath entries must be nonempty absolute paths: {entry_name:?}"
            ));
        }
        let metadata = fs::symlink_metadata(&entry).map_err(|error| {
            format!(
                "cannot inspect generated classpath entry {}: {error}",
                entry.display()
            )
        })?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "generated classpath entry must not be a symbolic link: {}",
                entry.display()
            ));
        }

        hash_field(&mut hasher, entry_name.as_bytes());
        if metadata.is_file() {
            hash_field(&mut hasher, b"file");
            hash_classpath_file(&entry, &mut hasher, &mut total_bytes)?;
            tree_entries = increment_classpath_entry_count(tree_entries, &entry)?;
            continue;
        }
        if !metadata.is_dir() {
            return Err(format!(
                "generated classpath entry must be a regular file or directory: {}",
                entry.display()
            ));
        }

        hash_field(&mut hasher, b"directory");
        let mut files = Vec::new();
        let mut directories = Vec::new();
        collect_classpath_tree(
            &entry,
            &entry,
            0,
            &mut files,
            &mut directories,
            &mut tree_entries,
        )?;
        files.sort_by(|first, second| compare_classpath_relative_paths(&first.0, &second.0));
        for (relative_path, path) in files {
            hash_field(&mut hasher, relative_path.as_bytes());
            hash_field(&mut hasher, b"file");
            hash_classpath_file(&path, &mut hasher, &mut total_bytes)?;
        }
        for (path, expected) in directories {
            let current = fs::symlink_metadata(&path).map_err(|error| {
                format!(
                    "cannot re-inspect generated classpath directory {}: {error}",
                    path.display()
                )
            })?;
            if current.file_type().is_symlink()
                || !current.is_dir()
                || mod_file_metadata_snapshot(&current) != expected
            {
                return Err(format!(
                    "generated classpath directory changed while fingerprinting: {}",
                    path.display()
                ));
            }
        }
    }

    Ok(encode_hex(&hasher.finalize()))
}

fn compare_classpath_relative_paths(first: &str, second: &str) -> std::cmp::Ordering {
    first.as_bytes().cmp(second.as_bytes())
}

fn collect_classpath_tree(
    root: &Path,
    directory: &Path,
    depth: usize,
    files: &mut Vec<(String, PathBuf)>,
    directories: &mut Vec<(PathBuf, ModFileMetadataSnapshot)>,
    entry_count: &mut usize,
) -> Result<(), String> {
    if depth > MAX_CLASSPATH_DIRECTORY_DEPTH {
        return Err(format!(
            "generated classpath directory nesting exceeds {MAX_CLASSPATH_DIRECTORY_DEPTH}: {}",
            directory.display()
        ));
    }
    let metadata = fs::symlink_metadata(directory).map_err(|error| {
        format!(
            "cannot inspect generated classpath directory {}: {error}",
            directory.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(format!(
            "generated classpath directory must be a real directory: {}",
            directory.display()
        ));
    }
    directories.push((
        directory.to_path_buf(),
        mod_file_metadata_snapshot(&metadata),
    ));

    let read_directory = fs::read_dir(directory).map_err(|error| {
        format!(
            "cannot enumerate generated classpath directory {}: {error}",
            directory.display()
        )
    })?;
    let mut entries = Vec::new();
    for entry in read_directory {
        let entry = entry.map_err(|error| {
            format!(
                "cannot enumerate generated classpath directory {}: {error}",
                directory.display()
            )
        })?;
        *entry_count = increment_classpath_entry_count(*entry_count, directory)?;
        entries.push(entry);
    }
    entries.sort_by_key(|entry| entry.file_name());

    for entry in entries {
        let path = entry.path();
        let metadata = fs::symlink_metadata(&path).map_err(|error| {
            format!(
                "cannot inspect generated classpath artifact {}: {error}",
                path.display()
            )
        })?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "generated classpath tree must not contain symbolic links: {}",
                path.display()
            ));
        }
        if metadata.is_dir() {
            collect_classpath_tree(root, &path, depth + 1, files, directories, entry_count)?;
        } else if metadata.is_file() {
            let relative_path = path
                .strip_prefix(root)
                .map_err(|error| format!("cannot relativize classpath artifact: {error}"))?
                .to_str()
                .ok_or_else(|| {
                    format!(
                        "generated classpath path is not valid UTF-8: {}",
                        path.display()
                    )
                })?
                .replace(std::path::MAIN_SEPARATOR, "/");
            files.push((relative_path, path));
        } else {
            return Err(format!(
                "generated classpath tree contains a non-file entry: {}",
                path.display()
            ));
        }
    }
    Ok(())
}

fn increment_classpath_entry_count(current: usize, path: &Path) -> Result<usize, String> {
    let next = current
        .checked_add(1)
        .ok_or_else(|| "generated classpath entry count overflow".to_string())?;
    if next > MAX_CLASSPATH_TREE_ENTRIES {
        return Err(format!(
            "generated classpath exceeds the {MAX_CLASSPATH_TREE_ENTRIES}-entry limit near {}",
            path.display()
        ));
    }
    Ok(next)
}

fn hash_classpath_file(
    path: &Path,
    hasher: &mut Sha256,
    total_bytes: &mut u64,
) -> Result<(), String> {
    let path_metadata = fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot inspect generated classpath artifact {}: {error}",
            path.display()
        )
    })?;
    if path_metadata.file_type().is_symlink() || !path_metadata.is_file() {
        return Err(format!(
            "generated classpath artifact must be a regular file: {}",
            path.display()
        ));
    }
    let mut file = open_regular_file(path, "generated classpath artifact")?;
    let before = file.metadata().map_err(|error| {
        format!(
            "cannot inspect opened generated classpath artifact {}: {error}",
            path.display()
        )
    })?;
    if mod_file_metadata_snapshot(&before) != mod_file_metadata_snapshot(&path_metadata) {
        return Err(format!(
            "generated classpath artifact changed while opening: {}",
            path.display()
        ));
    }
    if before.len() > MAX_CLASSPATH_FILE_BYTES {
        return Err(format!(
            "generated classpath artifact exceeds the {MAX_CLASSPATH_FILE_BYTES}-byte file limit: {}",
            path.display()
        ));
    }
    *total_bytes = total_bytes
        .checked_add(before.len())
        .ok_or_else(|| "generated classpath byte count overflow".to_string())?;
    if *total_bytes > MAX_CLASSPATH_CONTENT_BYTES {
        return Err(format!(
            "generated classpath exceeds the {MAX_CLASSPATH_CONTENT_BYTES}-byte content limit"
        ));
    }

    hash_field(hasher, &before.len().to_le_bytes());
    let mut bytes_read = 0_u64;
    let mut buffer = [0_u8; 64 * 1024];
    loop {
        let count = file.read(&mut buffer).map_err(|error| {
            format!(
                "cannot hash generated classpath artifact {}: {error}",
                path.display()
            )
        })?;
        if count == 0 {
            break;
        }
        bytes_read = bytes_read
            .checked_add(count as u64)
            .ok_or_else(|| format!("generated classpath size overflow: {}", path.display()))?;
        if bytes_read > before.len() {
            return Err(format!(
                "generated classpath artifact grew while fingerprinting: {}",
                path.display()
            ));
        }
        hasher.update(&buffer[..count]);
    }
    let after = file.metadata().map_err(|error| {
        format!(
            "cannot re-inspect opened generated classpath artifact {}: {error}",
            path.display()
        )
    })?;
    let path_after = fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot re-inspect generated classpath artifact path {}: {error}",
            path.display()
        )
    })?;
    if bytes_read != before.len()
        || mod_file_metadata_snapshot(&after) != mod_file_metadata_snapshot(&before)
        || path_after.file_type().is_symlink()
        || !path_after.is_file()
        || mod_file_metadata_snapshot(&path_after) != mod_file_metadata_snapshot(&before)
    {
        return Err(format!(
            "generated classpath artifact changed while fingerprinting: {}",
            path.display()
        ));
    }
    Ok(())
}

fn reject_world_root_override(argument: &str) -> Result<(), String> {
    let option_name = argument
        .split_once('=')
        .map(|(option, _)| option)
        .unwrap_or(argument);
    if matches!(option_name, "--world" | "--universe" | "--level-name") {
        return Err(format!(
            "Fabric launch config cannot override world authority option {option_name}"
        ));
    }
    Ok(())
}

fn select_startup_mode(_fingerprint: Option<&ModpackFingerprint>) -> StartupMode {
    // Hybrid admission stays absent until runtime and post-Mixin identity are
    // both authenticated against the bytes that the JVM will actually load.
    StartupMode::FullJava
}

fn fingerprint_modpack(
    mods_directory: &Path,
    minecraft_version: &str,
    fabric_loader_version: &str,
    fabric_api_version: &str,
) -> Result<ModpackFingerprint, String> {
    let mut files = Vec::new();
    let mut total_bytes = 0_u64;
    let mut directory_entries = 0_usize;
    match fs::symlink_metadata(mods_directory) {
        Ok(metadata) if metadata.file_type().is_symlink() => {
            return Err(format!(
                "Mod directory must not be a symbolic link: {}",
                mods_directory.display()
            ));
        }
        Ok(metadata) if !metadata.is_dir() => {
            return Err(format!(
                "Mod directory must be a real directory: {}",
                mods_directory.display()
            ));
        }
        Ok(_) => collect_mod_files(
            mods_directory,
            mods_directory,
            0,
            &mut files,
            &mut total_bytes,
            &mut directory_entries,
        )?,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => {
            return Err(format!(
                "cannot inspect Mod directory {}: {error}",
                mods_directory.display()
            ));
        }
    }
    files.sort_by(|first, second| first.relative_path.cmp(&second.relative_path));

    let mut hasher = Sha256::new();
    hash_field(&mut hasher, b"rs-fabric-modpack-fingerprint-v1");
    hash_field(&mut hasher, minecraft_version.as_bytes());
    hash_field(&mut hasher, fabric_loader_version.as_bytes());
    hash_field(&mut hasher, fabric_api_version.as_bytes());
    for file in &files {
        hash_field(&mut hasher, file.relative_path.as_bytes());
        hash_field(&mut hasher, &file.byte_length.to_le_bytes());
        hash_field(&mut hasher, file.sha256.as_bytes());
    }

    Ok(ModpackFingerprint {
        minecraft_version: minecraft_version.to_owned(),
        fabric_loader_version: fabric_loader_version.to_owned(),
        fabric_api_version: fabric_api_version.to_owned(),
        files,
        digest: encode_hex(&hasher.finalize()),
    })
}

fn collect_mod_files(
    root: &Path,
    directory: &Path,
    depth: usize,
    files: &mut Vec<ModFileFingerprint>,
    total_bytes: &mut u64,
    directory_entries: &mut usize,
) -> Result<(), String> {
    if depth > MAX_MOD_DIRECTORY_DEPTH {
        return Err(format!(
            "Mod directory nesting exceeds {MAX_MOD_DIRECTORY_DEPTH}: {}",
            directory.display()
        ));
    }
    let read_directory = fs::read_dir(directory)
        .map_err(|error| format!("cannot read Mod directory {}: {error}", directory.display()))?;
    let mut entries = Vec::new();
    for entry in read_directory {
        let entry = entry.map_err(|error| {
            format!(
                "cannot enumerate Mod directory {}: {error}",
                directory.display()
            )
        })?;
        increment_directory_entry_count(directory_entries, MAX_MOD_DIRECTORY_ENTRIES)?;
        entries.push(entry);
    }
    entries.sort_by_key(|entry| entry.file_name());

    for entry in entries {
        let path = entry.path();
        let metadata = fs::symlink_metadata(&path)
            .map_err(|error| format!("cannot inspect Modpack input {}: {error}", path.display()))?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "Modpack input must not be a symbolic link: {}",
                path.display()
            ));
        }
        if metadata.is_dir() {
            collect_mod_files(
                root,
                &path,
                depth + 1,
                files,
                total_bytes,
                directory_entries,
            )?;
            continue;
        }
        if files.len() >= MAX_MOD_FILES {
            return Err(format!(
                "Modpack exceeds the {MAX_MOD_FILES}-file fingerprint limit"
            ));
        }
        if !metadata.is_file() {
            return Err(format!(
                "Modpack input must be a regular file: {}",
                path.display()
            ));
        }
        let mut file = open_regular_file(&path, "Modpack input")?;
        let opened_metadata = file.metadata().map_err(|error| {
            format!(
                "cannot inspect opened Modpack input {}: {error}",
                path.display()
            )
        })?;
        if mod_file_metadata_snapshot(&opened_metadata) != mod_file_metadata_snapshot(&metadata) {
            return Err(format!(
                "Modpack input changed while fingerprinting: {}",
                path.display()
            ));
        }
        if opened_metadata.len() > MAX_MOD_FILE_BYTES {
            return Err(format!(
                "Modpack input exceeds the per-file limit: {}",
                path.display()
            ));
        }
        *total_bytes = total_bytes
            .checked_add(opened_metadata.len())
            .ok_or_else(|| "Modpack byte count overflow".to_string())?;
        if *total_bytes > MAX_MODPACK_BYTES {
            return Err(format!(
                "Modpack exceeds the {MAX_MODPACK_BYTES}-byte fingerprint limit"
            ));
        }

        let relative_path = path
            .strip_prefix(root)
            .map_err(|error| format!("cannot relativize Modpack input: {error}"))?
            .to_str()
            .ok_or_else(|| format!("Modpack input path is not valid UTF-8: {}", path.display()))?
            .replace(std::path::MAIN_SEPARATOR, "/");
        let mut hasher = Sha256::new();
        let mut buffer = [0_u8; 64 * 1024];
        let mut bytes_read = 0_u64;
        loop {
            let count = file.read(&mut buffer).map_err(|error| {
                format!("cannot hash Modpack input {}: {error}", path.display())
            })?;
            if count == 0 {
                break;
            }
            bytes_read = bytes_read
                .checked_add(count as u64)
                .ok_or_else(|| format!("Modpack input size overflow: {}", path.display()))?;
            if bytes_read > metadata.len() {
                return Err(format!(
                    "Modpack input changed while fingerprinting: {}",
                    path.display()
                ));
            }
            hasher.update(&buffer[..count]);
        }
        let after = file.metadata().map_err(|error| {
            format!(
                "cannot re-inspect Modpack input {}: {error}",
                path.display()
            )
        })?;
        let path_after = fs::symlink_metadata(&path).map_err(|error| {
            format!(
                "cannot re-inspect Modpack input path {}: {error}",
                path.display()
            )
        })?;
        if path_after.file_type().is_symlink()
            || !path_after.is_file()
            || bytes_read != metadata.len()
            || mod_file_metadata_snapshot(&after) != mod_file_metadata_snapshot(&metadata)
            || mod_file_metadata_snapshot(&path_after) != mod_file_metadata_snapshot(&metadata)
        {
            return Err(format!(
                "Modpack input changed while fingerprinting: {}",
                path.display()
            ));
        }
        files.push(ModFileFingerprint {
            relative_path,
            byte_length: bytes_read,
            sha256: encode_hex(&hasher.finalize()),
        });
    }
    Ok(())
}

fn mod_file_metadata_snapshot(metadata: &Metadata) -> ModFileMetadataSnapshot {
    #[cfg(unix)]
    use std::os::unix::fs::MetadataExt;

    ModFileMetadataSnapshot {
        byte_length: metadata.len(),
        modified: metadata.modified().ok(),
        #[cfg(unix)]
        device: metadata.dev(),
        #[cfg(unix)]
        inode: metadata.ino(),
        #[cfg(unix)]
        changed_seconds: metadata.ctime(),
        #[cfg(unix)]
        changed_nanoseconds: metadata.ctime_nsec(),
    }
}

fn increment_directory_entry_count(
    directory_entries: &mut usize,
    limit: usize,
) -> Result<(), String> {
    let next = directory_entries
        .checked_add(1)
        .ok_or_else(|| "Modpack entry count overflow".to_string())?;
    if next > limit {
        return Err(format!(
            "Modpack exceeds the {limit}-entry fingerprint limit"
        ));
    }
    *directory_entries = next;
    Ok(())
}

fn hash_field(hasher: &mut Sha256, bytes: &[u8]) {
    hasher.update((bytes.len() as u64).to_le_bytes());
    hasher.update(bytes);
}

fn encode_hex(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut output = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        output.push(HEX[(byte >> 4) as usize] as char);
        output.push(HEX[(byte & 0x0f) as usize] as char);
    }
    output
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn java17_executable() -> Result<PathBuf, String> {
    let java_home = std::env::var_os("RS_FABRIC_JDK17_HOME")
        .or_else(|| std::env::var_os("JAVA_HOME"))
        .ok_or_else(|| "FULL_JAVA requires RS_FABRIC_JDK17_HOME or JAVA_HOME".to_string())?;
    let executable = PathBuf::from(java_home).join("bin/java");
    let executable = executable
        .canonicalize()
        .map_err(|error| format!("cannot resolve Java 17 executable: {error}"))?;
    if !executable.is_file() {
        return Err(format!(
            "Java executable is not a regular file: {}",
            executable.display()
        ));
    }
    let mut command = Command::new(&executable);
    command.arg("--version");
    clear_java_launcher_injection_environment(&mut command);
    let version = command.output().map_err(|error| {
        format!(
            "cannot run Java executable {}: {error}",
            executable.display()
        )
    })?;
    if !version.status.success() {
        return Err(format!("Java --version exited with {}", version.status));
    }
    let version_text = format!(
        "{}{}",
        String::from_utf8_lossy(&version.stdout),
        String::from_utf8_lossy(&version.stderr)
    );
    let first_line = version_text.lines().next().unwrap_or_default();
    if java_major_version(first_line) != Some(17) {
        return Err(format!(
            "FULL_JAVA requires JDK 17, found {first_line:?} at {}",
            executable.display()
        ));
    }
    Ok(executable)
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
fn java_major_version(version_line: &str) -> Option<u32> {
    version_line.split_whitespace().find_map(|field| {
        let version = field.trim_matches('"');
        let major = version.split('.').next()?;
        if major.is_empty() || !major.bytes().all(|byte| byte.is_ascii_digit()) {
            return None;
        }
        major.parse().ok()
    })
}

fn run_full_java(resolved: ResolvedLaunch) -> Result<LaunchOutcome, String> {
    #[cfg(not(target_os = "linux"))]
    {
        let _ = resolved;
        return Err("FULL_JAVA child lifetime guard currently requires Linux".into());
    }
    #[cfg(target_os = "linux")]
    run_full_java_linux(resolved)
}

#[cfg(target_os = "linux")]
fn run_full_java_linux(resolved: ResolvedLaunch) -> Result<LaunchOutcome, String> {
    let java_executable = java17_executable()?;
    let native_agent = resolved
        .world_authority_native_agent_path
        .as_deref()
        .ok_or_else(|| "FULL_JAVA requires the Linux world-authority native agent".to_string())?;
    let native_agent_sha256 = resolved
        .world_authority_native_agent_sha256
        .as_deref()
        .ok_or_else(|| {
            "generated world authority native agent has no launch attestation".to_string()
        })?;
    let mods_directory = resolved
        .fingerprint
        .as_ref()
        .map(|_| resolved.game_directory.join("mods"));
    let mod_files = resolved
        .fingerprint
        .as_ref()
        .map(|fingerprint| fingerprint.files.as_slice());
    let artifact_snapshot = LaunchArtifactSnapshot::create(LaunchArtifactInputs {
        classpath: &resolved.config.classpath,
        observer_agent: &resolved.observer_agent_path,
        native_agent,
        expected_classpath_sha256: &resolved.classpath_content_sha256,
        expected_observer_sha256: &resolved.observer_agent_sha256,
        expected_native_sha256: native_agent_sha256,
        pinned_server_jar: resolved
            .pinned_server_jar
            .as_ref()
            .map(|(path, digest)| (path.as_path(), digest.as_str())),
        modpack: mods_directory.as_deref().zip(mod_files),
        expected_fabric_api_version: (resolved.config.launch_kind == LaunchKind::FabricInstaller
            && resolved.fingerprint.is_some())
        .then_some(resolved.config.fabric_api_version.as_str()),
    })?;
    verify_full_java_input_snapshots(&resolved)?;
    let startup_inputs = prepare_full_java_startup_inputs(
        &resolved.game_directory,
        artifact_snapshot.native_agent(),
        std::env::var_os("TMPDIR").map(PathBuf::from),
    )?;
    let prepared_world = prepare_world_root(&resolved.game_directory, &resolved.world_name)?;
    let world_authority = WorldAuthorityLease::acquire_prepared(prepared_world)?;
    run_full_java_linux_with_authority(
        resolved,
        &java_executable,
        &startup_inputs,
        &artifact_snapshot,
        world_authority,
        None,
    )
}

#[cfg(target_os = "linux")]
fn run_full_java_linux_with_authority(
    resolved: ResolvedLaunch,
    java_executable: &Path,
    startup_inputs: &FullJavaStartupInputs,
    artifact_snapshot: &LaunchArtifactSnapshot,
    world_authority: WorldAuthorityLease,
    promotion_probe: Option<&Phase8PromotionStartupProbe>,
) -> Result<LaunchOutcome, String> {
    let fingerprint = resolved.fingerprint.as_ref();
    let reason = resolved
        .fingerprint_failure
        .as_deref()
        .map_or("no_exact_verified_hybrid_profile", |_| {
            "fingerprint_unavailable_fail_safe"
        });
    println!(
        "RS_FABRIC_EXECUTION_MODE_SELECTED mode=FULL_JAVA reason={reason} fingerprint={} mod_files={} minecraft={} loader={} fabric_api={}",
        fingerprint.map_or("unavailable", |value| value.digest.as_str()),
        fingerprint.map_or(0, |value| value.files.len()),
        resolved.config.minecraft_version,
        resolved.config.fabric_loader_version,
        resolved.config.fabric_api_version
    );
    if let Some(failure) = &resolved.fingerprint_failure {
        println!("RS_FABRIC_MODPACK_FINGERPRINT_UNAVAILABLE detail={failure:?}");
    }

    let dli_snapshot =
        SealedBytesSnapshot::create(&resolved.dli_launch_config_bytes, "rs-fabric-launch-config")?;
    let properties_snapshot = (resolved.config.readiness_protocol.version
        == ReadinessProtocolVersion::AuthenticatedV2)
        .then(|| {
            SealedBytesSnapshot::create(
                &resolved.authorized_server_properties_input,
                "rs-fabric-server-properties",
            )
        })
        .transpose()?;
    let dli_snapshot_path = dli_snapshot.path();
    let jvm_arguments = jvm_arguments_with_launch_snapshots(
        &resolved.config,
        Some(&dli_snapshot_path),
        artifact_snapshot,
    )?;
    if resolved.config.launch_kind == LaunchKind::FabricInstaller {
        if let Some(report_path) =
            resolved.config.jvm_args.iter().find_map(|argument| {
                argument.strip_prefix(&format!("-D{OBSERVER_OUTPUT_PROPERTY}="))
            })
        {
            try_write_stdout_line(format_args!(
                "RS_FABRIC_CLASS_OBSERVATION_OUTPUT path={report_path}"
            ));
        }
    }
    if promotion_probe.is_some() {
        if resolved.config.readiness_protocol.version != ReadinessProtocolVersion::AuthenticatedV2 {
            return Err("Phase 8 FullJava promotion requires authenticated-v2 readiness".into());
        }
    }
    let mut jvm_arguments = jvm_arguments;
    if let Some(probe) = promotion_probe {
        jvm_arguments.extend([
            "-Drsfabric.phase8.promotionProbe=true".into(),
            format!("-Drsfabric.phase8.promotionToken={}", probe.token),
            format!(
                "-Drsfabric.phase8.promotionExpectedSequence={}",
                probe.expected_sequence
            ),
            format!(
                "-Drsfabric.phase8.promotionExpectedPlayerUuid={}",
                probe.player_uuid
            ),
            format!(
                "-Drsfabric.phase8.promotionExpectedDiamonds={}",
                probe.expected_diamonds
            ),
            format!("-Drsfabric.phase8.promotionWorldId={}", probe.world_id),
            format!(
                "-Drsfabric.phase8.promotionProfileSha256={}",
                probe.profile_sha256
            ),
            format!(
                "-Drsfabric.phase8.promotionLaunchIdentitySha256={}",
                probe.launch_identity_sha256
            ),
        ]);
    }
    let (readiness_reader, readiness_writer) = child_authority_readiness_pipe()?;
    let prepared_world = prepare_world_root(&resolved.game_directory, &resolved.world_name)?;
    if world_authority.world_id() == uuid::Uuid::nil()
        || world_authority.world_root() != prepared_world.world_root()
    {
        return Err("FULL_JAVA authority does not identify the resolved world directory".into());
    }
    world_authority.verify_visible_path()?;
    if promotion_probe.is_some() {
        println!(
            "RS_FABRIC_WORLD_AUTHORITY_REUSED world_id={} root={}",
            world_authority.world_id(),
            world_authority.world_root().display()
        );
    } else {
        println!(
            "RS_FABRIC_WORLD_AUTHORITY_CLAIMED world_id={} root={}",
            world_authority.world_id(),
            world_authority.world_root().display()
        );
    }
    let handoff = world_authority.prepare_child_handoff()?;
    let authority_fd = handoff.descriptor_number();
    println!(
        "RS_FABRIC_WORLD_AUTHORITY_HANDOFF_READY fd={} path={}",
        authority_fd,
        handoff.descriptor_path().display()
    );

    let readiness_fd = readiness_writer.as_raw_fd();
    let dli_config_fd = dli_snapshot.descriptor_number();
    let properties_fd = properties_snapshot
        .as_ref()
        .map(SealedBytesSnapshot::descriptor_number);
    let launch_snapshot_lock_fd = artifact_snapshot.lifetime_lock_descriptor()?;
    let mut agent_options = format!("{authority_fd},{readiness_fd},{dli_config_fd}");
    let mut inherited_fds = vec![readiness_fd, dli_config_fd, launch_snapshot_lock_fd];
    if let Some(report_lock) = resolved._observer_report_lifetime_lock.as_ref() {
        // The Java observer publishes its final report from a shutdown hook.
        // Inherit the reservation lock into that child so supervisor death
        // cannot make the reaper mistake an in-progress report for an orphan.
        inherited_fds.push(report_lock.as_raw_fd());
    }
    let mut arguments = Vec::new();
    if resolved.config.readiness_protocol.version == ReadinessProtocolVersion::AuthenticatedV2 {
        agent_options.push_str(&format!(
            ",{}",
            encode_hex(&resolved.authorized_raw_properties_digest)
        ));
        let properties_fd = properties_fd.ok_or_else(|| {
            "authenticated-v2 requires an immutable server.properties snapshot".to_string()
        })?;
        agent_options.push_str(&format!(",{properties_fd}"));
        inherited_fds.push(properties_fd);
        arguments.push(format!(
            "-Drsfabric.serverPropertiesInputFd={properties_fd}"
        ));
    }
    let (lifecycle_reader, lifecycle_writer) = if promotion_probe.is_some() {
        let (reader, writer) = phase8::child_lifecycle_evidence_pipe()?;
        let descriptor = writer.as_raw_fd();
        agent_options.push_str(&format!(",{descriptor}"));
        inherited_fds.push(descriptor);
        (Some(reader), Some(writer))
    } else {
        (None, None)
    };
    agent_options.push_str(&format!(",snapshot_fd={launch_snapshot_lock_fd}"));
    arguments.push(format!(
        "-agentpath:{}={agent_options}",
        startup_inputs.native_agent
    ));
    arguments.extend(jvm_arguments);
    arguments.push(format!(
        "-Drsfabric.readiness.protocol={}",
        resolved.config.readiness_protocol.version.config_value()
    ));
    arguments.extend([
        format!("-Duser.dir={}", startup_inputs.universe),
        format!("-Djava.io.tmpdir={}", startup_inputs.temporary_directory),
        format!("-Drsfabric.worldAuthority.fd={authority_fd}"),
        "-cp".into(),
        artifact_snapshot.classpath().to_owned(),
        resolved.config.main_class.clone(),
    ]);
    arguments.extend(resolved.config.program_args.iter().cloned());
    arguments.extend([
        format!("--universe={}", startup_inputs.universe),
        format!("--world={}", resolved.world_name),
    ]);

    let mut command = Command::new(&java_executable);
    command
        .args(arguments)
        .current_dir(&resolved.game_directory);
    clear_java_launcher_injection_environment(&mut command);
    if let Some(probe) = promotion_probe {
        command
            .env("RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA", "1")
            .env("RS_FABRIC_PHASE8_WORLD_ID", probe.world_id.to_string())
            .env("RS_FABRIC_PHASE8_PROFILE_SHA256", &probe.profile_sha256)
            .env(
                "RS_FABRIC_PHASE8_LAUNCH_IDENTITY_SHA256",
                &probe.launch_identity_sha256,
            );
    }
    command
        .stdin(Stdio::inherit())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    if let Some(probe) = promotion_probe {
        verify_full_java_input_snapshots(&resolved)?;
        phase8::verify_phase8_promotion_profile_snapshot(&resolved, &probe.profile_sha256)?;
    } else {
        verify_full_java_input_snapshots(&resolved)?;
    }
    let child_world_authority = WorldAuthorityLease::inherit_from_descriptor(
        handoff.descriptor_number(),
        world_authority.world_root().to_path_buf(),
        world_authority.world_id(),
    )?;
    let (child_guard, readers) = spawn_child_with_readers(
        readiness_reader,
        child_world_authority,
        |child_world_authority| {
            child_world_authority.spawn_child_with_inherited_fds(
                &mut command,
                &handoff,
                &inherited_fds,
            )
        },
    )?;
    drop(handoff);
    drop(readiness_writer);
    drop(lifecycle_writer);
    let mut lifecycle_monitor = lifecycle_reader
        .zip(promotion_probe)
        .map(|(reader, probe)| phase8::Phase8FullJavaLifecycleMonitor::new(reader, probe));
    let stdout_reader = readers.stdout;
    let stderr_reader = readers.stderr;
    let readiness_reader = readers.readiness;
    let readiness_reader_running = readers.readiness_running;
    let mut server_ready = false;
    let mut stdout = std::io::stdout().lock();
    let mut stderr = std::io::stderr().lock();
    let mut readiness = match resolved.config.readiness_protocol.version {
        ReadinessProtocolVersion::LegacyV1 => FullJavaReadinessDetector::new(),
        ReadinessProtocolVersion::AuthenticatedV2 => {
            FullJavaReadinessDetector::authenticated_v2(resolved.authorized_raw_properties_digest)
        }
    };
    let mut child = child_guard;
    try_write_stdout_line(format_args!(
        "RS_FABRIC_FULL_JAVA_LAUNCH_STARTED pid={}",
        child.id()
    ));
    let supervised = supervise_full_java_child(
        &mut child,
        &mut stdout,
        &mut stderr,
        &mut readiness,
        &mut server_ready,
        resolved.expected_server_bind,
        request_full_java_graceful_shutdown,
        CHILD_GRACEFUL_STOP_TIMEOUT,
        Child::try_wait,
        lifecycle_monitor.as_mut(),
    );
    readiness_reader_running.store(false, Ordering::Release);
    drop(stdout);
    drop(stderr);
    // Dropping JoinHandle detaches a reader that is still blocked by a descendant
    // holding the inherited pipe. The supervisor process exit closes its read end.
    drop(stdout_reader);
    drop(stderr_reader);
    drop(readiness_reader);
    let (status, authenticated_v2_failure, lifecycle_evidence_bytes) = supervised?;
    if let Some(error) = authenticated_v2_failure {
        return Err(format!(
            "FULL_JAVA authenticated-v2 readiness stream failed; Java child was gracefully stopped and reaped: {error}"
        ));
    }
    let effective_properties_receipt = readiness.properties_receipt();
    if let Some(receipt) = effective_properties_receipt {
        println!(
            "RS_FABRIC_EFFECTIVE_PROPERTIES_RECEIPT_ACCEPTED protocol=authenticated-v2 loaded_digest={} authorized_raw_digest={}",
            encode_hex(&receipt.loaded_properties_digest),
            encode_hex(&receipt.raw_server_properties_digest),
        );
    }
    let child_exit_code = status.code().unwrap_or(1);
    let exit_code = if server_ready {
        child_exit_code
    } else {
        try_write_stderr_line(format_args!(
            "RS_FABRIC_FULL_JAVA_SERVER_NEVER_READY child_exit_code={child_exit_code} {}",
            readiness.diagnostics()
        ));
        if status.success() {
            1
        } else {
            child_exit_code
        }
    };
    if let Some(probe) = promotion_probe {
        let bytes = lifecycle_evidence_bytes.ok_or_else(|| {
            "Phase 8 FullJava lifecycle evidence reader is unavailable".to_string()
        })?;
        let evidence = crate::phase8_lifecycle_evidence::decode_full_java(&bytes)?;
        if evidence.world.world_id != probe.world_id
            || evidence.player.world_id != probe.world_id
            || evidence.world.profile_sha256 != probe.profile_sha256
            || evidence.player.profile_sha256 != probe.profile_sha256
            || evidence.world.rust_event_sequence != probe.expected_sequence
            || evidence.world.mod_state != format!("phase8-promotion:{}", probe.token)
            || evidence.player.player_uuid != probe.player_uuid
            || evidence.player.diamond_count != probe.expected_diamonds
        {
            return Err(format!(
                "Phase 8 FullJava lifecycle evidence did not match the saved Hybrid state: {evidence:?}"
            ));
        }
        println!(
            "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_RESTORED world_id={} sequence={} player_uuid={} diamonds={}",
            evidence.world.world_id,
            evidence.world.rust_event_sequence,
            evidence.player.player_uuid,
            evidence.player.diamond_count
        );
        if exit_code != 0 {
            return Err(format!(
                "Phase 8 FullJava stopped with exit code {exit_code} after lifecycle proof"
            ));
        }
    }
    try_write_stdout_line(format_args!(
        "RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code={exit_code}"
    ));
    Ok(LaunchOutcome::FullJava {
        exit_code,
        effective_properties_receipt,
    })
}

#[cfg(target_os = "linux")]
fn jvm_arguments_with_launch_snapshots(
    config: &FabricLaunchConfig,
    dli_snapshot_path: Option<&Path>,
    artifacts: &LaunchArtifactSnapshot,
) -> Result<Vec<String>, String> {
    let observer_agent_path = artifacts.observer_agent().to_str().ok_or_else(|| {
        format!(
            "private post-Mixin observer agent snapshot path is not valid UTF-8: {}",
            artifacts.observer_agent().display()
        )
    })?;
    if config.launch_kind == LaunchKind::FabricInstaller {
        let server_jar_path = artifacts
            .pinned_server_jar()
            .ok_or_else(|| {
                "Fabric Installer launch has no immutable pinned server.jar snapshot".to_string()
            })?
            .to_str()
            .ok_or_else(|| {
                "pinned Minecraft server bundle snapshot path is not valid UTF-8".to_string()
            })?;
        let mods_directory = artifacts
            .mods_directory()
            .ok_or_else(|| {
                "Fabric Installer launch has no immutable verified Modpack snapshot".to_string()
            })?
            .to_str()
            .ok_or_else(|| "verified Modpack snapshot path is not valid UTF-8".to_string())?;
        let mut arguments = Vec::with_capacity(config.jvm_args.len() + 3);
        arguments.push(format!("-javaagent:{observer_agent_path}"));
        arguments.push(format!("-Dfabric.gameJarPath={server_jar_path}"));
        arguments.extend(config.jvm_args.iter().cloned());
        arguments.push(format!("-Dfabric.modsFolder={mods_directory}"));
        return Ok(arguments);
    }
    let dli_snapshot_path = dli_snapshot_path.ok_or_else(|| {
        "Loom launch snapshot path is required for a development launch".to_string()
    })?;
    let snapshot_path = dli_snapshot_path.to_str().ok_or_else(|| {
        format!(
            "private Loom config snapshot path is not valid UTF-8: {}",
            dli_snapshot_path.display()
        )
    })?;
    let mut matches = 0;
    let mut agent_matches = 0;
    let arguments = config
        .jvm_args
        .iter()
        .map(|argument| {
            if argument.starts_with("-Dfabric.dli.config=") {
                matches += 1;
                Ok(format!("-Dfabric.dli.config={snapshot_path}"))
            } else if argument.starts_with("-javaagent:") {
                agent_matches += 1;
                Ok(format!("-javaagent:{observer_agent_path}"))
            } else {
                Ok(argument.clone())
            }
        })
        .collect::<Result<Vec<_>, String>>()?;
    if matches != 1 {
        return Err(format!(
            "expected one attested Loom config argument, found {matches}"
        ));
    }
    if agent_matches != 1 {
        return Err(format!(
            "expected exactly one attested post-Mixin observer agent argument, found {agent_matches}"
        ));
    }
    Ok(arguments)
}

#[cfg(target_os = "linux")]
fn verify_full_java_input_snapshots(resolved: &ResolvedLaunch) -> Result<(), String> {
    let current_classpath = classpath_content_sha256(&resolved.config.classpath)?;
    if current_classpath != resolved.classpath_content_sha256 {
        return Err("FULL_JAVA classpath artifacts changed before Java launch".into());
    }
    if launch_agent_sha256(&resolved.observer_agent_path, "post-Mixin observer agent")?
        != resolved.observer_agent_sha256
    {
        return Err("post-Mixin observer agent changed before Java launch".into());
    }
    let native_agent_path = resolved
        .world_authority_native_agent_path
        .as_deref()
        .ok_or_else(|| "FULL_JAVA world-authority native agent is unavailable".to_string())?;
    let native_agent_sha256 = resolved
        .world_authority_native_agent_sha256
        .as_deref()
        .ok_or_else(|| "FULL_JAVA world-authority native agent has no pinned digest".to_string())?;
    if launch_agent_sha256(native_agent_path, "world authority native agent")?
        != native_agent_sha256
    {
        return Err("world authority native agent changed before Java launch".into());
    }
    if let Some((server_jar, expected_sha256)) = &resolved.pinned_server_jar {
        let bytes = read_regular_file(
            server_jar,
            64 * 1024 * 1024,
            "Mojang Minecraft server bundle",
        )?;
        if encode_hex(&Sha256::digest(&bytes)) != *expected_sha256 {
            return Err("Mojang server.jar changed before Java launch".into());
        }
    }
    let mods_directory = resolved.game_directory.join("mods");
    validate_mod_directory_tree(&mods_directory)?;
    if let Some(expected) = &resolved.fingerprint {
        let current = fingerprint_modpack(
            &mods_directory,
            &resolved.config.minecraft_version,
            &resolved.config.fabric_loader_version,
            &resolved.config.fabric_api_version,
        )?;
        if current.digest != expected.digest {
            return Err(
                "Modpack files changed after selection; refusing to launch a different profile"
                    .into(),
            );
        }
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn supervise_full_java_child(
    child: &mut ChildAuthorityGuard,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    readiness: &mut FullJavaReadinessDetector,
    server_ready: &mut bool,
    expected_server_bind: Option<ExpectedServerBind>,
    mut request_shutdown: impl FnMut(&Child) -> Result<(), String>,
    graceful_shutdown_timeout: Duration,
    mut try_wait: impl FnMut(&mut Child) -> std::io::Result<Option<ExitStatus>>,
    mut lifecycle_monitor: Option<&mut phase8::Phase8FullJavaLifecycleMonitor>,
) -> Result<(ExitStatus, Option<String>, Option<Vec<u8>>), String> {
    let mut authenticated_v2_failure = None;
    let mut supervisor_failure = None;
    let mut shutdown_request_error = None;
    let mut child_shutdown_requested = false;
    let mut shutdown_started = None;
    let status = loop {
        let shutdown_signals = SUPERVISOR_SHUTDOWN_SIGNALS.load(Ordering::SeqCst);
        if shutdown_signals > 0 {
            supervisor_failure.get_or_insert_with(|| {
                "FULL_JAVA supervisor received a shutdown signal".to_string()
            });
            shutdown_started.get_or_insert_with(Instant::now);
        }
        if shutdown_signals > 1 {
            supervisor_failure.get_or_insert_with(|| {
                "repeated shutdown signal received; forcing FULL_JAVA child exit".to_string()
            });
            let status = child.force_stop_reap_and_quarantine_authority();
            try_write_stderr_line(format_args!(
                "RS_FABRIC_FULL_JAVA_WORLD_AUTHORITY_QUARANTINED reason=forced_child_termination release=parent_exit"
            ));
            break status;
        }
        match child
            .output_receiver()
            .recv_timeout(Duration::from_millis(50))
        {
            Ok(chunk) => {
                let lifecycle_ready = lifecycle_monitor
                    .as_deref()
                    .is_none_or(phase8::Phase8FullJavaLifecycleMonitor::is_complete);
                relay_full_java_child_output_with_gate(
                    chunk,
                    stdout,
                    stderr,
                    readiness,
                    server_ready,
                    lifecycle_ready,
                );
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => thread::sleep(Duration::from_millis(50)),
        }

        if readiness.authenticated_v2_failure.is_none()
            && readiness.authenticated_v2_startup_stop_requested()
        {
            readiness.authenticated_v2_failure =
                Some("authenticated-v2 Java startup requested a stop".to_owned());
        }

        if let Some(monitor) = lifecycle_monitor.as_deref_mut() {
            let was_complete = monitor.is_complete();
            match monitor.poll() {
                Ok(true) if !was_complete => {
                    let _ = writeln!(
                        stdout,
                        "RS_FABRIC_PHASE8_PROMOTION_LIFECYCLE_PROOF_VERIFIED"
                    );
                    let _ = stdout.flush();
                }
                Ok(_) => {}
                Err(error) => {
                    if supervisor_failure.is_none() {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_PHASE8_PROMOTION_LIFECYCLE_PROOF_REJECTED detail={error}"
                        ));
                        supervisor_failure = Some(error);
                    }
                }
            }
        }

        if readiness.authenticated_v2_failure.is_none()
            && readiness.authenticated_v2_terminal_ready()
        {
            if let Some(receipt) = readiness.bind_receipt() {
                if !readiness.bind_verified() {
                    let verification = expected_server_bind
                        .as_ref()
                        .ok_or_else(|| {
                            "authenticated-v2 bind receipt has no authorized endpoint snapshot"
                                .to_owned()
                        })
                        .and_then(|expected| {
                            verify_full_java_server_listener(child.id(), expected, receipt)
                        });
                    match verification {
                        Ok(()) => {
                            readiness.mark_bind_verified();
                            if lifecycle_monitor
                                .as_deref()
                                .is_none_or(phase8::Phase8FullJavaLifecycleMonitor::is_complete)
                            {
                                mark_full_java_server_ready(readiness, server_ready, stdout);
                            }
                        }
                        Err(error) => {
                            let failure =
                                format!("FULL_JAVA authenticated bind proof failed: {error}");
                            try_write_stderr_line(format_args!(
                                "RS_FABRIC_FULL_JAVA_READINESS_REJECTED detail={failure}"
                            ));
                            readiness.authenticated_v2_failure = Some(failure);
                        }
                    }
                }
            }
        }

        if readiness.is_ready()
            && lifecycle_monitor
                .as_deref()
                .is_none_or(phase8::Phase8FullJavaLifecycleMonitor::is_complete)
        {
            mark_full_java_server_ready(readiness, server_ready, stdout);
        }

        if authenticated_v2_failure.is_none() {
            if let Some(error) = readiness.authenticated_v2_failure() {
                authenticated_v2_failure = Some(error.to_owned());
            }
        }

        if !child_shutdown_requested
            && (authenticated_v2_failure.is_some() || supervisor_failure.is_some())
        {
            shutdown_started.get_or_insert_with(Instant::now);
            match request_shutdown(child.child()) {
                Ok(()) => {
                    child_shutdown_requested = true;
                    shutdown_request_error = None;
                }
                Err(error) => {
                    if shutdown_request_error.as_deref() != Some(error.as_str()) {
                        try_write_stderr_line(format_args!(
                            "RS_FABRIC_FULL_JAVA_GRACEFUL_SHUTDOWN_RETRY error={error}"
                        ));
                    }
                    shutdown_request_error = Some(error);
                }
            }
        }

        if shutdown_started
            .is_some_and(|started: Instant| started.elapsed() >= graceful_shutdown_timeout)
        {
            try_write_stderr_line(format_args!(
                "RS_FABRIC_FULL_JAVA_GRACEFUL_SHUTDOWN_TIMEOUT action=force-stop world_authority=held"
            ));
            let status = child.force_stop_reap_and_quarantine_authority();
            try_write_stderr_line(format_args!(
                "RS_FABRIC_FULL_JAVA_WORLD_AUTHORITY_QUARANTINED reason=forced_child_termination release=parent_exit"
            ));
            break status;
        }

        match try_wait(child.child_mut()) {
            Ok(Some(status)) => {
                child.mark_reaped();
                break status;
            }
            Ok(None) => {}
            Err(error) => {
                // Keep the lease until the OS confirms exit and reap; a persistent wait error
                // blocks the supervisor rather than exposing the world to a second writer.
                if supervisor_failure.is_none() {
                    let failure = format!("cannot inspect FULL_JAVA child status: {error}");
                    try_write_stderr_line(format_args!(
                        "RS_FABRIC_FULL_JAVA_CHILD_STATUS_RETRY error={failure}"
                    ));
                    supervisor_failure = Some(failure);
                }
            }
        }
    };

    // A fork+exec descendant may intentionally outlive the JVM and keep the
    // captured stdout/stderr pipe open. Drain a bounded tail after the JVM exits,
    // then let the caller detach any blocked readers.
    let output_drain_deadline = Instant::now() + Duration::from_millis(250);
    while Instant::now() < output_drain_deadline {
        let remaining = output_drain_deadline.saturating_duration_since(Instant::now());
        match child.output_receiver().recv_timeout(remaining) {
            Ok(chunk) => {
                let lifecycle_ready = lifecycle_monitor
                    .as_deref()
                    .is_none_or(phase8::Phase8FullJavaLifecycleMonitor::is_complete);
                relay_full_java_child_output_with_gate(
                    chunk,
                    stdout,
                    stderr,
                    readiness,
                    server_ready,
                    lifecycle_ready,
                );
                if authenticated_v2_failure.is_none() {
                    authenticated_v2_failure =
                        readiness.authenticated_v2_failure().map(str::to_owned);
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout | mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }

    let lifecycle_evidence = lifecycle_monitor
        .as_deref_mut()
        .map(phase8::Phase8FullJavaLifecycleMonitor::finish_after_child_exit)
        .transpose()?;

    // Keep the parent lease through the child's graceful save, exit, reap, and
    // bounded output tail. The guard reaps the child during unwinding.
    child.release_authority_after_reap()?;
    if let Some(error) = supervisor_failure {
        return Err(format!("{error}; Java child was stopped and reaped"));
    }
    if let Some(error) = shutdown_request_error {
        return Err(format!(
            "Java child exited and was reaped after graceful shutdown request failure: {error}"
        ));
    }
    Ok((status, authenticated_v2_failure, lifecycle_evidence))
}

#[cfg(target_os = "linux")]
fn request_full_java_graceful_shutdown(child: &Child) -> Result<(), String> {
    let pid = libc::pid_t::try_from(child.id())
        .map_err(|error| format!("FULL_JAVA child PID cannot be represented: {error}"))?;
    // SIGTERM enters HotSpot's shutdown path, which invokes Minecraft's save and
    // stop hooks. The launch validator rejects JVM flags that disable this contract.
    if unsafe { libc::kill(pid, libc::SIGTERM) } == -1 {
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() != Some(libc::ESRCH) {
            return Err(format!(
                "cannot request graceful shutdown from FULL_JAVA child: {error}"
            ));
        }
    }
    Ok(())
}

#[cfg(target_os = "linux")]
#[cfg(test)]
fn relay_full_java_child_output(
    chunk: ChildOutputChunk,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    readiness: &mut FullJavaReadinessDetector,
    server_ready: &mut bool,
) {
    relay_full_java_child_output_with_gate(chunk, stdout, stderr, readiness, server_ready, true);
}

#[cfg(target_os = "linux")]
fn relay_full_java_child_output_with_gate(
    chunk: ChildOutputChunk,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    readiness: &mut FullJavaReadinessDetector,
    server_ready: &mut bool,
    allow_ready_marker: bool,
) {
    match chunk.stream {
        ChildOutputStream::Stdout => {
            let _ = stdout.write_all(&chunk.bytes);
            let _ = stdout.flush();
            readiness.observe(ChildOutputStream::Stdout, &chunk.bytes);
        }
        ChildOutputStream::Stderr => {
            let _ = stderr.write_all(&chunk.bytes);
            let _ = stderr.flush();
        }
        ChildOutputStream::AuthorityReadiness => {
            for record in readiness.observe_authority_readiness(&chunk.bytes) {
                let _ = writeln!(
                    stdout,
                    "RS_FABRIC_FULL_JAVA_AUTHORITY_READINESS record={record}"
                );
                let _ = stdout.flush();
            }
        }
        ChildOutputStream::AuthorityReadinessEof => {
            readiness.finish_authority_readiness();
        }
    }
    if matches!(chunk.stream, ChildOutputStream::Stderr) {
        readiness.observe(ChildOutputStream::Stderr, &chunk.bytes);
    }
    if allow_ready_marker {
        mark_full_java_server_ready(readiness, server_ready, stdout);
    }
}

#[cfg(target_os = "linux")]
fn mark_full_java_server_ready(
    readiness: &FullJavaReadinessDetector,
    server_ready: &mut bool,
    stdout: &mut impl Write,
) {
    if !*server_ready && readiness.is_ready() {
        *server_ready = true;
        let _ = writeln!(stdout, "RS_FABRIC_FULL_JAVA_SERVER_READY");
        let _ = stdout.flush();
    }
}

#[cfg(target_os = "linux")]
#[derive(Debug, Eq, PartialEq)]
struct ProcTcpListener {
    inode: u64,
    family: u8,
    address: [u8; 16],
    port: u16,
}

#[cfg(target_os = "linux")]
fn authenticated_bind_address_matches(
    expected: &ExpectedServerBind,
    endpoint: crate::readiness_protocol::AuthenticatedV2BindReceipt,
) -> bool {
    match expected.addresses.as_deref() {
        None => match endpoint.family {
            4 => endpoint.address[..4].iter().all(|byte| *byte == 0),
            6 => endpoint.address.iter().all(|byte| *byte == 0),
            _ => false,
        },
        Some(addresses) => addresses.iter().any(|address| match address {
            IpAddr::V4(address) => {
                (endpoint.family == 4
                    && endpoint.address[..4] == address.octets()
                    && endpoint.address[4..].iter().all(|byte| *byte == 0))
                    || (endpoint.family == 6
                        && endpoint.address[..10].iter().all(|byte| *byte == 0)
                        && endpoint.address[10..12] == [0xff, 0xff]
                        && endpoint.address[12..] == address.octets())
            }
            IpAddr::V6(address) => {
                (endpoint.family == 6 && endpoint.address == address.octets())
                    || (endpoint.family == 4
                        && address.to_ipv4_mapped().is_some_and(|mapped| {
                            endpoint.address[..4] == mapped.octets()
                                && endpoint.address[4..].iter().all(|byte| *byte == 0)
                        }))
            }
        }),
    }
}

#[cfg(target_os = "linux")]
fn verify_full_java_server_listener(
    child_pid: u32,
    expected: &ExpectedServerBind,
    endpoint: crate::readiness_protocol::AuthenticatedV2BindReceipt,
) -> Result<(), String> {
    if endpoint.socket_inode == 0
        || endpoint.port == 0
        || (expected.port != 0 && endpoint.port != expected.port)
    {
        return Err(format!(
            "authenticated bind endpoint has an invalid inode or port for configured server-port={}: {:?}",
            expected.port, endpoint
        ));
    }
    if !authenticated_bind_address_matches(expected, endpoint) {
        return Err(format!(
            "authenticated bind endpoint differs from configured server-ip={:?}: {:?}",
            expected.addresses, endpoint
        ));
    }

    let descriptor_directory = PathBuf::from(format!("/proc/{child_pid}/fd"));
    let descriptors = fs::read_dir(&descriptor_directory).map_err(|error| {
        format!(
            "cannot inspect FULL_JAVA child socket descriptors {}: {error}",
            descriptor_directory.display()
        )
    })?;
    let mut owned_socket_inodes = std::collections::HashSet::new();
    for (index, descriptor) in descriptors.enumerate() {
        if index >= 65_536 {
            return Err(
                "FULL_JAVA child descriptor inventory exceeded its 65536-entry limit".into(),
            );
        }
        let descriptor = descriptor.map_err(|error| {
            format!("cannot enumerate FULL_JAVA child socket descriptors: {error}")
        })?;
        let target = match fs::read_link(descriptor.path()) {
            Ok(target) => target,
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => {
                return Err(format!(
                    "cannot read FULL_JAVA child descriptor {}: {error}",
                    descriptor.path().display()
                ));
            }
        };
        if let Some(inode_text) = target.to_str().and_then(|target| {
            target
                .strip_prefix("socket:[")
                .and_then(|target| target.strip_suffix(']'))
        }) {
            let inode = inode_text.parse::<u64>().map_err(|error| {
                format!("FULL_JAVA child has a malformed socket descriptor target: {error}")
            })?;
            owned_socket_inodes.insert(inode);
        }
    }

    let network_directory = PathBuf::from(format!("/proc/{child_pid}/net"));
    let tcp_path = network_directory.join("tcp");
    let tcp_table = read_proc_tcp_table(&tcp_path).map_err(|error| {
        format!(
            "cannot inspect FULL_JAVA child TCP table {}: {error}",
            tcp_path.display()
        )
    })?;
    let mut listeners = parse_proc_tcp_listeners(&tcp_table, 4)?;
    let tcp6_path = network_directory.join("tcp6");
    match read_proc_tcp_table(&tcp6_path) {
        Ok(tcp6_table) => listeners.extend(parse_proc_tcp_listeners(&tcp6_table, 6)?),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => {
            return Err(format!(
                "cannot inspect FULL_JAVA child IPv6 TCP table {}: {error}",
                tcp6_path.display()
            ));
        }
    }

    if listeners.iter().any(|listener| {
        listener.inode == endpoint.socket_inode
            && owned_socket_inodes.contains(&listener.inode)
            && listener.family == endpoint.family
            && listener.address == endpoint.address
            && listener.port == endpoint.port
    }) {
        return Ok(());
    }
    let child_listeners = listeners
        .iter()
        .filter(|listener| owned_socket_inodes.contains(&listener.inode))
        .collect::<Vec<_>>();
    Err(format!(
        "FULL_JAVA child did not retain authenticated listening socket inode {} at family {} endpoint {:?}:{}; child_listeners={child_listeners:?}",
        endpoint.socket_inode, endpoint.family, endpoint.address, endpoint.port
    ))
}

#[cfg(target_os = "linux")]
fn read_proc_tcp_table(path: &Path) -> std::io::Result<String> {
    let mut bytes = Vec::new();
    fs::File::open(path)?
        .take(MAX_PROC_TCP_TABLE_BYTES + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() as u64 > MAX_PROC_TCP_TABLE_BYTES {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            format!("TCP table exceeded the {MAX_PROC_TCP_TABLE_BYTES}-byte inspection limit"),
        ));
    }
    String::from_utf8(bytes)
        .map_err(|error| std::io::Error::new(std::io::ErrorKind::InvalidData, error))
}

#[cfg(target_os = "linux")]
fn parse_proc_tcp_listeners(contents: &str, family: u8) -> Result<Vec<ProcTcpListener>, String> {
    let mut listeners = Vec::new();
    for (line_number, line) in contents.lines().enumerate().skip(1) {
        let fields = line.split_ascii_whitespace().collect::<Vec<_>>();
        if fields.len() < 10 || fields[3] != "0A" {
            continue;
        }
        let (address, port) = fields[1]
            .split_once(':')
            .ok_or_else(|| format!("malformed Linux TCP socket row at line {}", line_number + 1))?;
        let address = decode_proc_tcp_address(address, family).ok_or_else(|| {
            format!(
                "malformed Linux TCP socket address at line {}",
                line_number + 1
            )
        })?;
        let port = u16::from_str_radix(port, 16).map_err(|error| {
            format!(
                "malformed Linux TCP socket port at line {}: {error}",
                line_number + 1
            )
        })?;
        let inode = fields[9].parse::<u64>().map_err(|error| {
            format!(
                "malformed Linux TCP socket inode at line {}: {error}",
                line_number + 1
            )
        })?;
        listeners.push(ProcTcpListener {
            inode,
            family,
            address,
            port,
        });
    }
    Ok(listeners)
}

#[cfg(target_os = "linux")]
fn decode_proc_tcp_address(encoded: &str, family: u8) -> Option<[u8; 16]> {
    let mut address = [0_u8; 16];
    match family {
        4 if encoded.len() == 8 => {
            let native_word = u32::from_str_radix(encoded, 16).ok()?;
            address[..4].copy_from_slice(&native_word.to_ne_bytes());
            Some(address)
        }
        6 if encoded.len() == 32 => {
            for (index, word) in encoded.as_bytes().chunks_exact(8).enumerate() {
                let word = std::str::from_utf8(word).ok()?;
                let native_word = u32::from_str_radix(word, 16).ok()?;
                address[index * 4..index * 4 + 4].copy_from_slice(&native_word.to_ne_bytes());
            }
            Some(address)
        }
        _ => None,
    }
}

#[cfg(all(target_os = "linux", test))]
fn forward_child_authority_readiness(
    reader: File,
    sender: mpsc::SyncSender<ChildOutputChunk>,
    running: Arc<AtomicBool>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || drain_child_authority_readiness(reader, sender, running))
}

#[cfg(target_os = "linux")]
fn drain_child_authority_readiness(
    mut reader: File,
    sender: mpsc::SyncSender<ChildOutputChunk>,
    running: Arc<AtomicBool>,
) {
    let mut bytes = [0_u8; 16];
    while running.load(Ordering::Acquire) {
        match std::io::Read::read(&mut reader, &mut bytes) {
            Ok(0) => {
                let _ = sender.send(ChildOutputChunk {
                    stream: ChildOutputStream::AuthorityReadinessEof,
                    bytes: Vec::new(),
                });
                break;
            }
            Ok(length) => {
                if sender
                    .send(ChildOutputChunk {
                        stream: ChildOutputStream::AuthorityReadiness,
                        bytes: bytes[..length].to_vec(),
                    })
                    .is_err()
                {
                    break;
                }
            }
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(10));
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => {}
            Err(_) => {
                let _ = sender.send(ChildOutputChunk {
                    stream: ChildOutputStream::AuthorityReadiness,
                    bytes: vec![0],
                });
                break;
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn drain_child_output<R>(
    stream: ChildOutputStream,
    mut reader: R,
    sender: mpsc::SyncSender<ChildOutputChunk>,
) where
    R: std::io::Read,
{
    let mut bytes = [0_u8; 16 * 1024];
    loop {
        match std::io::Read::read(&mut reader, &mut bytes) {
            Ok(0) => break,
            Ok(length) => {
                if sender
                    .send(ChildOutputChunk {
                        stream,
                        bytes: bytes[..length].to_vec(),
                    })
                    .is_err()
                {
                    break;
                }
            }
            Err(error) => {
                let name = match stream {
                    ChildOutputStream::Stdout => "stdout",
                    ChildOutputStream::Stderr => "stderr",
                    ChildOutputStream::AuthorityReadiness => "authority-readiness",
                    ChildOutputStream::AuthorityReadinessEof => "authority-readiness-eof",
                };
                let _ = sender.send(ChildOutputChunk {
                    stream,
                    bytes: format!(
                        "RS_FABRIC_FULL_JAVA_OUTPUT_READ_FAILED stream={name} error={error}\n"
                    )
                    .into_bytes(),
                });
                break;
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn is_full_java_server_ready_line(line: &str) -> bool {
    line.contains("(Minecraft) Done (") && line.contains("For help, type")
}

fn clear_java_launcher_injection_environment(command: &mut Command) {
    // These variables inject options before the validated argument vector.
    command
        .env_remove("JDK_JAVA_OPTIONS")
        .env_remove("JAVA_TOOL_OPTIONS")
        .env_remove("_JAVA_OPTIONS");

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    {
        #[cfg(target_os = "linux")]
        let dynamic_loader_prefix = "LD_";
        #[cfg(target_os = "macos")]
        let dynamic_loader_prefix = "DYLD_";
        #[cfg(target_os = "linux")]
        command
            .env_remove("LD_PRELOAD")
            .env_remove("LD_AUDIT")
            .env_remove("LD_LIBRARY_PATH");
        #[cfg(target_os = "macos")]
        command
            .env_remove("DYLD_INSERT_LIBRARIES")
            .env_remove("DYLD_LIBRARY_PATH");
        for (name, _) in std::env::vars_os() {
            if name.to_string_lossy().starts_with(dynamic_loader_prefix) {
                command.env_remove(name);
            }
        }
    }

    #[cfg(target_os = "windows")]
    {
        // Windows includes PATH directories in the standard DLL search order.
        // The Java executable is absolute, and its required JDK DLLs are next
        // to it; do not pass untrusted search directories into the JVM.
        command.env_remove("PATH");
        for (name, _) in std::env::vars_os() {
            if name.to_string_lossy().eq_ignore_ascii_case("PATH") {
                command.env_remove(name);
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn temporary_directory_with_setting(
    game_directory: &Path,
    configured_directory: Option<PathBuf>,
) -> Result<String, String> {
    let path = configured_directory.unwrap_or_else(|| game_directory.join(".rs-fabric-tmp"));
    if !path.is_absolute() {
        return Err(format!("TMPDIR must be absolute: {}", path.display()));
    }
    path.to_str()
        .ok_or_else(|| format!("TMPDIR path is not valid UTF-8: {}", path.display()))?;
    fs::create_dir_all(&path)
        .map_err(|error| format!("cannot prepare TMPDIR {}: {error}", path.display()))?;
    let canonical_path = path
        .canonicalize()
        .map_err(|error| format!("cannot resolve TMPDIR {}: {error}", path.display()))?;
    canonical_path.to_str().map(str::to_owned).ok_or_else(|| {
        format!(
            "resolved TMPDIR path is not valid UTF-8: {}",
            canonical_path.display()
        )
    })
}

#[cfg(target_os = "linux")]
fn prepare_full_java_startup_inputs(
    game_directory: &Path,
    native_agent: &Path,
    configured_temp_directory: Option<PathBuf>,
) -> Result<FullJavaStartupInputs, String> {
    let universe = game_directory.to_str().ok_or_else(|| {
        format!(
            "Fabric game directory is not valid UTF-8: {}",
            game_directory.display()
        )
    })?;
    let temporary_directory =
        temporary_directory_with_setting(game_directory, configured_temp_directory)?;
    let native_agent = native_agent.to_str().ok_or_else(|| {
        format!(
            "generated world authority native agent path is not valid UTF-8: {}",
            native_agent.display()
        )
    })?;
    if native_agent.contains('=') {
        return Err("generated world authority native agent path cannot contain '='".into());
    }
    Ok(FullJavaStartupInputs {
        universe: universe.to_owned(),
        temporary_directory,
        native_agent: native_agent.to_owned(),
    })
}

#[cfg(test)]
mod tests {
    use std::{
        fs,
        path::{Path, PathBuf},
        sync::{
            atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering},
            Arc,
        },
        thread,
        time::{Duration, Instant},
    };

    use crate::test_support::TestDirectory;

    use super::classpath_content_sha256_for_entries;
    #[cfg(target_os = "linux")]
    use super::expected_world_authority_native_agent;
    #[cfg(all(target_os = "linux", feature = "jvm-callback"))]
    use super::forward_m3_supervised_stdin;
    #[cfg(unix)]
    use super::java17_executable;
    use super::{
        authenticated_v2_readiness_manifest, classpath_content_sha256,
        clear_java_launcher_injection_environment, compare_classpath_relative_paths, encode_hex,
        expected_observer_agent, fingerprint_modpack, increment_directory_entry_count,
        installed_fabric_classpath_with_pinned_bridge_first, java_major_version,
        launch_agent_sha256, require_eula_acceptance, resolve_launch, select_and_launch,
        select_startup_mode, server_properties_snapshot, validate_generated_launch_config,
        validate_launch_config, verify_m3_player_session_server_properties_snapshot,
        FabricLaunchConfig, GeneratedLaunchAttestation, LaunchKind, ModpackFingerprint,
        ReadinessProtocolManifest, ReadinessProtocolVersion, ResolvedLaunch, StartupMode,
        FABRIC_SERVER_MAIN, LOOM_SERVER_LAUNCHER, PHASE4_RUN_MARKER, PHASE4_RUN_MARKER_CONTENT,
    };
    #[cfg(target_os = "linux")]
    use super::{
        installed_observer_report_lock_path, reap_installed_observer_reports,
        reserve_installed_observer_report_path_at, CHILD_GRACEFUL_STOP_TIMEOUT,
        OBSERVER_REPORT_NAME_PREFIX,
    };
    #[cfg(all(target_os = "linux", feature = "jvm-callback"))]
    use super::{
        m3_supervisor_jvm_signal_readiness_pipe, read_m3_supervisor_jvm_signal_readiness,
        M3JvmSignalReadiness,
    };

    #[cfg(target_os = "linux")]
    use super::child_supervisor::drain_unwind_output_batch;

    #[cfg(target_os = "linux")]
    use super::phase8::supervise_phase8_hybrid_worker;
    #[cfg(target_os = "linux")]
    use super::phase8::Phase8FullJavaLifecycleMonitor;

    use sha2::{Digest, Sha256};

    #[cfg(all(target_os = "linux", feature = "jvm-callback"))]
    #[test]
    fn supervised_stdin_relay_forwards_console_input_in_order() {
        let mut forwarded = Vec::new();
        forward_m3_supervised_stdin(std::io::Cursor::new(&b"list\nstop\n"[..]), &mut forwarded);
        assert_eq!(forwarded, b"list\nstop\n");
    }

    #[cfg(all(target_os = "linux", feature = "jvm-callback"))]
    #[test]
    fn m3_supervisor_readiness_pipe_holds_sigquit_until_jvm_signal_handlers_are_ready() {
        use std::io::Write;

        let (mut reader, writer) = m3_supervisor_jvm_signal_readiness_pipe().unwrap();
        assert_eq!(
            read_m3_supervisor_jvm_signal_readiness(&mut reader).unwrap(),
            M3JvmSignalReadiness::Pending
        );
        let mut writer = fs::File::from(writer);
        writer.write_all(&[1]).unwrap();
        writer.flush().unwrap();
        assert_eq!(
            read_m3_supervisor_jvm_signal_readiness(&mut reader).unwrap(),
            M3JvmSignalReadiness::Ready
        );
        drop(writer);
        assert_eq!(
            read_m3_supervisor_jvm_signal_readiness(&mut reader).unwrap(),
            M3JvmSignalReadiness::Closed
        );
    }

    #[cfg(target_os = "linux")]
    fn phase8_lifecycle_probe() -> Phase8PromotionStartupProbe {
        Phase8PromotionStartupProbe {
            token: "token-1".into(),
            launch_identity_sha256:
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".into(),
            profile_sha256: "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                .into(),
            world_id: uuid::Uuid::parse_str("00000000-0000-4000-8000-000000000001").unwrap(),
            expected_sequence: 41,
            player_uuid: uuid::Uuid::parse_str("00000000-0000-4000-8000-000000000002").unwrap(),
            expected_diamonds: 3,
        }
    }

    #[cfg(target_os = "linux")]
    fn phase8_lifecycle_pipe() -> (fs::File, std::os::unix::net::UnixStream) {
        use std::os::fd::OwnedFd;

        let (reader, writer) = std::os::unix::net::UnixStream::pair().unwrap();
        reader.set_nonblocking(true).unwrap();
        let reader_fd: OwnedFd = reader.into();
        (fs::File::from(reader_fd), writer)
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn phase8_full_java_readiness_waits_for_matching_world_and_player_restore_records() {
        use crate::phase8_lifecycle_evidence::{
            encode_restored_player, encode_restored_world, RestoredPlayerEvidence,
            RestoredWorldEvidence,
        };
        use std::io::Write;

        let probe = phase8_lifecycle_probe();
        let (reader, mut writer) = phase8_lifecycle_pipe();
        let mut monitor = Phase8FullJavaLifecycleMonitor::new(reader, &probe);
        let world = encode_restored_world(&RestoredWorldEvidence {
            world_id: probe.world_id,
            profile_sha256: probe.profile_sha256.clone(),
            rust_event_sequence: probe.expected_sequence,
            mod_state: format!("phase8-promotion:{}", probe.token),
        })
        .unwrap();
        let player = encode_restored_player(&RestoredPlayerEvidence {
            world_id: probe.world_id,
            profile_sha256: probe.profile_sha256.clone(),
            player_uuid: probe.player_uuid,
            diamond_count: probe.expected_diamonds,
        })
        .unwrap();

        writer.write_all(&world).unwrap();
        assert!(!monitor.poll().unwrap());
        assert!(!monitor.is_complete());

        writer.write_all(&player).unwrap();
        assert!(monitor.poll().unwrap());
        assert!(monitor.is_complete());
        drop(writer);

        let evidence = monitor.finish_after_child_exit().unwrap();
        assert_eq!(evidence, [world, player].concat());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn phase8_full_java_readiness_rejects_mismatched_state_and_trailing_records() {
        use crate::phase8_lifecycle_evidence::{
            encode_restored_player, encode_restored_world, RestoredPlayerEvidence,
            RestoredWorldEvidence,
        };
        use std::io::Write;

        let probe = phase8_lifecycle_probe();
        let (reader, mut writer) = phase8_lifecycle_pipe();
        let mut mismatched = Phase8FullJavaLifecycleMonitor::new(reader, &probe);
        let world = encode_restored_world(&RestoredWorldEvidence {
            world_id: probe.world_id,
            profile_sha256: probe.profile_sha256.clone(),
            rust_event_sequence: probe.expected_sequence,
            mod_state: format!("phase8-promotion:{}", probe.token),
        })
        .unwrap();
        let wrong_player = encode_restored_player(&RestoredPlayerEvidence {
            world_id: probe.world_id,
            profile_sha256: probe.profile_sha256.clone(),
            player_uuid: probe.player_uuid,
            diamond_count: probe.expected_diamonds - 1,
        })
        .unwrap();
        writer
            .write_all(&[world.clone(), wrong_player].concat())
            .unwrap();
        assert!(mismatched
            .poll()
            .unwrap_err()
            .contains("did not match the saved Hybrid state"));
        drop(writer);

        let (reader, mut writer) = phase8_lifecycle_pipe();
        let mut trailing = Phase8FullJavaLifecycleMonitor::new(reader, &probe);
        let player = encode_restored_player(&RestoredPlayerEvidence {
            world_id: probe.world_id,
            profile_sha256: probe.profile_sha256,
            player_uuid: probe.player_uuid,
            diamond_count: probe.expected_diamonds,
        })
        .unwrap();
        writer.write_all(&[world, player].concat()).unwrap();
        assert!(trailing.poll().unwrap());
        writer.write_all(b"unexpected").unwrap();
        assert!(trailing.poll().unwrap_err().contains("trailing bytes"));
    }

    #[test]
    fn server_properties_snapshot_hashes_the_exact_bytes_used_for_world_selection() {
        let directory = TestDirectory::new("execution-profile-test");
        let properties_path = directory.path().join("server.properties");
        let bytes = b"# world\nlevel\\u002dname=phase8\\u002dworld\n";
        fs::write(&properties_path, bytes).unwrap();

        let (world_name, digest, expected_bind) =
            server_properties_snapshot(&properties_path, ReadinessProtocolVersion::LegacyV1)
                .unwrap();

        assert_eq!(world_name, "phase8-world");
        assert_eq!(digest, <[u8; 32]>::from(Sha256::digest(bytes)));
        assert_eq!(expected_bind, None);
    }

    #[test]
    fn authenticated_v2_requires_raw_server_properties_before_world_resolution() {
        let directory = TestDirectory::new("execution-profile-test");
        let properties_path = directory.path().join("server.properties");

        let error =
            server_properties_snapshot(&properties_path, ReadinessProtocolVersion::AuthenticatedV2)
                .unwrap_err();

        assert!(
            error.contains("requires an existing server.properties"),
            "{error}"
        );
        assert!(!properties_path.exists());
    }

    #[test]
    fn authenticated_v2_pins_numeric_bind_endpoint_without_collapsing_mapped_ipv6() {
        let directory = TestDirectory::new("execution-profile-test");
        let properties_path = directory.path().join("server.properties");
        fs::write(
            &properties_path,
            b"level-name=world\nserver-ip=::ffff:127.0.0.1\nserver-port=0\n",
        )
        .unwrap();

        let (_, _, endpoint) =
            server_properties_snapshot(&properties_path, ReadinessProtocolVersion::AuthenticatedV2)
                .unwrap();

        assert_eq!(
            endpoint,
            Some(super::ExpectedServerBind {
                addresses: Some(vec!["::ffff:127.0.0.1".parse().unwrap()]),
                port: 0,
            })
        );
    }

    #[test]
    fn authenticated_v2_rejects_scoped_ipv6_before_world_resolution() {
        let directory = TestDirectory::new("execution-profile-test");
        let properties_path = directory.path().join("server.properties");
        fs::write(
            &properties_path,
            b"level-name=world\nserver-ip=fe80::1%lo\nserver-port=25565\n",
        )
        .unwrap();

        let error =
            server_properties_snapshot(&properties_path, ReadinessProtocolVersion::AuthenticatedV2)
                .unwrap_err();

        assert!(error.contains("does not support scoped IPv6"), "{error}");
        assert!(!directory.path().join("world").exists());
    }

    #[test]
    fn authenticated_v2_resolves_hostname_bind_candidates_before_world_selection() {
        let directory = TestDirectory::new("execution-profile-test");
        let properties_path = directory.path().join("server.properties");
        fs::write(
            &properties_path,
            b"level-name=world\nserver-ip=localhost\nserver-port=25565\n",
        )
        .unwrap();

        let (_, _, endpoint) =
            server_properties_snapshot(&properties_path, ReadinessProtocolVersion::AuthenticatedV2)
                .unwrap();
        let addresses = endpoint.unwrap().addresses.unwrap();

        assert!(!addresses.is_empty());
        assert!(addresses.iter().any(|address| address.is_loopback()));
        assert!(addresses.len() <= 64);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn proc_tcp_listener_parser_preserves_ipv4_and_ipv6_address_bytes() {
        use super::{decode_proc_tcp_address, parse_proc_tcp_listeners};

        assert_eq!(
            decode_proc_tcp_address("0100007F", 4).unwrap(),
            [127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]
        );
        let localhost_v6 = std::net::Ipv6Addr::LOCALHOST.octets();
        let encoded_v6 = localhost_v6
            .chunks_exact(4)
            .map(|word| format!("{:08X}", u32::from_ne_bytes(word.try_into().unwrap())))
            .collect::<String>();
        assert_eq!(
            decode_proc_tcp_address(&encoded_v6, 6).unwrap(),
            localhost_v6
        );

        let listeners = parse_proc_tcp_listeners(
            "sl local_address rem_address st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n0: 0100007F:63DD 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 42\n",
            4,
        )
        .unwrap();
        assert_eq!(listeners.len(), 1);
        assert_eq!(listeners[0].inode, 42);
        assert_eq!(listeners[0].family, 4);
        assert_eq!(listeners[0].port, 25_565);
        assert_eq!(listeners[0].address[..4], [127, 0, 0, 1]);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authenticated_bind_preserves_ipv4_mapped_ipv6_while_matching_ipv4_configuration() {
        use std::net::{IpAddr, Ipv4Addr};

        use super::ExpectedServerBind;
        use crate::readiness_protocol::AuthenticatedV2BindReceipt;

        let expected = ExpectedServerBind {
            addresses: Some(vec![IpAddr::V4(Ipv4Addr::LOCALHOST)]),
            port: 25_565,
        };
        let receipt = AuthenticatedV2BindReceipt {
            family: 6,
            port: 25_565,
            address: "::ffff:127.0.0.1"
                .parse::<std::net::Ipv6Addr>()
                .unwrap()
                .octets(),
            socket_inode: 42,
        };

        assert!(super::authenticated_bind_address_matches(
            &expected, receipt
        ));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authenticated_bind_accepts_java_normalized_ipv4_for_mapped_ipv6_configuration() {
        use std::net::{IpAddr, Ipv4Addr};

        use super::ExpectedServerBind;
        use crate::readiness_protocol::AuthenticatedV2BindReceipt;

        let expected = ExpectedServerBind {
            addresses: Some(vec!["::ffff:127.0.0.1".parse::<IpAddr>().unwrap()]),
            port: 25_565,
        };
        let mut address = [0; 16];
        address[..4].copy_from_slice(&Ipv4Addr::LOCALHOST.octets());
        let receipt = AuthenticatedV2BindReceipt {
            family: 4,
            port: 25_565,
            address,
            socket_inode: 42,
        };

        assert!(super::authenticated_bind_address_matches(
            &expected, receipt
        ));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authenticated_bind_verification_requires_the_child_owned_kernel_listener() {
        use std::{
            net::{Ipv4Addr, TcpListener},
            os::fd::AsRawFd,
        };

        use super::{verify_full_java_server_listener, ExpectedServerBind};
        use crate::readiness_protocol::AuthenticatedV2BindReceipt;

        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let address = listener.local_addr().unwrap();
        let target = fs::read_link(format!("/proc/self/fd/{}", listener.as_raw_fd())).unwrap();
        let inode = target
            .to_str()
            .unwrap()
            .strip_prefix("socket:[")
            .unwrap()
            .strip_suffix(']')
            .unwrap()
            .parse::<u64>()
            .unwrap();
        let mut address_bytes = [0; 16];
        address_bytes[..4].copy_from_slice(&Ipv4Addr::LOCALHOST.octets());
        let receipt = AuthenticatedV2BindReceipt {
            family: 4,
            port: address.port(),
            address: address_bytes,
            socket_inode: inode,
        };
        let expected = ExpectedServerBind {
            addresses: Some(vec![Ipv4Addr::LOCALHOST.into()]),
            port: address.port(),
        };

        verify_full_java_server_listener(std::process::id(), &expected, receipt).unwrap();

        let mut wrong_inode = receipt;
        wrong_inode.socket_inode ^= 1_u64 << 63;
        assert!(
            verify_full_java_server_listener(std::process::id(), &expected, wrong_inode).is_err()
        );
        let wrong_port = ExpectedServerBind {
            port: address.port().wrapping_add(1),
            ..expected.clone()
        };
        assert!(
            verify_full_java_server_listener(std::process::id(), &wrong_port, receipt).is_err()
        );
        let mut wrong_address = receipt;
        wrong_address.address[3] = 2;
        assert!(
            verify_full_java_server_listener(std::process::id(), &expected, wrong_address).is_err()
        );
    }

    #[cfg(target_os = "linux")]
    const UNLISTED_PLATFORM_LOADER_ENV: &str = "LD_TEST_UNLISTED";
    #[cfg(target_os = "macos")]
    const UNLISTED_PLATFORM_LOADER_ENV: &str = "DYLD_TEST_UNLISTED";

    #[test]
    fn java_child_environment_removes_launcher_and_platform_loader_injection_variables() {
        let mut command = std::process::Command::new("java");
        command
            .env("JDK_JAVA_OPTIONS", "-Drsfabric.hostile.jdkJavaOptions=true")
            .env(
                "JAVA_TOOL_OPTIONS",
                "-Drsfabric.hostile.javaToolOptions=true",
            )
            .env("_JAVA_OPTIONS", "-Drsfabric.hostile.underscoreOptions=true");
        #[cfg(target_os = "linux")]
        command
            .env("LD_PRELOAD", "/untrusted/hostile.so")
            .env("LD_AUDIT", "/untrusted/hostile-audit.so")
            .env("LD_LIBRARY_PATH", "/untrusted/hostile-libs");
        #[cfg(target_os = "macos")]
        command
            .env("DYLD_INSERT_LIBRARIES", "/untrusted/hostile.dylib")
            .env("DYLD_LIBRARY_PATH", "/untrusted/hostile-libs");
        #[cfg(target_os = "windows")]
        command.env("PATH", "C:\\untrusted");
        clear_java_launcher_injection_environment(&mut command);

        for name in ["JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"] {
            assert!(command
                .get_envs()
                .any(|(key, value)| key == std::ffi::OsStr::new(name) && value.is_none()));
        }
        #[cfg(target_os = "linux")]
        for name in ["LD_PRELOAD", "LD_AUDIT", "LD_LIBRARY_PATH"] {
            assert!(command
                .get_envs()
                .any(|(key, value)| key == std::ffi::OsStr::new(name) && value.is_none()));
        }
        #[cfg(target_os = "macos")]
        for name in ["DYLD_INSERT_LIBRARIES", "DYLD_LIBRARY_PATH"] {
            assert!(command
                .get_envs()
                .any(|(key, value)| key == std::ffi::OsStr::new(name) && value.is_none()));
        }
        #[cfg(target_os = "windows")]
        assert!(command.get_envs().any(|(key, value)| {
            key.to_string_lossy().eq_ignore_ascii_case("PATH") && value.is_none()
        }));
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn java_child_environment_removes_unlisted_platform_loader_variables() {
        let output = std::process::Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "execution_profile::tests::java_child_environment_removes_unlisted_platform_loader_variable_child",
                "--nocapture",
            ])
            .env("RS_FABRIC_TEST_PLATFORM_LOADER_ENV_CHILD", "1")
            .env(UNLISTED_PLATFORM_LOADER_ENV, "sentinel")
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "child platform-loader environment test failed: stdout={} stderr={}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }

    #[cfg(any(target_os = "linux", target_os = "macos"))]
    #[test]
    fn java_child_environment_removes_unlisted_platform_loader_variable_child() {
        if std::env::var_os("RS_FABRIC_TEST_PLATFORM_LOADER_ENV_CHILD").is_none() {
            return;
        }
        assert_eq!(
            std::env::var_os(UNLISTED_PLATFORM_LOADER_ENV).as_deref(),
            Some(std::ffi::OsStr::new("sentinel"))
        );
        let mut command = std::process::Command::new("java");
        clear_java_launcher_injection_environment(&mut command);
        assert!(command.get_envs().any(|(key, value)| {
            key == std::ffi::OsStr::new(UNLISTED_PLATFORM_LOADER_ENV) && value.is_none()
        }));
    }

    #[cfg(target_os = "linux")]
    use super::{
        child_authority_readiness_pipe, forward_child_authority_readiness,
        is_full_java_server_ready_line, jvm_arguments_with_launch_snapshots,
        mark_full_java_server_ready, prepare_full_java_startup_inputs,
        relay_full_java_child_output, request_full_java_graceful_shutdown,
        spawn_child_with_readers, supervise_full_java_child, ChildAuthorityGuard, ChildOutputChunk,
        ChildOutputStream, FullJavaReadinessDetector, LaunchArtifactInputs, LaunchArtifactSnapshot,
        Phase8PromotionStartupProbe, SealedBytesSnapshot,
    };

    #[cfg(target_os = "linux")]
    use crate::readiness_protocol::{
        encode_authenticated_v2_bind_payload, encode_authenticated_v2_properties_payload,
        AUTHENTICATED_V2_MAGIC,
    };

    #[cfg(target_os = "linux")]
    #[test]
    fn spawned_child_is_stopped_and_reaped_when_reader_attachment_fails() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{process::Stdio, time::Instant};

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/reader-attachment").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let ready_marker = directory.path().join("reader-child-ready");
        let saved_marker = world_root.join("reader-attachment-save.marker");
        let child_pid = AtomicU64::new(0);
        let (readiness, _readiness_writer) = child_authority_readiness_pipe().unwrap();
        let result = spawn_child_with_readers(readiness, world_authority, |_| {
            let child = std::process::Command::new("/bin/bash")
                .arg("-c")
                .arg(
                    "trap 'printf saved > \"$RS_FABRIC_TEST_READER_SAVE_MARKER\"; exit 0' TERM; printf ready > \"$RS_FABRIC_TEST_READER_READY_MARKER\"; while :; do sleep 1; done",
                )
                .env("RS_FABRIC_TEST_READER_READY_MARKER", &ready_marker)
                .env("RS_FABRIC_TEST_READER_SAVE_MARKER", &saved_marker)
                .stdout(Stdio::null())
                .stderr(Stdio::piped())
                .spawn()
                .map_err(|error| format!("cannot launch regression child: {error}"))?;
            child_pid.store(u64::from(child.id()), Ordering::SeqCst);
            let ready_deadline = Instant::now() + Duration::from_secs(2);
            while !ready_marker.exists() && Instant::now() < ready_deadline {
                thread::sleep(Duration::from_millis(5));
            }
            Ok(child)
        });
        let error = match result {
            Err(error) => error,
            Ok(_) => panic!("a child without captured stdout unexpectedly attached readers"),
        };

        assert!(
            error.contains("spawned child was stopped and reaped"),
            "unexpected error: {error}"
        );
        assert_eq!(
            fs::read_to_string(&saved_marker).unwrap(),
            "saved",
            "reader attachment failure skipped the child's graceful save hook"
        );
        let pid = child_pid.load(Ordering::SeqCst);
        assert_ne!(pid, 0, "regression child was not started");
        let mut status = 0;
        // SAFETY: waitpid only probes the already-reaped child PID recorded by
        // this test; WNOHANG prevents blocking if cleanup regresses.
        let wait_result = unsafe { libc::waitpid(pid as libc::pid_t, &mut status, libc::WNOHANG) };
        assert_eq!(wait_result, -1, "child remained waitable after cleanup");
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD),
            "spawned child was not reaped by the supervisor"
        );
        let reacquired = WorldAuthorityLease::acquire(&world_root)
            .expect("reader attachment failure released authority after the child was reaped");
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn unwind_output_drain_stops_after_one_bounded_batch() {
        use std::sync::mpsc;

        let (sender, receiver) = mpsc::sync_channel(64);
        for _ in 0..64 {
            sender
                .send(ChildOutputChunk {
                    stream: ChildOutputStream::Stdout,
                    bytes: Vec::new(),
                })
                .unwrap();
        }

        assert_eq!(drain_unwind_output_batch(&receiver), 32);
        assert_eq!(receiver.try_iter().count(), 32);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn child_authority_guard_saves_reaps_and_only_then_releases_lease_on_unwind() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            io::Write,
            panic::{catch_unwind, AssertUnwindSafe},
            process::{Command, Stdio},
            sync::mpsc,
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/unwind-supervisor").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let ready_marker = directory.path().join("unwind-child-ready");
        let stopping_marker = directory.path().join("unwind-child-stopping");
        let saved_marker = directory.path().join("unwind-child-saved");
        let (_sender, receiver) = mpsc::sync_channel(1);
        let child = Command::new("/bin/bash")
            .arg("-c")
            .arg(
                "trap 'printf stopping > \"$RS_FABRIC_TEST_UNWIND_STOPPING\"; IFS= read -r token; printf saved > \"$RS_FABRIC_TEST_UNWIND_SAVED\"; exit 0' TERM; printf ready > \"$RS_FABRIC_TEST_UNWIND_READY\"; while :; do sleep 1; done",
            )
            .env("RS_FABRIC_TEST_UNWIND_READY", &ready_marker)
            .env("RS_FABRIC_TEST_UNWIND_STOPPING", &stopping_marker)
            .env("RS_FABRIC_TEST_UNWIND_SAVED", &saved_marker)
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .unwrap();
        let mut child_guard = ChildAuthorityGuard::new(child, world_authority, receiver);
        let pid = child_guard.id();
        let mut child_stdin = child_guard.child_mut().stdin.take().unwrap();
        // This child fixture deliberately enters a shell loop that may be
        // descheduled while Cargo/Gradle live tests are compiling in parallel.
        // Keep the readiness assertion bounded without making it depend on a
        // two-second host scheduling window.
        let ready_deadline = Instant::now() + Duration::from_secs(10);
        while !ready_marker.exists() && Instant::now() < ready_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(ready_marker.exists(), "unwind child did not become ready");

        let supervisor = thread::spawn(move || {
            catch_unwind(AssertUnwindSafe(move || {
                let _child_guard = child_guard;
                panic!("simulate a panic while FullJava is being supervised");
            }))
        });
        let stopping_deadline = Instant::now() + Duration::from_secs(10);
        while !stopping_marker.exists() && Instant::now() < stopping_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            stopping_marker.exists(),
            "unwind did not request graceful stop"
        );
        let busy = match WorldAuthorityLease::acquire(&world_root) {
            Ok(_) => panic!("world authority was released before the save hook completed"),
            Err(error) => error,
        };
        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");
        child_stdin.write_all(b"complete save\n").unwrap();
        child_stdin.flush().unwrap();
        let unwind = supervisor.join().unwrap();
        assert!(
            unwind.is_err(),
            "the injected supervisor panic did not occur"
        );
        assert_eq!(
            fs::read_to_string(&saved_marker).unwrap(),
            "saved",
            "unwind cleanup did not allow the child save handler to run"
        );

        let mut status = 0;
        // SAFETY: the child guard has already reaped this recorded PID.
        let wait_result = unsafe { libc::waitpid(pid as libc::pid_t, &mut status, libc::WNOHANG) };
        assert_eq!(wait_result, -1, "unwind cleanup left the child waitable");
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD),
            "unwind cleanup did not reap the child"
        );

        let reacquired = WorldAuthorityLease::acquire(&world_root)
            .expect("world authority should release only after unwind cleanup reaps the child");
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn child_authority_guard_reaps_child_when_readiness_assertion_panics() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            panic::{catch_unwind, AssertUnwindSafe},
            process::{Command, Stdio},
            sync::mpsc,
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/readiness-unwind").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let started_marker = directory.path().join("readiness-child-started");
        let ready_marker = directory.path().join("readiness-child-ready");
        let stopping_marker = directory.path().join("readiness-child-stopping");
        let saved_marker = directory.path().join("readiness-child-saved");
        let (_sender, receiver) = mpsc::sync_channel(1);
        let child = Command::new("/bin/bash")
            .arg("-c")
            .arg(
                "trap 'printf stopping > \"$RS_FABRIC_TEST_STOPPING\"; printf saved > \"$RS_FABRIC_TEST_SAVED\"; exit 0' TERM; printf started > \"$RS_FABRIC_TEST_STARTED\"; while :; do sleep 0.1; done",
            )
            .env("RS_FABRIC_TEST_STARTED", &started_marker)
            .env("RS_FABRIC_TEST_STOPPING", &stopping_marker)
            .env("RS_FABRIC_TEST_SAVED", &saved_marker)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("start child whose readiness assertion will fail");
        let child_guard = ChildAuthorityGuard::new(child, world_authority, receiver);
        let pid = child_guard.id();

        let start_deadline = Instant::now() + Duration::from_secs(10);
        while !started_marker.exists() && Instant::now() < start_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            started_marker.exists(),
            "readiness test child did not start"
        );

        let readiness = catch_unwind(AssertUnwindSafe(move || {
            let _child_guard = child_guard;
            assert!(
                ready_marker.exists(),
                "synthetic readiness assertion failure"
            );
        }));
        assert!(readiness.is_err(), "the readiness assertion did not fail");
        assert_eq!(
            fs::read_to_string(&stopping_marker).unwrap(),
            "stopping",
            "readiness failure did not stop the child through its graceful handler"
        );
        assert_eq!(
            fs::read_to_string(&saved_marker).unwrap(),
            "saved",
            "readiness failure did not let the child finish its save hook"
        );

        let mut status = 0;
        // SAFETY: the guard owned and reaped this child after the injected panic.
        let wait_result = unsafe { libc::waitpid(pid as libc::pid_t, &mut status, libc::WNOHANG) };
        assert_eq!(wait_result, -1, "readiness failure left the child waitable");
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD),
            "readiness failure did not reap the child"
        );

        let reacquired = acquire_world_authority_after_child_reap(&world_root).expect(
            "the lease should release only after the child is gracefully stopped and reaped",
        );
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn forced_child_termination_quarantines_world_authority_until_parent_exit() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            process::{Command, Stdio},
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/forced-stop").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let ready_marker = directory.path().join("forced-child-ready");
        let child = Command::new("/bin/bash")
            .arg("-c")
            .arg("trap '' TERM; printf ready > \"$RS_FABRIC_TEST_FORCED_READY\"; while :; do :; done")
            .env("RS_FABRIC_TEST_FORCED_READY", &ready_marker)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("start SIGTERM-ignoring regression child");
        let pid = child.id();
        let ready_deadline = Instant::now() + Duration::from_secs(2);
        while !ready_marker.exists() && Instant::now() < ready_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            ready_marker.exists(),
            "forced-stop child did not become ready"
        );

        let (_sender, receiver) = std::sync::mpsc::sync_channel(1);
        let mut guard = ChildAuthorityGuard::new(child, world_authority, receiver);
        assert!(guard.stop_reap_and_release_authority(Duration::from_millis(50)));

        let mut status = 0;
        // SAFETY: this test checks the already-reaped PID owned by the guard.
        let wait_result = unsafe { libc::waitpid(pid as libc::pid_t, &mut status, libc::WNOHANG) };
        assert_eq!(wait_result, -1, "forced-stop child remained waitable");
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD),
            "forced-stop child was not reaped"
        );
        match WorldAuthorityLease::acquire(&world_root) {
            Err(error) => assert!(error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{error}"),
            Ok(_) => panic!("forced termination released world authority without save evidence"),
        }
        drop(guard);
        match WorldAuthorityLease::acquire(&world_root) {
            Err(error) => assert!(error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{error}"),
            Ok(_) => panic!("dropping the forced-stop guard released quarantined authority"),
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn only_minecraft_done_log_marks_the_full_java_server_ready() {
        assert!(is_full_java_server_ready_line(
            "[Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n"
        ));
        assert!(!is_full_java_server_ready_line(
            "[main/ERROR] (Minecraft) Failed to start the minecraft server\n"
        ));
        assert!(!is_full_java_server_ready_line(
            "[Server thread/INFO] (NoopMod) Done (21.632s)! For help, type \"help\"\n"
        ));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn forged_log_markers_cannot_satisfy_readiness_without_native_transform_records() {
        let mut detector = FullJavaReadinessDetector::new();
        detector.observe(
            ChildOutputStream::Stdout,
            b"RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=197 loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_identity=verified_knot\nRS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=197 loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_verified=true\n",
        );
        detector.observe(
            ChildOutputStream::Stderr,
            b"[03:28:14] [main/INFO] (Minecraft) [STDERR]: RS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=197 loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_verified=true\n",
        );
        detector.observe(
            ChildOutputStream::Stdout,
            b"[Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n",
        );
        assert!(!detector.is_ready());

        assert_eq!(detector.observe_authority_readiness(b"H"), vec!["HOOK"]);
        assert!(!detector.is_ready());
        assert_eq!(detector.observe_authority_readiness(b"R"), vec!["REDIRECT"]);
        assert!(detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn invalid_or_out_of_order_native_readiness_records_fail_closed() {
        let mut detector = FullJavaReadinessDetector::new();
        assert!(detector.observe_authority_readiness(b"RH").is_empty());
        detector.observe(
            ChildOutputStream::Stdout,
            b"[Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n",
        );
        assert!(!detector.is_ready());
        assert!(!detector.authority_records_valid);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authenticated_v2_requires_every_record_and_actual_pipe_eof() {
        let raw_properties = Sha256::digest(b"server-ip=127.0.0.1\nserver-port=25566\n");
        let expected_raw_digest: [u8; 32] = raw_properties.into();
        let stream = authenticated_v2_stream(expected_raw_digest, b'D');
        let mut detector = FullJavaReadinessDetector::authenticated_v2(expected_raw_digest);
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        let mut server_ready = false;

        relay_full_java_child_output(
            ChildOutputChunk {
                stream: ChildOutputStream::Stdout,
                bytes: b"[Server thread/INFO] (Minecraft) Done (1.0s)!\n".to_vec(),
            },
            &mut stdout,
            &mut stderr,
            &mut detector,
            &mut server_ready,
        );
        for bytes in stream.chunks(7) {
            relay_full_java_child_output(
                ChildOutputChunk {
                    stream: ChildOutputStream::AuthorityReadiness,
                    bytes: bytes.to_vec(),
                },
                &mut stdout,
                &mut stderr,
                &mut detector,
                &mut server_ready,
            );
            assert!(!server_ready, "D must not become ready before pipe EOF");
        }

        relay_full_java_child_output(
            ChildOutputChunk {
                stream: ChildOutputStream::AuthorityReadinessEof,
                bytes: Vec::new(),
            },
            &mut stdout,
            &mut stderr,
            &mut detector,
            &mut server_ready,
        );

        assert!(
            !server_ready,
            "V2 readiness must wait for Rust's kernel bind verification"
        );
        detector.mark_bind_verified();
        mark_full_java_server_ready(&detector, &mut server_ready, &mut stdout);
        assert!(server_ready);
        assert!(String::from_utf8(stdout)
            .unwrap()
            .contains("RS_FABRIC_FULL_JAVA_SERVER_READY"));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authenticated_v2_rejects_legacy_logs_incomplete_digest_trailing_data_and_stop() {
        let expected_raw_digest: [u8; 32] = Sha256::digest(b"authorized properties").into();
        let mismatched_digest: [u8; 32] = Sha256::digest(b"changed properties").into();
        let valid = authenticated_v2_stream(expected_raw_digest, b'D');
        let truncated = valid[..valid.len() - 1].to_vec();
        let mut trailing = valid.clone();
        trailing.push(b'X');
        let stop = authenticated_v2_stream(expected_raw_digest, b'S');
        let mismatched = authenticated_v2_stream(mismatched_digest, b'D');

        let mut logs_only = FullJavaReadinessDetector::authenticated_v2(expected_raw_digest);
        logs_only.observe(
            ChildOutputStream::Stdout,
            b"RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED\nRS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED\n[Server thread/INFO] (Minecraft) Done (1.0s)!\n",
        );
        assert!(!logs_only.is_ready());

        let cases = [
            (truncated.as_slice(), expected_raw_digest),
            (trailing.as_slice(), expected_raw_digest),
            (stop.as_slice(), expected_raw_digest),
            (mismatched.as_slice(), expected_raw_digest),
        ];
        for (bytes, authorized_digest) in cases {
            let mut detector = FullJavaReadinessDetector::authenticated_v2(authorized_digest);
            detector.observe(
                ChildOutputStream::Stdout,
                b"RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED\nRS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED\n[Server thread/INFO] (Minecraft) Done (1.0s)!\n",
            );
            detector.observe_authority_readiness(bytes);
            detector.finish_authority_readiness();
            assert!(
                !detector.is_ready(),
                "invalid case unexpectedly became ready"
            );
            if bytes != stop.as_slice() {
                assert!(detector.authenticated_v2_failure().is_some());
            } else {
                assert!(detector.authenticated_v2_startup_stop_requested());
            }
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn readiness_pipe_reader_reports_eof_after_the_complete_authenticated_stream() {
        use std::{
            fs::File,
            io::Write,
            sync::{
                atomic::{AtomicBool, Ordering},
                mpsc, Arc,
            },
        };

        let expected_raw_digest: [u8; 32] = Sha256::digest(b"stable properties").into();
        let stream = authenticated_v2_stream(expected_raw_digest, b'D');
        let (reader, writer) = child_authority_readiness_pipe().unwrap();
        let (sender, receiver) = mpsc::sync_channel(16);
        let running = Arc::new(AtomicBool::new(true));
        let reader_thread = forward_child_authority_readiness(reader, sender, running.clone());
        let mut writer = File::from(writer);
        writer.write_all(&stream).unwrap();
        drop(writer);

        let mut detector = FullJavaReadinessDetector::authenticated_v2(expected_raw_digest);
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        let mut server_ready = false;
        loop {
            let chunk = receiver
                .recv_timeout(Duration::from_secs(2))
                .expect("readiness reader did not deliver data or EOF");
            let is_eof = matches!(chunk.stream, ChildOutputStream::AuthorityReadinessEof);
            relay_full_java_child_output(
                chunk,
                &mut stdout,
                &mut stderr,
                &mut detector,
                &mut server_ready,
            );
            if is_eof {
                break;
            }
        }
        running.store(false, Ordering::Release);
        reader_thread.join().unwrap();
        assert!(
            !server_ready,
            "V2 readiness must wait for Rust's kernel bind verification"
        );
        detector.mark_bind_verified();
        mark_full_java_server_ready(&detector, &mut server_ready, &mut stdout);
        assert!(server_ready);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn invalid_authenticated_v2_requests_graceful_save_and_reaps_child_before_releasing_authority()
    {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            io::Write,
            process::{Command, Stdio},
            sync::mpsc,
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared =
            prepare_world_root(&game_directory, "saves/phase8-invalid-readiness").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let handoff = world_authority.prepare_child_handoff().unwrap();
        let world_fd = handoff.descriptor_number();
        let ready_marker = directory.path().join("child-ready-for-signal");
        let stopping_marker = directory.path().join("child-running-save-hook");

        let mut command = Command::new("/bin/bash");
        command
            .arg("-c")
            .arg(
                "trap 'printf stopping > \"$RS_FABRIC_TEST_STOPPING_MARKER\"; IFS= read -r token; printf saved > \"/proc/self/fd/$RS_FABRIC_TEST_WORLD_FD/graceful-shutdown.marker\"; exit 0' TERM; printf ready > \"$RS_FABRIC_TEST_READY_MARKER\"; while :; do :; done",
            )
            .env("RS_FABRIC_TEST_STOPPING_MARKER", &stopping_marker)
            .env("RS_FABRIC_TEST_READY_MARKER", &ready_marker)
            .env("RS_FABRIC_TEST_WORLD_FD", world_fd.to_string())
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let mut child = world_authority
            .spawn_child_with_inherited_fds(&mut command, &handoff, &[])
            .unwrap();
        drop(handoff);
        let mut child_stdin = child.stdin.take().unwrap();

        let start_deadline = Instant::now() + Duration::from_secs(2);
        while !ready_marker.exists() && Instant::now() < start_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            ready_marker.exists(),
            "child did not initialize its SIGTERM hook"
        );

        let expected_digest: [u8; 32] = Sha256::digest(b"server properties").into();
        let mut trailing_after_setup = authenticated_v2_stream(expected_digest, b'D');
        trailing_after_setup.push(b'X');
        let mut readiness = FullJavaReadinessDetector::authenticated_v2(expected_digest);
        let (sender, receiver) = mpsc::sync_channel(4);
        sender
            .send(ChildOutputChunk {
                stream: ChildOutputStream::AuthorityReadiness,
                bytes: trailing_after_setup,
            })
            .unwrap();
        drop(sender);
        let mut child = ChildAuthorityGuard::new(child, world_authority, receiver);

        let shutdown_request_count = Arc::new(AtomicUsize::new(0));
        let authority_was_held_after_request_error = Arc::new(AtomicBool::new(false));
        let shutdown_request_count_for_supervisor = Arc::clone(&shutdown_request_count);
        let authority_was_held_for_supervisor = Arc::clone(&authority_was_held_after_request_error);
        let world_root_for_supervisor = world_root.clone();

        let supervisor = thread::spawn(move || {
            let mut stdout = Vec::new();
            let mut stderr = Vec::new();
            let mut server_ready = false;
            let result = supervise_full_java_child(
                &mut child,
                &mut stdout,
                &mut stderr,
                &mut readiness,
                &mut server_ready,
                None,
                |child| {
                    if shutdown_request_count_for_supervisor.fetch_add(1, Ordering::SeqCst) == 0 {
                        let competing_authority =
                            WorldAuthorityLease::acquire(&world_root_for_supervisor);
                        authority_was_held_for_supervisor
                            .store(competing_authority.is_err(), Ordering::SeqCst);
                        return Err("synthetic transient SIGTERM send failure".to_owned());
                    }
                    request_full_java_graceful_shutdown(child)
                },
                CHILD_GRACEFUL_STOP_TIMEOUT,
                |child| child.try_wait(),
                None,
            );
            (result, server_ready)
        });

        let stop_deadline = Instant::now() + Duration::from_secs(2);
        while !stopping_marker.exists() && Instant::now() < stop_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            stopping_marker.exists(),
            "malformed V2 receipt did not request the child's graceful stop"
        );
        assert!(
            authority_was_held_after_request_error.load(Ordering::SeqCst),
            "supervisor released world authority after a failed shutdown request"
        );
        assert!(
            shutdown_request_count.load(Ordering::SeqCst) >= 2,
            "supervisor did not retry the failed graceful shutdown request"
        );

        let busy = match WorldAuthorityLease::acquire(&world_root) {
            Ok(_) => panic!("another runtime acquired world authority during child save"),
            Err(error) => error,
        };
        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");
        child_stdin.write_all(b"complete save\n").unwrap();
        child_stdin.flush().unwrap();

        let (supervised, server_ready) = supervisor.join().unwrap();
        let (status, failure, lifecycle_evidence) = supervised.unwrap();
        assert!(lifecycle_evidence.is_none());
        assert!(
            status.success(),
            "gracefully stopped child exited with {status}"
        );
        assert!(!server_ready);
        assert!(failure.is_some(), "malformed V2 receipt was not reported");
        assert_eq!(
            fs::read_to_string(world_root.join("graceful-shutdown.marker")).unwrap(),
            "saved"
        );

        let reacquired = acquire_world_authority_after_child_reap(&world_root)
            .expect("authority should be released only after child save and reap");
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn full_java_shutdown_deadline_force_reaps_sigterm_ignoring_child_and_quarantines_world() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            os::unix::process::ExitStatusExt,
            process::{Child, Command, Stdio},
            sync::mpsc,
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/phase8-ignored-sigterm").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let handoff = world_authority.prepare_child_handoff().unwrap();
        let world_fd = handoff.descriptor_number();
        let ready_marker = directory.path().join("child-ready-ignoring-term");

        let mut command = Command::new("/bin/bash");
        command
            .arg("-c")
            .arg("trap '' TERM; printf ready > \"$RS_FABRIC_TEST_READY_MARKER\"; while :; do read -r -t 1 -u 0 ignored || :; done")
            .env("RS_FABRIC_TEST_READY_MARKER", &ready_marker)
            .env("RS_FABRIC_TEST_WORLD_FD", world_fd.to_string())
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let spawned = world_authority
            .spawn_child_with_inherited_fds(&mut command, &handoff, &[])
            .unwrap();
        drop(handoff);
        let child_pid = libc::pid_t::try_from(spawned.id()).unwrap();
        let (_output_sender, output_receiver) = mpsc::sync_channel(1);
        let mut child = ChildAuthorityGuard::new(spawned, world_authority, output_receiver);

        let ready_deadline = Instant::now() + Duration::from_secs(2);
        while !ready_marker.exists() && Instant::now() < ready_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            ready_marker.exists(),
            "child did not install its SIGTERM ignore rule"
        );

        let mut readiness = FullJavaReadinessDetector::authenticated_v2([0; 32]);
        readiness.observe_authority_readiness(b"invalid");
        readiness.finish_authority_readiness();
        let (completion_sender, completion_receiver) = mpsc::sync_channel(1);
        let supervisor = thread::spawn(move || {
            let mut stdout = Vec::new();
            let mut stderr = Vec::new();
            let mut server_ready = false;
            let result = supervise_full_java_child(
                &mut child,
                &mut stdout,
                &mut stderr,
                &mut readiness,
                &mut server_ready,
                None,
                request_full_java_graceful_shutdown,
                Duration::from_millis(100),
                Child::try_wait,
                None,
            );
            let child_status = child.child_mut().try_wait().ok().flatten();
            completion_sender
                .send((result, stderr, child_status))
                .unwrap();
        });

        let (completion, exceeded_deadline) =
            match completion_receiver.recv_timeout(Duration::from_secs(3)) {
                Ok(completion) => (completion, false),
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    // Bound a regression test even if the supervisor stops honoring
                    // its shutdown deadline; reap the fixture before failing below.
                    unsafe {
                        libc::kill(child_pid, libc::SIGKILL);
                    }
                    (
                        completion_receiver
                            .recv_timeout(Duration::from_secs(3))
                            .expect("supervisor did not reap the externally stopped test child"),
                        true,
                    )
                }
                Err(error) => panic!("supervisor test thread ended without a result: {error}"),
            };
        supervisor.join().unwrap();
        let (result, _stderr, child_status) = completion;

        assert!(
            !exceeded_deadline,
            "supervisor ignored its graceful shutdown deadline"
        );
        let (_, authenticated_v2_failure, _) =
            result.expect("supervisor should report the child exit before readiness failure");
        assert!(
            authenticated_v2_failure.is_some(),
            "invalid readiness unexpectedly succeeded"
        );
        let status = child_status.expect("supervisor returned before it reaped the Java child");
        assert_eq!(status.signal(), Some(libc::SIGKILL));

        let competing_authority = match WorldAuthorityLease::acquire(&world_root) {
            Ok(_) => panic!("another runtime acquired world authority after forced termination"),
            Err(error) => error,
        };
        assert!(
            competing_authority.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"),
            "world authority was released after forced JVM termination: {competing_authority}"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn hybrid_shutdown_deadline_force_reaps_sigint_ignoring_worker_and_quarantines_world() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            process::{Child, Command, Stdio},
            sync::mpsc,
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let world_name = "saves/phase8-hybrid-ignored-sigint";
        let prepared = prepare_world_root(&game_directory, world_name).unwrap();
        let parent_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = parent_authority.world_root().to_path_buf();
        let world_id = parent_authority.world_id();
        let handoff = parent_authority.prepare_child_handoff().unwrap();
        let worker_authority = WorldAuthorityLease::inherit_from_descriptor(
            handoff.descriptor_number(),
            world_root.clone(),
            world_id,
        )
        .unwrap();
        let (readiness_reader, readiness_writer) = child_authority_readiness_pipe().unwrap();
        let ready_marker = directory.path().join("hybrid-worker-ready-ignoring-int");
        let (child, readers) = spawn_child_with_readers(
            readiness_reader,
            worker_authority,
            |worker_authority| {
                let mut command = Command::new("/bin/bash");
                command
                    .arg("-c")
                    .arg("trap '' INT; printf ready > \"$RS_FABRIC_TEST_READY_MARKER\"; while :; do read -r -t 1 -u 0 ignored || :; done")
                    .env("RS_FABRIC_TEST_READY_MARKER", &ready_marker)
                    .stdin(Stdio::piped())
                    .stdout(Stdio::piped())
                    .stderr(Stdio::piped());
                worker_authority.spawn_child_with_inherited_fds(
                    &mut command,
                    &handoff,
                    &[],
                )
            },
        )
        .unwrap();
        let child_pid = libc::pid_t::try_from(child.id()).unwrap();
        drop(handoff);

        let ready_deadline = Instant::now() + Duration::from_secs(2);
        while !ready_marker.exists() && Instant::now() < ready_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            ready_marker.exists(),
            "Hybrid worker did not install its SIGINT ignore rule"
        );

        let (_fixture, config, _) = launch_fixture();
        let observer_agent_path = expected_observer_agent(&config.working_directory).unwrap();
        let native_agent_path =
            expected_world_authority_native_agent(&config.working_directory).unwrap();
        let resolved = ResolvedLaunch {
            config,
            launch_config_bytes: Vec::new(),
            game_directory: game_directory.clone(),
            world_name: world_name.into(),
            authorized_server_properties_input: Vec::new(),
            authorized_raw_properties_digest: [0; 32],
            dli_launch_config_bytes: Vec::new(),
            classpath_content_sha256: String::new(),
            observer_agent_path,
            observer_agent_sha256: String::new(),
            world_authority_native_agent_path: Some(native_agent_path),
            world_authority_native_agent_sha256: None,
            pinned_server_jar: None,
            fingerprint: None,
            fingerprint_failure: None,
            expected_server_bind: None,
            _observer_report_lifetime_lock: None,
        };
        let (completion_sender, completion_receiver) = mpsc::sync_channel(1);
        let supervisor = thread::spawn(move || {
            // Keep the authenticated readiness pipe open so the deliberately
            // silent worker reaches the bounded startup-failure path.
            let _readiness_writer = readiness_writer;
            let result = supervise_phase8_hybrid_worker(
                child,
                readers,
                &resolved,
                &parent_authority,
                world_id,
                &"0".repeat(64),
                Duration::from_millis(100),
                Duration::from_millis(100),
                Child::try_wait,
            );
            drop(parent_authority);
            completion_sender.send(result).unwrap();
        });

        let (result, exceeded_deadline) =
            match completion_receiver.recv_timeout(Duration::from_secs(3)) {
                Ok(result) => (result, false),
                Err(mpsc::RecvTimeoutError::Timeout) => {
                    // Keep the regression test bounded if the shutdown deadline is
                    // removed again; reap the fixture before reporting failure.
                    unsafe {
                        libc::kill(child_pid, libc::SIGKILL);
                    }
                    (
                        completion_receiver
                            .recv_timeout(Duration::from_secs(3))
                            .expect("Hybrid supervisor did not return after test cleanup signal"),
                        true,
                    )
                }
                Err(error) => panic!("Hybrid supervisor thread ended without a result: {error}"),
            };
        supervisor.join().unwrap();

        assert!(
            !exceeded_deadline,
            "Hybrid supervisor ignored its graceful shutdown deadline"
        );
        let error = match result {
            Ok(_) => panic!("silent Hybrid worker unexpectedly completed successfully"),
            Err(error) => error,
        };
        assert!(
            error.contains("was force-stopped and its world authority quarantined"),
            "forced shutdown was not reported: {error}"
        );
        let competing_authority = match WorldAuthorityLease::acquire(&world_root) {
            Ok(_) => {
                panic!("another runtime acquired world authority after forced Hybrid shutdown")
            }
            Err(error) => error,
        };
        assert!(
            competing_authority.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"),
            "world authority was released after forced Hybrid termination: {competing_authority}"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn try_wait_error_keeps_world_authority_until_child_is_stopped_and_reaped() {
        use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
        use std::{
            io::Write,
            process::{Command, Stdio},
            sync::{
                atomic::{AtomicUsize, Ordering},
                mpsc, Arc,
            },
            time::Instant,
        };

        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/phase8-try-wait-error").unwrap();
        let world_authority = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = world_authority.world_root().to_path_buf();
        let handoff = world_authority.prepare_child_handoff().unwrap();
        let world_fd = handoff.descriptor_number();
        let ready_marker = directory.path().join("child-ready-for-signal");
        let stopping_marker = directory.path().join("child-running-save-hook");

        let mut command = Command::new("/bin/bash");
        command
            .arg("-c")
            .arg(
                "trap 'printf stopping > \"$RS_FABRIC_TEST_STOPPING_MARKER\"; IFS= read -r token; printf saved > \"/proc/self/fd/$RS_FABRIC_TEST_WORLD_FD/graceful-shutdown.marker\"; exit 0' TERM; printf ready > \"$RS_FABRIC_TEST_READY_MARKER\"; while :; do :; done",
            )
            .env("RS_FABRIC_TEST_STOPPING_MARKER", &stopping_marker)
            .env("RS_FABRIC_TEST_READY_MARKER", &ready_marker)
            .env("RS_FABRIC_TEST_WORLD_FD", world_fd.to_string())
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        let mut child = world_authority
            .spawn_child_with_inherited_fds(&mut command, &handoff, &[])
            .unwrap();
        drop(handoff);
        let mut child_stdin = child.stdin.take().unwrap();

        let start_deadline = Instant::now() + Duration::from_secs(2);
        while !ready_marker.exists() && Instant::now() < start_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            ready_marker.exists(),
            "child did not initialize its SIGTERM hook"
        );

        let mut readiness = FullJavaReadinessDetector::new();
        let (sender, receiver) = mpsc::sync_channel(1);
        drop(sender);
        let mut child = ChildAuthorityGuard::new(child, world_authority, receiver);
        let status_check_count = Arc::new(AtomicUsize::new(0));
        let status_check_count_for_supervisor = Arc::clone(&status_check_count);
        let supervisor = thread::spawn(move || {
            let mut stdout = Vec::new();
            let mut stderr = Vec::new();
            let mut server_ready = false;
            let result = supervise_full_java_child(
                &mut child,
                &mut stdout,
                &mut stderr,
                &mut readiness,
                &mut server_ready,
                None,
                request_full_java_graceful_shutdown,
                CHILD_GRACEFUL_STOP_TIMEOUT,
                |child| {
                    if status_check_count_for_supervisor.fetch_add(1, Ordering::SeqCst) == 0 {
                        return Err(std::io::Error::new(
                            std::io::ErrorKind::Other,
                            "synthetic transient child status inspection failure",
                        ));
                    }
                    child.try_wait()
                },
                None,
            );
            (result, server_ready)
        });

        let stop_deadline = Instant::now() + Duration::from_secs(2);
        while !stopping_marker.exists() && Instant::now() < stop_deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            stopping_marker.exists(),
            "status inspection failure did not request the child's graceful stop"
        );
        assert!(
            status_check_count.load(Ordering::SeqCst) >= 1,
            "the injected status inspection failure was not reached"
        );

        let busy = match WorldAuthorityLease::acquire(&world_root) {
            Ok(_) => panic!("another runtime acquired world authority during child save"),
            Err(error) => error,
        };
        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");
        child_stdin.write_all(b"complete save\n").unwrap();
        child_stdin.flush().unwrap();

        let (supervised, server_ready) = supervisor.join().unwrap();
        let error = supervised.unwrap_err();
        assert!(
            error.contains("synthetic transient child status inspection failure"),
            "unexpected supervisor error: {error}"
        );
        assert!(
            error.contains("Java child was stopped and reaped"),
            "{error}"
        );
        assert!(!server_ready);
        assert!(
            status_check_count.load(Ordering::SeqCst) >= 2,
            "supervisor did not retry status inspection after the injected failure"
        );
        assert_eq!(
            fs::read_to_string(world_root.join("graceful-shutdown.marker")).unwrap(),
            "saved"
        );

        let reacquired = acquire_world_authority_after_child_reap(&world_root)
            .expect("authority should be released only after child save and reap");
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    fn authenticated_v2_stream(expected_raw_digest: [u8; 32], terminal: u8) -> Vec<u8> {
        let mut stream = AUTHENTICATED_V2_MAGIC.to_vec();
        stream.extend_from_slice(b"HRC");
        stream.extend_from_slice(&encode_authenticated_v2_properties_payload(
            [0x5a; 32],
            expected_raw_digest,
        ));
        stream.push(b'B');
        let mut address = [0; 16];
        address[0] = 127;
        address[3] = 1;
        stream.extend_from_slice(
            &encode_authenticated_v2_bind_payload(4, 25_566, address, 42).unwrap(),
        );
        stream.push(terminal);
        stream
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn launch_preflight_rejects_relative_tmpdir_before_world_identity_creation() {
        let directory = TestDirectory::new("execution-profile-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let native_agent = directory.path().join("native-agent.so");
        fs::write(&native_agent, b"native agent").unwrap();

        let error = prepare_full_java_startup_inputs(
            &game_directory,
            &native_agent,
            Some(Path::new("relative-tmp").to_path_buf()),
        )
        .unwrap_err();
        assert!(error.contains("TMPDIR must be absolute"), "{error}");
        assert!(!game_directory.join("world").exists());
        assert!(!game_directory
            .join("world/.rs-fabric-world-identity.json")
            .exists());
    }

    #[cfg(all(target_os = "linux", unix))]
    #[test]
    fn launch_preflight_rejects_non_utf8_tmpdir_before_world_identity_creation() {
        use std::os::unix::ffi::OsStringExt;

        let directory = TestDirectory::new("execution-profile-test");
        let temporary_directory = directory
            .path()
            .join(std::ffi::OsString::from_vec(vec![b't', 0xff]));

        let error = prepare_full_java_startup_inputs(
            directory.path(),
            Path::new("native-agent.so"),
            Some(temporary_directory.clone()),
        )
        .unwrap_err();
        assert!(error.contains("TMPDIR path is not valid UTF-8"), "{error}");
        assert!(!temporary_directory.exists());
    }

    #[cfg(all(target_os = "linux", unix))]
    #[test]
    fn launch_preflight_rejects_non_utf8_universe_before_world_identity_creation() {
        use std::os::unix::ffi::OsStringExt;

        let game_directory = PathBuf::from(std::ffi::OsString::from_vec(vec![
            b'/', b't', b'm', b'p', b'/', b'g', 0xff,
        ]));

        let error =
            prepare_full_java_startup_inputs(&game_directory, Path::new("native-agent.so"), None)
                .unwrap_err();
        assert!(error.contains("not valid UTF-8"), "{error}");
    }

    #[cfg(target_os = "linux")]
    fn acquire_world_authority_after_child_reap(
        world_root: &Path,
    ) -> Result<crate::world_authority::WorldAuthorityLease, String> {
        use crate::world_authority::WorldAuthorityLease;

        // Another parallel test can briefly inherit this close-on-exec directory
        // descriptor between fork and exec. Keep the runtime's nonblocking
        // acquisition semantics, but let this post-reap assertion tolerate that
        // bounded kernel-level descriptor lifetime.
        let deadline = Instant::now() + Duration::from_secs(1);
        loop {
            match WorldAuthorityLease::acquire(world_root) {
                Ok(lease) => return Ok(lease),
                Err(error)
                    if error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY")
                        && Instant::now() < deadline =>
                {
                    thread::sleep(Duration::from_millis(1));
                }
                Err(error) => return Err(error),
            }
        }
    }

    fn empty_fingerprint() -> ModpackFingerprint {
        let directory = TestDirectory::new("execution-profile-test");
        fingerprint_modpack(directory.path(), "1.20.1", "0.19.5", "0.92.12+1.20.1").unwrap()
    }

    #[test]
    fn eula_requires_explicit_acceptance_and_never_modifies_the_file() {
        let directory = TestDirectory::new("execution-profile-test");
        let eula_path = directory.path().join("eula.txt");

        let error = require_eula_acceptance(directory.path()).unwrap_err();
        assert!(error.contains("Read Minecraft's EULA"), "{error}");
        assert!(!eula_path.exists(), "a missing EULA file must stay missing");

        fs::write(&eula_path, "# operator decision\neula=false\n").unwrap();
        let before = fs::read(&eula_path).unwrap();
        let error = require_eula_acceptance(directory.path()).unwrap_err();
        assert!(error.contains("not accepted"), "{error}");
        assert_eq!(fs::read(&eula_path).unwrap(), before);

        fs::write(&eula_path, "# operator decision\neula=true\n").unwrap();
        let before = fs::read(&eula_path).unwrap();
        require_eula_acceptance(directory.path()).unwrap();
        assert_eq!(fs::read(&eula_path).unwrap(), before);
    }

    #[cfg(unix)]
    #[test]
    fn eula_rejects_a_symlink_without_touching_its_target() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("execution-profile-test");
        let target = directory.path().join("operator-eula.txt");
        let eula_path = directory.path().join("eula.txt");
        fs::write(&target, "eula=true\n").unwrap();
        symlink(&target, &eula_path).unwrap();
        let before = fs::read(&target).unwrap();

        let error = require_eula_acceptance(directory.path()).unwrap_err();
        assert!(error.contains("without following symlinks"), "{error}");
        assert_eq!(fs::read(&target).unwrap(), before);
        assert!(fs::symlink_metadata(&eula_path)
            .unwrap()
            .file_type()
            .is_symlink());
    }

    #[cfg(unix)]
    #[test]
    fn java_version_probe_clears_injected_launcher_options() {
        use std::{os::unix::fs::PermissionsExt, process::Command};

        let directory = TestDirectory::new("execution-profile-test");
        let java_home = directory.path();
        let bin = java_home.join("bin");
        fs::create_dir(&bin).unwrap();
        let java = bin.join("java");
        fs::write(
            &java,
            "#!/bin/sh\nif [ -n \"${JDK_JAVA_OPTIONS-}\" ] || [ -n \"${JAVA_TOOL_OPTIONS-}\" ] || [ -n \"${_JAVA_OPTIONS-}\" ]; then\n  echo 'launcher option injection reached Java version probe' >&2\n  exit 19\nfi\nprintf '%s\\n' 'openjdk version \"17.0.99\"'\n",
        )
        .unwrap();
        fs::set_permissions(&java, fs::Permissions::from_mode(0o755)).unwrap();

        let output = Command::new(std::env::current_exe().unwrap())
            .args([
                "--exact",
                "execution_profile::tests::java_version_probe_child_process",
                "--nocapture",
            ])
            .env("RS_FABRIC_TEST_JAVA_PROBE_CHILD", "1")
            .env("RS_FABRIC_JDK17_HOME", java_home)
            .env(
                "JDK_JAVA_OPTIONS",
                "-javaagent:/untrusted/injected-agent.jar",
            )
            .env(
                "JAVA_TOOL_OPTIONS",
                "-javaagent:/untrusted/injected-agent.jar",
            )
            .env("_JAVA_OPTIONS", "-javaagent:/untrusted/injected-agent.jar")
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "child Java version probe failed: stdout={} stderr={}",
            String::from_utf8_lossy(&output.stdout),
            String::from_utf8_lossy(&output.stderr)
        );
    }

    #[cfg(unix)]
    #[test]
    fn java_version_probe_child_process() {
        if std::env::var_os("RS_FABRIC_TEST_JAVA_PROBE_CHILD").is_none() {
            return;
        }
        assert!(java17_executable().is_ok());
    }

    #[test]
    fn java_major_version_requires_the_exact_major_component() {
        assert_eq!(java_major_version("openjdk version \"16.0.2\""), Some(16));
        assert_eq!(java_major_version("openjdk version \"17.0.20\""), Some(17));
        assert_eq!(java_major_version("openjdk 117.0.1 2026-01-01"), Some(117));
        assert_eq!(java_major_version("OpenJDK runtime"), None);
    }

    fn launch_fixture() -> (TestDirectory, FabricLaunchConfig, std::path::PathBuf) {
        let directory = TestDirectory::new("execution-profile-test");
        let build = directory.path().join("fabric-frontend/build");
        let working_directory = build.join("phase4-runs/phase4-run");
        let config_path = build.join("phase4/embedded-runtime.json");
        let attestation_path = build.join("phase4/embedded-runtime.attestation.json");
        let classpath_entry = build.join("libs/test-dependency.jar");
        let dli_config = directory
            .path()
            .join("fabric-frontend/.gradle/loom-cache/launch.cfg");
        let observer_agent = build.join("libs/rs-fabric-frontend-agent.jar");
        let native_agent = build.join("libs/librs-fabric-world-authority.so");
        fs::create_dir_all(&working_directory).unwrap();
        fs::create_dir_all(config_path.parent().unwrap()).unwrap();
        fs::create_dir_all(classpath_entry.parent().unwrap()).unwrap();
        fs::create_dir_all(dli_config.parent().unwrap()).unwrap();
        fs::create_dir_all(observer_agent.parent().unwrap()).unwrap();
        fs::create_dir_all(attestation_path.parent().unwrap()).unwrap();
        fs::write(&dli_config, b"generated DLI config").unwrap();
        fs::write(&classpath_entry, b"test classpath artifact").unwrap();
        fs::write(&observer_agent, b"test observer agent").unwrap();
        fs::write(&native_agent, b"test native agent").unwrap();
        fs::write(
            working_directory.join(PHASE4_RUN_MARKER),
            format!("{PHASE4_RUN_MARKER_CONTENT}\n"),
        )
        .unwrap();
        fs::write(
            working_directory.join("eula.txt"),
            "# isolated Rust test fixture\neula=true\n",
        )
        .unwrap();

        let config = FabricLaunchConfig {
            launch_kind: LaunchKind::LoomDevelopment,
            main_class: LOOM_SERVER_LAUNCHER.into(),
            classpath: classpath_entry.to_str().unwrap().to_owned(),
            jvm_args: vec![
                format!("-Dfabric.dli.config={}", dli_config.display()),
                "-Dfabric.dli.env=server".into(),
                format!("-Dfabric.dli.main={FABRIC_SERVER_MAIN}"),
                format!("-javaagent:{}", observer_agent.display()),
            ],
            program_args: vec!["--nogui".into()],
            working_directory,
            minecraft_version: "1.20.1".into(),
            fabric_loader_version: "0.19.5".into(),
            fabric_api_version: "0.92.12+1.20.1".into(),
            readiness_protocol: ReadinessProtocolManifest::default(),
        };
        let config_bytes = serde_json::to_vec_pretty(&config).unwrap();
        fs::write(&config_path, &config_bytes).unwrap();
        let attestation = GeneratedLaunchAttestation {
            embedded_runtime_config_sha256: encode_hex(&Sha256::digest(&config_bytes)),
            classpath_sha256: encode_hex(&Sha256::digest(config.classpath.as_bytes())),
            classpath_content_sha256: classpath_content_sha256(&config.classpath).unwrap(),
            observer_agent_sha256: launch_agent_sha256(&observer_agent, "test observer agent")
                .unwrap(),
            world_authority_native_agent_sha256: if cfg!(target_os = "linux") {
                Some(launch_agent_sha256(&native_agent, "test native agent").unwrap())
            } else {
                None
            },
            dli_launch_config_path: dli_config.canonicalize().unwrap(),
            dli_launch_config_sha256: encode_hex(&Sha256::digest(b"generated DLI config")),
        };
        fs::write(
            &attestation_path,
            serde_json::to_vec_pretty(&attestation).unwrap(),
        )
        .unwrap();
        (directory, config, config_path)
    }

    #[test]
    fn launch_configs_without_a_readiness_field_keep_the_legacy_behavior() {
        let (_directory, config, _) = launch_fixture();
        let mut json = serde_json::to_value(&config).unwrap();
        json.as_object_mut()
            .unwrap()
            .remove("readinessProtocol")
            .unwrap();

        let legacy: FabricLaunchConfig = serde_json::from_value(json).unwrap();
        assert_eq!(
            legacy.readiness_protocol,
            ReadinessProtocolManifest::default()
        );
        validate_launch_config(&legacy).unwrap();
    }

    #[test]
    fn authenticated_v2_manifest_is_rejected_during_config_validation_before_world_resolution() {
        let (_, mut config, _) = launch_fixture();
        config.readiness_protocol.version =
            crate::readiness_protocol::ReadinessProtocolVersion::AuthenticatedV2;

        let error = validate_launch_config(&config).unwrap_err();
        assert!(error.contains("missing capabilities"));
    }

    #[test]
    fn authenticated_v2_missing_provider_is_rejected_at_launch_entry_without_filesystem_or_child_side_effects(
    ) {
        let (directory, mut config, config_path) = launch_fixture();
        let game_directory = directory.path().join("uncreated-v2-game-directory");
        config.working_directory = game_directory.clone();
        config.readiness_protocol.version =
            crate::readiness_protocol::ReadinessProtocolVersion::AuthenticatedV2;
        let config_bytes = serde_json::to_vec_pretty(&config).unwrap();
        fs::write(&config_path, &config_bytes).unwrap();

        let attestation_path = config_path
            .parent()
            .unwrap()
            .join("embedded-runtime.attestation.json");
        let mut attestation: GeneratedLaunchAttestation =
            serde_json::from_slice(&fs::read(&attestation_path).unwrap()).unwrap();
        attestation.embedded_runtime_config_sha256 = encode_hex(&Sha256::digest(&config_bytes));
        fs::write(
            &attestation_path,
            serde_json::to_vec_pretty(&attestation).unwrap(),
        )
        .unwrap();

        let error = select_and_launch(&config_path).unwrap_err();
        assert!(error.contains("missing capabilities"), "{error}");
        assert!(!game_directory.exists());
    }

    #[test]
    fn explicit_fabric_launch_stays_full_java_until_an_exact_profile_is_proven() {
        let fingerprint = empty_fingerprint();
        assert!(fingerprint.files.is_empty());
        assert_eq!(
            select_startup_mode(Some(&fingerprint)),
            StartupMode::FullJava
        );
    }

    #[test]
    fn an_unverified_modpack_selects_full_java_even_when_the_archive_is_well_formed() {
        let directory = TestDirectory::new("execution-profile-test");
        fs::create_dir(directory.path().join("mods")).unwrap();
        fs::write(
            directory.path().join("mods/example.jar"),
            b"pinned test mod bytes",
        )
        .unwrap();
        let fingerprint = fingerprint_modpack(
            &directory.path().join("mods"),
            "1.20.1",
            "0.19.5",
            "0.92.12+1.20.1",
        )
        .unwrap();

        assert_eq!(
            select_startup_mode(Some(&fingerprint)),
            StartupMode::FullJava
        );
        assert_eq!(fingerprint.files.len(), 1);
        assert_eq!(fingerprint.digest.len(), 64);
    }

    #[test]
    fn fingerprint_covers_runtime_versions_paths_and_exact_bytes() {
        let directory = TestDirectory::new("execution-profile-test");
        let mods = directory.path().join("mods");
        fs::create_dir(&mods).unwrap();
        fs::write(mods.join("sample.jar"), b"first").unwrap();
        let first = fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").unwrap();
        let same = fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").unwrap();
        assert_eq!(first, same);

        fs::write(mods.join("sample.jar"), b"other").unwrap();
        let changed_bytes = fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").unwrap();
        assert_ne!(first.digest, changed_bytes.digest);
        let changed_loader = fingerprint_modpack(&mods, "1.20.1", "other-loader", "api").unwrap();
        assert_ne!(changed_bytes.digest, changed_loader.digest);
    }

    #[test]
    fn unavailable_modpack_fingerprint_fails_safe_to_full_java() {
        assert_eq!(select_startup_mode(None), StartupMode::FullJava);
    }

    #[test]
    fn launch_config_uses_the_generated_loom_fabric_entry_point() {
        let (_directory, config, config_path) = launch_fixture();
        validate_launch_config(&config).unwrap();
        let config_bytes = fs::read(&config_path).unwrap();
        validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap();

        let mut wrong_main = config;
        wrong_main.main_class = "attacker.Main".into();
        assert!(validate_launch_config(&wrong_main)
            .unwrap_err()
            .contains(LOOM_SERVER_LAUNCHER));
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn installed_fabric_classpath_puts_the_pinned_bridge_before_manifest_shadow_jars() {
        let directory = TestDirectory::new("installed-classpath-shadow");
        let shadow_jar = directory.path().join("manifest-shadow-bridge.jar");
        let loader_jar = directory.path().join("fabric-loader.jar");
        let bridge_jar = directory.path().join("rs-fabric-bridge.jar");
        fs::write(&shadow_jar, b"manifest-controlled classpath entry").unwrap();
        fs::write(&loader_jar, b"Fabric Loader classpath entry").unwrap();
        fs::write(&bridge_jar, b"pinned runtime bridge").unwrap();

        let manifest_classpath = std::env::join_paths([&shadow_jar, &loader_jar])
            .unwrap()
            .into_string()
            .unwrap();
        let runtime_classpath =
            installed_fabric_classpath_with_pinned_bridge_first(&manifest_classpath, &bridge_jar)
                .unwrap();
        let entries =
            std::env::split_paths(std::ffi::OsStr::new(&runtime_classpath)).collect::<Vec<_>>();

        assert_eq!(entries, [bridge_jar, shadow_jar, loader_jar]);
    }

    #[test]
    fn launch_config_cannot_override_the_readiness_protocol_selected_by_rust() {
        let (_directory, mut config, _) = launch_fixture();
        config
            .jvm_args
            .push("-Drsfabric.readiness.protocol=authenticated-v2".into());

        let error = validate_launch_config(&config).unwrap_err();
        assert!(error.contains("cannot override the runtime-selected readiness protocol"));
    }

    #[test]
    fn fabric_installer_config_cannot_override_the_verified_modpack_folder() {
        let (_directory, mut config, _) = launch_fixture();
        config.launch_kind = LaunchKind::FabricInstaller;
        config.main_class = FABRIC_SERVER_MAIN.into();
        config.readiness_protocol = authenticated_v2_readiness_manifest();
        config.jvm_args = vec!["-Dfabric.modsFolder=/unverified/mods".into()];
        config.program_args = vec!["nogui".into()];

        let error = validate_launch_config(&config).unwrap_err();
        assert!(
            error.contains("immutable verified Modpack snapshot"),
            "{error}"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn installed_observer_report_path_is_unique_for_each_launch_invocation() {
        use std::os::unix::fs::PermissionsExt;

        let directory = TestDirectory::new("execution-profile-test");
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let first =
            reserve_installed_observer_report_path_at(directory.path(), directory.path()).unwrap();
        let second =
            reserve_installed_observer_report_path_at(directory.path(), directory.path()).unwrap();

        assert_ne!(first.path, second.path);
        assert_eq!(first.path.parent().unwrap(), directory.path());
        assert!(first
            .path
            .file_name()
            .unwrap()
            .to_str()
            .unwrap()
            .starts_with(OBSERVER_REPORT_NAME_PREFIX));
        assert!(!first.path.exists());
        assert!(!second.path.exists());
        assert!(installed_observer_report_lock_path(&first.path)
            .unwrap()
            .exists());
        assert!(installed_observer_report_lock_path(&second.path)
            .unwrap()
            .exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn installed_observer_report_retention_is_bounded() {
        use std::os::unix::fs::PermissionsExt;

        let directory = TestDirectory::new("execution-profile-test");
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o700)).unwrap();
        for index in 0..(super::MAX_OBSERVER_REPORTS + 17) {
            fs::write(
                directory
                    .path()
                    .join(format!("{OBSERVER_REPORT_NAME_PREFIX}test-{index}.json")),
                b"{}",
            )
            .unwrap();
        }

        reap_installed_observer_reports(directory.path()).unwrap();

        let retained = fs::read_dir(directory.path())
            .unwrap()
            .filter_map(Result::ok)
            .filter(|entry| {
                entry
                    .file_name()
                    .to_str()
                    .is_some_and(|name| name.ends_with(".json"))
            })
            .count();
        assert_eq!(retained, super::MAX_OBSERVER_REPORTS - 1);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn installed_observer_report_reservations_bound_concurrent_pending_launches() {
        use std::os::unix::fs::PermissionsExt;

        let directory = TestDirectory::new("execution-profile-test");
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let launch_count = super::MAX_OBSERVER_REPORTS + 1;
        let barrier = Arc::new(std::sync::Barrier::new(launch_count));
        let mut threads = Vec::with_capacity(launch_count);
        for _ in 0..launch_count {
            let report_directory = directory.path().to_path_buf();
            let game_directory = directory.path().join("game");
            let barrier = Arc::clone(&barrier);
            threads.push(thread::spawn(move || {
                barrier.wait();
                reserve_installed_observer_report_path_at(&report_directory, &game_directory)
            }));
        }

        let mut reservations = Vec::new();
        let mut failures = Vec::new();
        for worker in threads {
            match worker.join().unwrap() {
                Ok(reservation) => reservations.push(reservation),
                Err(error) => failures.push(error),
            }
        }
        assert_eq!(reservations.len(), super::MAX_OBSERVER_REPORTS);
        assert_eq!(failures.len(), 1, "{failures:?}");
        assert!(
            failures[0].contains("capacity is exhausted"),
            "{failures:?}"
        );
        let unique_paths = reservations
            .iter()
            .map(|reservation| reservation.path.clone())
            .collect::<std::collections::HashSet<_>>();
        assert_eq!(unique_paths.len(), super::MAX_OBSERVER_REPORTS);
        let reservation_files = fs::read_dir(directory.path())
            .unwrap()
            .filter_map(Result::ok)
            .filter(|entry| entry.file_name().to_string_lossy().ends_with(".json.lock"))
            .count();
        assert_eq!(reservation_files, super::MAX_OBSERVER_REPORTS);
        assert!(reap_installed_observer_reports(directory.path())
            .unwrap_err()
            .contains("capacity is exhausted"));

        drop(reservations);
        reap_installed_observer_reports(directory.path()).unwrap();
        let remaining_entries = fs::read_dir(directory.path()).unwrap().count();
        assert_eq!(
            remaining_entries, 1,
            "only the allocation lock should remain"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn installed_observer_report_temp_is_kept_until_its_launch_releases_the_reservation() {
        use std::os::unix::fs::PermissionsExt;

        let directory = TestDirectory::new("execution-profile-test");
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let reservation =
            reserve_installed_observer_report_path_at(directory.path(), directory.path()).unwrap();
        let report_name = reservation.path.file_name().unwrap().to_string_lossy();
        let temporary = directory.path().join(format!("{report_name}.tmp"));
        fs::write(&temporary, b"partial observer report").unwrap();

        reap_installed_observer_reports(directory.path()).unwrap();
        assert!(
            temporary.exists(),
            "a live launch owns its temporary report"
        );

        drop(reservation);
        reap_installed_observer_reports(directory.path()).unwrap();
        assert!(
            !temporary.exists(),
            "an abandoned temporary report is reclaimed"
        );
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 1);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn supervised_child_inherits_observer_report_reservation_until_after_report_write() {
        use std::io::Write;
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::PermissionsExt;

        let directory = TestDirectory::new("execution-profile-test");
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o700)).unwrap();
        let reservation =
            reserve_installed_observer_report_path_at(directory.path(), directory.path()).unwrap();
        let report_path = reservation.path.clone();
        let temporary_path = directory.path().join(format!(
            "{}.tmp",
            report_path.file_name().unwrap().to_string_lossy()
        ));
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared_world =
            super::prepare_world_root(&game_directory, "observer-report-world").unwrap();
        let world_authority = super::WorldAuthorityLease::acquire_prepared(prepared_world).unwrap();
        let world_id = world_authority.world_id();
        let world_root = world_authority.world_root().to_path_buf();
        let handoff = world_authority.prepare_child_handoff().unwrap();
        let child_authority = super::WorldAuthorityLease::inherit_from_descriptor(
            handoff.descriptor_number(),
            world_root,
            world_id,
        )
        .unwrap();
        let report_lock_fd = reservation._lifetime_lock.as_raw_fd();
        let descriptor_flags = unsafe { libc::fcntl(report_lock_fd, libc::F_GETFD) };
        assert_ne!(descriptor_flags & libc::FD_CLOEXEC, 0);

        let mut command = std::process::Command::new("/bin/sh");
        command
            .arg("-c")
            .arg("printf 'partial report' > \"$1\"; IFS= read -r _ || exit 21; mv \"$1\" \"$2\"")
            .arg("observer-report-child")
            .arg(&temporary_path)
            .arg(&report_path)
            .stdin(std::process::Stdio::piped())
            .stdout(std::process::Stdio::null())
            .stderr(std::process::Stdio::null());
        let mut child = child_authority
            .spawn_child_with_inherited_fds(&mut command, &handoff, &[report_lock_fd])
            .unwrap();

        // Model supervisor death while the Java shutdown hook still owns the
        // inherited descriptor and is writing its report.
        drop(child_authority);
        drop(world_authority);
        drop(handoff);
        drop(reservation);
        let deadline = Instant::now() + Duration::from_secs(2);
        while !temporary_path.exists() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(5));
        }
        assert!(
            temporary_path.exists(),
            "child did not create its report temp"
        );

        reap_installed_observer_reports(directory.path()).unwrap();
        assert!(
            temporary_path.exists(),
            "reaper removed a report temp while the supervised child held the reservation"
        );
        assert!(report_path
            .with_file_name(format!(
                "{}{}",
                report_path.file_name().unwrap().to_string_lossy(),
                super::OBSERVER_REPORT_LOCK_SUFFIX
            ))
            .exists());

        child
            .stdin
            .as_mut()
            .expect("the report writer must wait on the explicit publication barrier")
            .write_all(b"publish\n")
            .unwrap();
        let status = child.wait().unwrap();
        assert!(status.success(), "report writer exited with {status}");
        assert!(
            report_path.is_file(),
            "child did not publish its final report"
        );
        reap_installed_observer_reports(directory.path()).unwrap();
        assert!(report_path.is_file(), "reaper removed the completed report");
    }

    #[test]
    fn embedded_launch_config_validation_does_not_require_the_linux_only_native_agent() {
        let (_directory, config, _) = launch_fixture();
        let native_agent = config
            .working_directory
            .parent()
            .and_then(Path::parent)
            .unwrap()
            .join("libs/librs-fabric-world-authority.so");
        fs::remove_file(&native_agent).unwrap();

        validate_launch_config(&config).unwrap();
    }

    #[test]
    fn generated_launch_attestation_rejects_a_changed_classpath_before_world_creation() {
        let (_directory, config, config_path) = launch_fixture();
        let mut document: serde_json::Value =
            serde_json::from_slice(&fs::read(&config_path).unwrap()).unwrap();
        document["classpath"] = serde_json::Value::String("/unattested/launcher.jar".into());
        fs::write(&config_path, serde_json::to_vec_pretty(&document).unwrap()).unwrap();

        let config_bytes = fs::read(&config_path).unwrap();
        let error =
            validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap_err();
        assert!(
            error.contains("does not match its build attestation"),
            "{error}"
        );
        assert!(!config
            .working_directory
            .join("world/.rs-fabric-world-identity.json")
            .exists());
    }

    #[test]
    fn generated_launch_attestation_rejects_changed_classpath_artifact_bytes() {
        let (_directory, config, config_path) = launch_fixture();
        fs::write(&config.classpath, b"replacement classpath artifact").unwrap();
        let config_bytes = fs::read(&config_path).unwrap();

        let error =
            validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap_err();

        assert!(
            error.contains("classpath artifact content does not match"),
            "{error}"
        );
    }

    #[test]
    fn classpath_snapshot_rehash_preserves_source_identity_and_checks_relocated_bytes() {
        let directory = TestDirectory::new("execution-profile-test");
        let source = directory.path().join("source.jar");
        let snapshot = directory.path().join("snapshot.jar");
        fs::write(&source, b"pinned launch artifact").unwrap();
        fs::write(&snapshot, b"pinned launch artifact").unwrap();

        let original = classpath_content_sha256_for_entries(
            std::slice::from_ref(&source),
            std::slice::from_ref(&source),
        )
        .unwrap();
        let relocated = classpath_content_sha256_for_entries(
            std::slice::from_ref(&source),
            std::slice::from_ref(&snapshot),
        )
        .unwrap();
        let incorrect_identity = classpath_content_sha256_for_entries(
            std::slice::from_ref(&snapshot),
            std::slice::from_ref(&snapshot),
        )
        .unwrap();

        assert_eq!(relocated, original);
        assert_ne!(incorrect_identity, original);

        fs::write(&snapshot, b"changed launch artifact").unwrap();
        let changed = classpath_content_sha256_for_entries(
            std::slice::from_ref(&source),
            std::slice::from_ref(&snapshot),
        )
        .unwrap();
        assert_ne!(changed, original);
    }

    #[test]
    fn generated_launch_attestation_rejects_changed_observer_agent_bytes() {
        let (_directory, config, config_path) = launch_fixture();
        let observer_agent = expected_observer_agent(&config.working_directory).unwrap();
        fs::write(&observer_agent, b"replacement observer agent").unwrap();
        let config_bytes = fs::read(&config_path).unwrap();

        let error =
            validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap_err();

        assert!(error.contains("observer agent does not match"), "{error}");
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn generated_launch_attestation_rejects_changed_native_agent_bytes() {
        let (_directory, config, config_path) = launch_fixture();
        let native_agent =
            expected_world_authority_native_agent(&config.working_directory).unwrap();
        fs::write(&native_agent, b"replacement native agent").unwrap();
        let config_bytes = fs::read(&config_path).unwrap();

        let error =
            validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap_err();

        assert!(error.contains("native agent does not match"), "{error}");
    }

    #[test]
    fn production_resolver_accepts_the_complete_generated_attestation_schema() {
        let (_directory, _config, config_path) = launch_fixture();

        let resolved = resolve_launch(&config_path).unwrap();

        assert_eq!(resolved.classpath_content_sha256.len(), 64);
        assert_eq!(resolved.observer_agent_sha256.len(), 64);
        assert_eq!(
            resolved.world_authority_native_agent_sha256.is_some(),
            cfg!(target_os = "linux")
        );
    }

    #[test]
    fn classpath_relative_path_order_matches_the_shared_cross_language_vector() {
        #[derive(serde::Deserialize)]
        struct OrderingVector {
            unsorted: Vec<String>,
            sorted: Vec<String>,
        }

        let vector: OrderingVector = serde_json::from_str(include_str!(
            "../../protocol/classpath-content-order-v1.json"
        ))
        .unwrap();
        let mut actual = vector.unsorted;
        actual.sort_by(|first, second| compare_classpath_relative_paths(first, second));

        assert_eq!(actual, vector.sorted);
    }

    #[test]
    #[ignore = "run by scripts/phase8-launch-attestation-smoke.py against Gradle output"]
    fn gradle_generated_attestation_is_accepted_by_the_production_resolver() {
        let config_path = std::env::var_os("RS_FABRIC_TEST_GENERATED_LAUNCH_CONFIG")
            .map(PathBuf::from)
            .expect("integration script must provide the Gradle-generated launch config");

        let resolved = resolve_launch(&config_path)
            .expect("Rust production resolver rejected the Gradle-generated attestation");

        assert_eq!(resolved.classpath_content_sha256.len(), 64);
        assert_eq!(resolved.observer_agent_sha256.len(), 64);
        assert!(resolved.world_authority_native_agent_sha256.is_some());
    }

    #[test]
    fn generated_launch_attestation_rejects_a_changed_loom_configuration() {
        let (_directory, config, config_path) = launch_fixture();
        let launch_config_path = config
            .jvm_args
            .iter()
            .find_map(|argument| argument.strip_prefix("-Dfabric.dli.config="))
            .map(Path::new)
            .unwrap();
        fs::write(launch_config_path, b"changed Loom launch config").unwrap();

        let config_bytes = fs::read(&config_path).unwrap();
        let error =
            validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap_err();
        assert!(
            error.contains("Loom launch config does not match its build attestation"),
            "{error}"
        );
        assert!(!config
            .working_directory
            .join("world/.rs-fabric-world-identity.json")
            .exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn child_uses_the_attested_loom_bytes_after_the_generated_path_changes() {
        let (_directory, config, config_path) = launch_fixture();
        let launch_config_path = config
            .jvm_args
            .iter()
            .find_map(|argument| argument.strip_prefix("-Dfabric.dli.config="))
            .map(Path::new)
            .unwrap();
        let config_bytes = fs::read(&config_path).unwrap();
        let verified_bytes = validate_generated_launch_config(&config_path, &config, &config_bytes)
            .unwrap()
            .dli_launch_config_bytes;
        assert_eq!(verified_bytes, b"generated DLI config");

        let observer_agent = expected_observer_agent(&config.working_directory).unwrap();
        let native_agent =
            expected_world_authority_native_agent(&config.working_directory).unwrap();
        let expected_classpath_digest = classpath_content_sha256(&config.classpath).unwrap();
        let expected_observer_digest =
            launch_agent_sha256(&observer_agent, "test observer agent").unwrap();
        let expected_native_digest =
            launch_agent_sha256(&native_agent, "test native agent").unwrap();
        let artifacts = LaunchArtifactSnapshot::create(LaunchArtifactInputs {
            classpath: &config.classpath,
            observer_agent: &observer_agent,
            native_agent: &native_agent,
            expected_classpath_sha256: &expected_classpath_digest,
            expected_observer_sha256: &expected_observer_digest,
            expected_native_sha256: &expected_native_digest,
            pinned_server_jar: None,
            modpack: None,
            expected_fabric_api_version: None,
        })
        .unwrap();
        let snapshot_classpath = std::env::split_paths(std::ffi::OsStr::new(artifacts.classpath()))
            .next()
            .unwrap();
        assert_eq!(
            fs::read(&snapshot_classpath).unwrap(),
            b"test classpath artifact"
        );
        assert_eq!(
            fs::read(artifacts.observer_agent()).unwrap(),
            b"test observer agent"
        );
        assert_eq!(
            fs::read(artifacts.native_agent()).unwrap(),
            b"test native agent"
        );

        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            fs::metadata(&snapshot_classpath)
                .unwrap()
                .permissions()
                .mode()
                & 0o222,
            0
        );
        assert_eq!(
            fs::metadata(artifacts.directory())
                .unwrap()
                .permissions()
                .mode()
                & 0o222,
            0
        );

        let source_classpath = std::env::split_paths(std::ffi::OsStr::new(&config.classpath))
            .next()
            .unwrap();
        fs::write(&source_classpath, b"concurrent Gradle classpath rewrite").unwrap();
        fs::write(&observer_agent, b"concurrent observer agent rewrite").unwrap();
        fs::write(&native_agent, b"concurrent native agent rewrite").unwrap();
        assert_eq!(
            fs::read(&snapshot_classpath).unwrap(),
            b"test classpath artifact"
        );
        assert_eq!(
            fs::read(artifacts.observer_agent()).unwrap(),
            b"test observer agent"
        );
        assert_eq!(
            fs::read(artifacts.native_agent()).unwrap(),
            b"test native agent"
        );

        fs::write(launch_config_path, b"concurrent Gradle rewrite").unwrap();
        let snapshot =
            SealedBytesSnapshot::create(&verified_bytes, "rs-fabric-dli-config").unwrap();
        assert_ne!(snapshot.path(), launch_config_path);
        assert_eq!(fs::read(snapshot.path()).unwrap(), verified_bytes);

        let required_seals =
            libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
        // SAFETY: snapshot owns a live memfd and F_GET_SEALS only reads its seal mask.
        let actual_seals = unsafe { libc::fcntl(snapshot.descriptor_number(), libc::F_GET_SEALS) };
        assert_ne!(actual_seals, -1);
        assert_eq!(actual_seals & required_seals, required_seals);
        let replacement = b"X";
        // SAFETY: the one-byte source and offset are valid; a sealed memfd must
        // reject even direct writes through its original read/write descriptor.
        let write_result = unsafe {
            libc::pwrite(
                snapshot.descriptor_number(),
                replacement.as_ptr().cast(),
                replacement.len(),
                0,
            )
        };
        assert_eq!(write_result, -1);
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::EPERM)
        );
        assert_eq!(fs::read(snapshot.path()).unwrap(), verified_bytes);

        let snapshot_path = snapshot.path();
        let arguments =
            jvm_arguments_with_launch_snapshots(&config, Some(&snapshot_path), &artifacts).unwrap();
        assert!(arguments.contains(&format!("-Dfabric.dli.config={}", snapshot_path.display())));
        assert!(arguments.contains(&format!(
            "-javaagent:{}",
            artifacts.observer_agent().display()
        )));
        assert!(!arguments.iter().any(|argument| {
            argument.starts_with("-javaagent:")
                && argument.contains(&observer_agent.display().to_string())
        }));
        assert!(!arguments.contains(&format!(
            "-Dfabric.dli.config={}",
            launch_config_path.display()
        )));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn installed_fabric_launch_uses_the_pinned_server_bundle_snapshot() {
        use sha2::{Digest, Sha256};

        let (_directory, mut config, _) = launch_fixture();
        config.launch_kind = LaunchKind::FabricInstaller;
        config.main_class = FABRIC_SERVER_MAIN.into();
        config.jvm_args = vec![
            "-Drsfabric.observer.output=/home/test/.cache/rs-fabric/installed-observer.json".into(),
        ];
        config.program_args = vec!["nogui".into()];

        let observer_agent = expected_observer_agent(&config.working_directory).unwrap();
        let native_agent =
            expected_world_authority_native_agent(&config.working_directory).unwrap();
        let server_jar = config.working_directory.join("server.jar");
        fs::write(&server_jar, b"pinned Minecraft server bundle").unwrap();
        let mods_directory = config.working_directory.join("mods");
        fs::create_dir(&mods_directory).unwrap();
        fs::write(mods_directory.join("fixture.jar"), b"verified fixture mod").unwrap();
        let fingerprint = fingerprint_modpack(
            &mods_directory,
            &config.minecraft_version,
            &config.fabric_loader_version,
            &config.fabric_api_version,
        )
        .unwrap();
        let mod_files = fingerprint.files.as_slice();
        let mod_source_bytes = fs::read(mods_directory.join("fixture.jar")).unwrap();
        let classpath_digest = classpath_content_sha256(&config.classpath).unwrap();
        let observer_digest = launch_agent_sha256(&observer_agent, "test observer agent").unwrap();
        let native_digest = launch_agent_sha256(&native_agent, "test native agent").unwrap();
        let server_jar_digest = encode_hex(&Sha256::digest(b"pinned Minecraft server bundle"));
        let artifacts = LaunchArtifactSnapshot::create(LaunchArtifactInputs {
            classpath: &config.classpath,
            observer_agent: &observer_agent,
            native_agent: &native_agent,
            expected_classpath_sha256: &classpath_digest,
            expected_observer_sha256: &observer_digest,
            expected_native_sha256: &native_digest,
            pinned_server_jar: Some((&server_jar, &server_jar_digest)),
            modpack: Some((&mods_directory, mod_files)),
            expected_fabric_api_version: None,
        })
        .unwrap();

        let arguments = jvm_arguments_with_launch_snapshots(&config, None, &artifacts).unwrap();
        let pinned_server_jar = artifacts.pinned_server_jar().unwrap();
        assert!(arguments.contains(&format!(
            "-Dfabric.gameJarPath={}",
            pinned_server_jar.display()
        )));
        assert!(arguments.iter().any(|argument| {
            argument == "-Drsfabric.observer.output=/home/test/.cache/rs-fabric/installed-observer.json"
        }));
        assert!(arguments.contains(&format!(
            "-javaagent:{}",
            artifacts.observer_agent().display()
        )));
        let mods_snapshot = artifacts.mods_directory().unwrap();
        assert!(arguments.contains(&format!("-Dfabric.modsFolder={}", mods_snapshot.display())));
        assert_eq!(
            fs::read(mods_snapshot.join("fixture.jar")).unwrap(),
            mod_source_bytes
        );
        fs::write(
            mods_directory.join("fixture.jar"),
            b"concurrent replacement",
        )
        .unwrap();
        assert_eq!(
            fs::read(mods_snapshot.join("fixture.jar")).unwrap(),
            mod_source_bytes
        );
        assert!(!arguments.contains(&format!("-Dfabric.gameJarPath={}", server_jar.display())));
        assert!(!arguments.iter().any(|argument| {
            argument.starts_with("-Dfabric.dli.config=")
                || argument.starts_with("-Dfabric.dli.main=")
        }));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn java_process_loads_class_bytes_from_the_launch_snapshot_after_source_rewrite() {
        let java_home = std::env::var_os("RS_FABRIC_JDK17_HOME")
            .or_else(|| std::env::var_os("JAVA_HOME"))
            .map(PathBuf::from);
        let Some(java_home) = java_home else {
            eprintln!("skipping live launch snapshot check because no Java home is configured");
            return;
        };
        let java = java_home.join("bin/java");
        let javac = java_home.join("bin/javac");
        if !java.is_file() || !javac.is_file() {
            eprintln!("skipping live launch snapshot check because java/javac are unavailable");
            return;
        }
        let version = std::process::Command::new(&java)
            .arg("--version")
            .output()
            .unwrap();
        assert!(version.status.success());
        let version_output = format!(
            "{}{}",
            String::from_utf8_lossy(&version.stdout),
            String::from_utf8_lossy(&version.stderr)
        );
        assert_eq!(
            super::java_major_version(version_output.lines().next().unwrap_or_default()),
            Some(17),
            "live snapshot test requires JDK 17"
        );

        let directory = TestDirectory::new("execution-profile-test");
        let source_directory = directory.path().join("source");
        let classpath_directory = directory.path().join("classes");
        let package_directory = source_directory.join("snapshotprobe");
        fs::create_dir_all(&package_directory).unwrap();
        fs::create_dir_all(&classpath_directory).unwrap();
        let source = package_directory.join("Main.java");
        fs::write(
            &source,
            "package snapshotprobe; public final class Main { public static void main(String[] args) { System.out.print(\"attested-classpath\"); } }",
        )
        .unwrap();
        let compile = std::process::Command::new(&javac)
            .args(["--release", "17", "-d"])
            .arg(&classpath_directory)
            .arg(&source)
            .output()
            .unwrap();
        assert!(
            compile.status.success(),
            "javac failed: {}",
            String::from_utf8_lossy(&compile.stderr)
        );

        let observer_agent = directory.path().join("observer.jar");
        let native_agent = directory.path().join("native-agent.so");
        fs::write(&observer_agent, b"test observer artifact").unwrap();
        fs::write(&native_agent, b"test native artifact").unwrap();
        let classpath = classpath_directory.to_str().unwrap();
        let classpath_digest = classpath_content_sha256(classpath).unwrap();
        let observer_digest = launch_agent_sha256(&observer_agent, "test observer agent").unwrap();
        let native_digest = launch_agent_sha256(&native_agent, "test native agent").unwrap();
        let snapshot = LaunchArtifactSnapshot::create(LaunchArtifactInputs {
            classpath,
            observer_agent: &observer_agent,
            native_agent: &native_agent,
            expected_classpath_sha256: &classpath_digest,
            expected_observer_sha256: &observer_digest,
            expected_native_sha256: &native_digest,
            pinned_server_jar: None,
            modpack: None,
            expected_fabric_api_version: None,
        })
        .unwrap();

        let original_class = classpath_directory.join("snapshotprobe/Main.class");
        fs::write(&original_class, b"rewritten source class bytes").unwrap();
        let output = std::process::Command::new(java)
            .args(["-cp", snapshot.classpath(), "snapshotprobe.Main"])
            .output()
            .unwrap();
        assert!(
            output.status.success(),
            "Java did not load the launch snapshot: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        assert_eq!(output.stdout, b"attested-classpath");
    }

    #[test]
    fn launch_config_rejects_arguments_that_can_bypass_pinned_world_options() {
        let (_directory, mut config, _) = launch_fixture();
        config.program_args.insert(0, "--".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("terminate options"));
    }

    #[test]
    fn launch_config_rejects_other_java_launcher_modes_and_agents() {
        let (_directory, mut config, _) = launch_fixture();
        config.jvm_args.push("-jar".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("launcher mode"));

        let (_directory, mut config, _) = launch_fixture();
        config.jvm_args.push("-agentlib:jdwp".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("launcher mode"));

        let (_directory, mut config, _) = launch_fixture();
        config.jvm_args.push("@untrusted-launch-options.txt".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("launcher mode"));

        let (_directory, mut config, _) = launch_fixture();
        config.jvm_args.push("-Xrs".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("shutdown-signal contract"));

        let (_directory, mut config, _) = launch_fixture();
        config
            .jvm_args
            .push("-XX:VMOptionsFile=/untrusted/jvm-options".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("shutdown-signal contract"));

        let (_directory, mut config, _) = launch_fixture();
        config.jvm_args.push("-XX:+ReduceSignalUsage".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("shutdown-signal contract"));

        let (_directory, mut config, _) = launch_fixture();
        config
            .jvm_args
            .push("-XX:Flags=/untrusted/jvm-flags".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("shutdown-signal contract"));

        let (_directory, mut config, _) = launch_fixture();
        config.jvm_args.push("-Xnohup".into());
        assert!(validate_launch_config(&config)
            .unwrap_err()
            .contains("shutdown-signal contract"));
    }

    #[test]
    fn directory_entry_limit_is_enforced_before_count_or_storage_can_grow() {
        let mut count = 0;
        increment_directory_entry_count(&mut count, 2).unwrap();
        increment_directory_entry_count(&mut count, 2).unwrap();
        assert_eq!(count, 2);

        let error = increment_directory_entry_count(&mut count, 2).unwrap_err();
        assert_eq!(count, 2);
        assert_eq!(error, "Modpack exceeds the 2-entry fingerprint limit");
    }

    #[test]
    fn m3_installed_profile_requires_loopback_offline_server_properties() {
        let properties = b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\nenable-rcon=false\nenable-query=false\n";
        assert_eq!(
            super::validate_m3_player_session_server_properties(properties, false).unwrap(),
            ("127.0.0.1".to_string(), 25566)
        );

        let ipv6 = b"server-ip=::1\nonline-mode=false\n";
        assert_eq!(
            super::validate_m3_player_session_server_properties(ipv6, false).unwrap(),
            ("::1".to_string(), 25565)
        );
    }

    #[test]
    fn m3_installed_profile_accepts_online_java_listener_only_when_expected() {
        let online = b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=true\nenable-rcon=false\nenable-query=false\n";
        assert_eq!(
            super::validate_m3_player_session_server_properties(online, true).unwrap(),
            ("127.0.0.1".to_string(), 25566)
        );
        assert!(
            super::validate_m3_player_session_server_properties(online, false)
                .unwrap_err()
                .contains("online-mode=false")
        );

        let offline = b"server-ip=127.0.0.1\nonline-mode=false\n";
        assert_eq!(
            super::validate_m3_player_session_server_properties(offline, false).unwrap(),
            ("127.0.0.1".to_string(), 25565)
        );
        assert!(
            super::validate_m3_player_session_server_properties(offline, true)
                .unwrap_err()
                .contains("online-mode=true")
        );

        assert!(super::validate_m3_player_session_server_properties(
            b"server-ip=127.0.0.1\n",
            true
        )
        .is_ok());
    }

    #[test]
    fn m3_installed_profile_rejects_unbounded_java_listener_settings() {
        let cases = [
            (b"online-mode=false\n".as_slice(), "explicit loopback IP"),
            (
                b"server-ip=\nonline-mode=false\n".as_slice(),
                "explicit loopback IP",
            ),
            (
                b"server-ip=0.0.0.0\nonline-mode=false\n".as_slice(),
                "loopback Minecraft server-ip",
            ),
            (
                b"server-ip=192.0.2.4\nonline-mode=false\n".as_slice(),
                "loopback Minecraft server-ip",
            ),
            (
                b"server-ip=localhost\nonline-mode=false\n".as_slice(),
                "literal loopback IP",
            ),
            (
                b"server-ip=127.0.0.1\nonline-mode=true\n".as_slice(),
                "online-mode=false",
            ),
            (b"server-ip=127.0.0.1\n".as_slice(), "online-mode=false"),
            (
                b"server-ip=127.0.0.1\nonline-mode=false\nenable-rcon=true\n".as_slice(),
                "enable-rcon=false",
            ),
            (
                b"server-ip=127.0.0.1\nonline-mode=false\nenable-query=true\n".as_slice(),
                "enable-query=false",
            ),
            (
                b"server-ip=127.0.0.1\nonline-mode=false\nserver-port=0\n".as_slice(),
                "must be non-zero",
            ),
            (
                b"server-ip=127.0.0.1\nonline-mode=false\nserver-port=bad\n".as_slice(),
                "server-port is invalid",
            ),
        ];

        for (properties, expected_error) in cases {
            let error =
                super::validate_m3_player_session_server_properties(properties, false).unwrap_err();
            assert!(
                error.contains(expected_error),
                "expected {expected_error:?} in {error:?}"
            );
        }
    }

    #[test]
    fn m3_installed_profile_rechecks_the_exact_server_properties_snapshot() {
        let directory = TestDirectory::new("execution-profile-test");
        let properties = directory.path().join("server.properties");
        let original = b"server-ip=127.0.0.1\nserver-port=25566\nonline-mode=false\n";
        fs::write(&properties, original).unwrap();
        let expected = encode_hex(&Sha256::digest(original));

        verify_m3_player_session_server_properties_snapshot(directory.path(), &expected).unwrap();

        fs::write(
            &properties,
            b"server-ip=0.0.0.0\nserver-port=25566\nonline-mode=false\n",
        )
        .unwrap();
        let error =
            verify_m3_player_session_server_properties_snapshot(directory.path(), &expected)
                .unwrap_err();
        assert!(error.contains("server.properties changed after profile inspection"));
    }

    #[cfg(unix)]
    #[test]
    fn symbolic_links_in_the_modpack_are_rejected_before_selection() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("execution-profile-test");
        let mods = directory.path().join("mods");
        fs::create_dir(&mods).unwrap();
        let outside = directory.path().join("outside.jar");
        fs::write(&outside, b"external").unwrap();
        symlink(&outside, mods.join("linked.jar")).unwrap();

        assert!(fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").is_err());
    }
}
