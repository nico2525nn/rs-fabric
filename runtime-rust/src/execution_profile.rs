#[cfg(target_os = "linux")]
use std::{
    ffi::{CStr, CString},
    io::Write,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    os::unix::ffi::OsStrExt,
    process::Stdio,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc,
    },
    thread,
    time::{Duration, Instant},
};
use std::{
    fs::{self, File, Metadata},
    io::Read,
    path::{Path, PathBuf},
    process::Command,
    time::SystemTime,
};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
#[cfg(target_os = "linux")]
use uuid::Uuid;

#[cfg(not(target_os = "linux"))]
use crate::bounded_io::open_regular_file;
#[cfg(target_os = "linux")]
use crate::java_properties::{parse_properties, JavaProperties};
#[cfg(target_os = "linux")]
use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
use crate::{
    bounded_io::read_regular_file, java_properties::load_properties_file,
    world_authority::world_directory_for_level_name, TARGET_MINECRAFT_VERSION,
};

#[cfg(target_os = "linux")]
#[derive(Clone, Copy)]
enum ChildOutputStream {
    Stdout,
    Stderr,
    AuthorityReadiness,
}

#[cfg(target_os = "linux")]
struct ChildOutputChunk {
    stream: ChildOutputStream,
    bytes: Vec<u8>,
}

#[cfg(target_os = "linux")]
#[derive(Debug, PartialEq, Eq)]
struct Phase8PromotionWorkerEvidence {
    guard_dispatches: u64,
    saved_state_sequence: u64,
    saved_state_marker: String,
    saved_player_uuid: String,
    saved_diamond_count: i32,
}

#[cfg(target_os = "linux")]
fn read_phase8_promotion_evidence(
    mut reader: File,
) -> Result<Phase8PromotionWorkerEvidence, String> {
    const MAX_EVIDENCE_BYTES: u64 = 512;
    let mut buffer = [0_u8; (MAX_EVIDENCE_BYTES + 1) as usize];
    let length = loop {
        match reader.read(&mut buffer) {
            Ok(length) => break length,
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                return Err(
                    "Phase 8 private worker evidence was not available at worker exit".into(),
                );
            }
            Err(error) => {
                return Err(format!(
                    "cannot read Phase 8 private worker evidence: {error}"
                ));
            }
        }
    };
    let bytes = &buffer[..length];
    if length as u64 > MAX_EVIDENCE_BYTES || !bytes.ends_with(b"\n") {
        return Err("Phase 8 private worker evidence is missing or exceeds its bound".into());
    }
    let line = std::str::from_utf8(&bytes[..length - 1])
        .map_err(|_| "Phase 8 private worker evidence is not valid UTF-8")?;
    if line.contains('\r') || line.contains('\n') {
        return Err("Phase 8 private worker evidence contains more than one record".into());
    }
    let mut fields = line.split('\t');
    if fields.next() != Some("RS_FABRIC_PHASE8_PROMOTION_EVIDENCE_V1") {
        return Err("Phase 8 private worker evidence has an unknown protocol version".into());
    }
    let guard_dispatches = fields
        .next()
        .ok_or("Phase 8 private worker evidence is missing guard completion")?
        .parse::<u64>()
        .map_err(|_| "Phase 8 private worker evidence has an invalid guard count")?;
    let saved_state_sequence = fields
        .next()
        .ok_or("Phase 8 private worker evidence is missing saved state")?
        .parse::<u64>()
        .map_err(|_| "Phase 8 private worker evidence has an invalid state sequence")?;
    let saved_state_marker = fields
        .next()
        .ok_or("Phase 8 private worker evidence is missing Mod state")?
        .to_owned();
    let saved_player_uuid = fields
        .next()
        .ok_or("Phase 8 private worker evidence is missing player UUID")?
        .to_owned();
    let saved_diamond_count = fields
        .next()
        .ok_or("Phase 8 private worker evidence is missing player inventory")?
        .parse::<i32>()
        .map_err(|_| "Phase 8 private worker evidence has an invalid diamond count")?;
    let player_uuid_is_canonical = Uuid::parse_str(&saved_player_uuid)
        .is_ok_and(|player_uuid| player_uuid.to_string() == saved_player_uuid);
    if fields.next().is_some()
        || guard_dispatches == 0
        || saved_state_sequence == 0
        || guard_dispatches != saved_state_sequence
        || saved_state_marker.is_empty()
        || saved_state_marker.len() > 128
        || !saved_state_marker
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-' || byte == b':')
        || !player_uuid_is_canonical
        || saved_diamond_count < 0
    {
        return Err("Phase 8 private worker evidence fields are inconsistent".into());
    }
    Ok(Phase8PromotionWorkerEvidence {
        guard_dispatches,
        saved_state_sequence,
        saved_state_marker,
        saved_player_uuid,
        saved_diamond_count,
    })
}

#[cfg(target_os = "linux")]
const PHASE8_SMOKE_PRIVATE_READINESS_FD: &str = "RS_FABRIC_PHASE8_SMOKE_PRIVATE_READINESS_FD";

#[cfg(target_os = "linux")]
const PHASE8_SMOKE_PRIVATE_READINESS_RECORD: &[u8] = b"RS_FABRIC_FULL_JAVA_PRIVATE_READY_V1\n";

#[cfg(target_os = "linux")]
fn take_phase8_smoke_private_readiness_writer() -> Result<Option<File>, String> {
    let Some(raw_descriptor) = std::env::var_os(PHASE8_SMOKE_PRIVATE_READINESS_FD) else {
        return Ok(None);
    };
    let descriptor = raw_descriptor
        .to_str()
        .ok_or_else(|| format!("{PHASE8_SMOKE_PRIVATE_READINESS_FD} is not valid UTF-8"))?
        .parse::<i32>()
        .map_err(|_| format!("{PHASE8_SMOKE_PRIVATE_READINESS_FD} is not a descriptor number"))?;
    if descriptor < 3 {
        return Err(format!(
            "{PHASE8_SMOKE_PRIVATE_READINESS_FD} must identify an open descriptor above stderr"
        ));
    }
    // The Python smoke harness passes this endpoint only to the Rust parent.
    // Mark it close-on-exec before the Minecraft child is spawned so a Mod
    // cannot inherit the channel and forge the supervisor's readiness proof.
    let flags = unsafe { libc::fcntl(descriptor, libc::F_GETFD) };
    if flags == -1 {
        return Err(format!(
            "cannot inspect {PHASE8_SMOKE_PRIVATE_READINESS_FD}: {}",
            std::io::Error::last_os_error()
        ));
    }
    if unsafe { libc::fcntl(descriptor, libc::F_SETFD, flags | libc::FD_CLOEXEC) } == -1 {
        return Err(format!(
            "cannot isolate {PHASE8_SMOKE_PRIVATE_READINESS_FD} from the Minecraft child: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: the caller transfers this open pipe endpoint to the Rust process
    // through the named descriptor. This function assumes ownership exactly once.
    Ok(Some(unsafe { File::from_raw_fd(descriptor) }))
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

#[cfg(target_os = "linux")]
fn child_phase8_promotion_evidence_pipe() -> Result<(File, OwnedFd), String> {
    let mut descriptors = [-1; 2];
    // SAFETY: pipe2 writes exactly two newly owned descriptors to this array.
    if unsafe { libc::pipe2(descriptors.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) } == -1 {
        return Err(format!(
            "cannot create Phase 8 private promotion evidence pipe: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: both descriptors were returned by pipe2 and each is transferred
    // into one owner exactly once.
    let reader = unsafe { File::from_raw_fd(descriptors[0]) };
    let writer = unsafe { OwnedFd::from_raw_fd(descriptors[1]) };
    Ok((reader, writer))
}

#[cfg(target_os = "linux")]
#[derive(Default)]
struct FullJavaReadinessDetector {
    pending_stdout_line: Vec<u8>,
    pending_stderr_line: Vec<u8>,
    minecraft_done: bool,
    minecraft_ready: bool,
    authority_records_seen: usize,
    authority_records_valid: bool,
    reading_loaded_properties_digest: bool,
    pending_server_properties_digests: Vec<u8>,
    loaded_properties_digest: Option<String>,
    raw_server_properties_sha256: Option<String>,
    require_promotion_state: bool,
    promotion_world_state_restored: bool,
    promotion_player_restored: bool,
}

#[cfg(target_os = "linux")]
impl FullJavaReadinessDetector {
    fn new() -> Self {
        Self {
            pending_stdout_line: Vec::new(),
            pending_stderr_line: Vec::new(),
            minecraft_done: false,
            minecraft_ready: false,
            authority_records_seen: 0,
            authority_records_valid: true,
            reading_loaded_properties_digest: false,
            pending_server_properties_digests: Vec::with_capacity(128),
            loaded_properties_digest: None,
            raw_server_properties_sha256: None,
            require_promotion_state: false,
            promotion_world_state_restored: false,
            promotion_player_restored: false,
        }
    }

    fn observe(&mut self, stream: ChildOutputStream, bytes: &[u8]) -> bool {
        const MAX_PARTIAL_LOG_LINE_BYTES: usize = 8 * 1024;
        let complete_lines = {
            let pending_line = match stream {
                ChildOutputStream::Stdout => &mut self.pending_stdout_line,
                ChildOutputStream::Stderr => &mut self.pending_stderr_line,
                ChildOutputStream::AuthorityReadiness => return self.is_ready(),
            };
            pending_line.extend_from_slice(bytes);
            let mut complete_lines = Vec::new();
            while let Some(newline) = pending_line.iter().position(|byte| *byte == b'\n') {
                let line = pending_line.drain(..=newline).collect::<Vec<_>>();
                complete_lines.push(String::from_utf8_lossy(&line).into_owned());
            }
            if pending_line.len() > MAX_PARTIAL_LOG_LINE_BYTES {
                let retain_from = pending_line.len() - MAX_PARTIAL_LOG_LINE_BYTES;
                pending_line.drain(..retain_from);
            }
            complete_lines
        };
        for line in complete_lines {
            self.observe_line(&line);
        }
        self.is_ready()
    }

    fn observe_line(&mut self, line: &str) {
        if is_minecraft_server_done_line(line) {
            self.minecraft_done = true;
        }
    }

    fn is_ready(&self) -> bool {
        self.minecraft_done
            && self.minecraft_ready
            && self.authority_records_valid
            && self.authority_records_seen >= if self.require_promotion_state { 6 } else { 4 }
            && (!self.require_promotion_state
                || (self.promotion_world_state_restored && self.promotion_player_restored))
    }

    fn require_promotion_world_state(&mut self) {
        self.require_promotion_state = true;
    }

    fn authority_is_ready(&self) -> bool {
        self.authority_records_valid
            && self.authority_records_seen >= if self.require_promotion_state { 6 } else { 4 }
    }

    fn loaded_properties_digest(&self) -> Option<&str> {
        self.loaded_properties_digest.as_deref()
    }

    fn raw_server_properties_sha256(&self) -> Option<&str> {
        self.raw_server_properties_sha256.as_deref()
    }

    fn observe_authority_readiness(&mut self, bytes: &[u8]) -> Vec<&'static str> {
        const EXPECTED_RECORDS: [u8; 6] = [b'H', b'R', b'C', b'D', b'S', b'P'];
        let mut observed = Vec::new();
        for byte in bytes {
            if !self.authority_records_valid {
                continue;
            }
            if self.reading_loaded_properties_digest {
                if !byte.is_ascii_hexdigit() || byte.is_ascii_uppercase() {
                    self.authority_records_valid = false;
                    continue;
                }
                self.pending_server_properties_digests.push(*byte);
                if self.pending_server_properties_digests.len() == 128 {
                    let digests = String::from_utf8(std::mem::take(
                        &mut self.pending_server_properties_digests,
                    ))
                    .ok();
                    self.loaded_properties_digest =
                        digests.as_ref().map(|value| value[..64].to_owned());
                    self.raw_server_properties_sha256 = digests.map(|value| value[64..].to_owned());
                    self.reading_loaded_properties_digest = false;
                    if self.loaded_properties_digest.is_some()
                        && self.raw_server_properties_sha256.is_some()
                    {
                        self.authority_records_seen += 1;
                        observed.push("LOADED_SERVER_PROPERTIES");
                    } else {
                        self.authority_records_valid = false;
                    }
                }
                continue;
            }
            let limit = if self.require_promotion_state { 6 } else { 4 };
            if self.authority_records_seen < limit
                && EXPECTED_RECORDS.get(self.authority_records_seen) == Some(byte)
            {
                let label = match *byte {
                    b'H' => "HOOK",
                    b'R' => "REDIRECT",
                    b'C' => {
                        if self.loaded_properties_digest.is_some() {
                            self.authority_records_valid = false;
                            continue;
                        }
                        self.reading_loaded_properties_digest = true;
                        continue;
                    }
                    b'D' => {
                        if self.loaded_properties_digest.is_none() {
                            self.authority_records_valid = false;
                            continue;
                        }
                        self.minecraft_ready = true;
                        "MINECRAFT_SERVER_READY"
                    }
                    b'S' => {
                        self.promotion_world_state_restored = true;
                        "PROMOTION_WORLD_STATE"
                    }
                    b'P' => {
                        self.promotion_player_restored = true;
                        "PROMOTION_PLAYER"
                    }
                    _ => unreachable!("expected readiness byte is a known record"),
                };
                observed.push(label);
                self.authority_records_seen += 1;
            } else {
                self.authority_records_valid = false;
            }
        }
        observed
    }
}

#[cfg(target_os = "linux")]
fn is_minecraft_server_done_line(line: &str) -> bool {
    let line = line.trim_end_matches(['\r', '\n']);
    let Some(after_open) = line.strip_prefix('[') else {
        return false;
    };
    let Some((timestamp, message)) = after_open.split_once("] ") else {
        return false;
    };
    let mut time_parts = timestamp.split(':');
    let valid_timestamp = matches!(
        (time_parts.next(), time_parts.next(), time_parts.next(), time_parts.next()),
        (Some(hours), Some(minutes), Some(seconds), None)
            if hours.len() == 2
                && hours.bytes().all(|byte| byte.is_ascii_digit())
                && minutes.len() == 2
                && minutes.bytes().all(|byte| byte.is_ascii_digit())
                && seconds.len() == 2
                && seconds.bytes().all(|byte| byte.is_ascii_digit())
    );
    if !valid_timestamp {
        return false;
    }
    let Some(elapsed) = message
        .strip_prefix("[Server thread/INFO] (Minecraft) Done (")
        .and_then(|message| message.strip_suffix(")! For help, type \"help\""))
        .and_then(|message| message.strip_suffix('s'))
    else {
        return false;
    };
    elapsed
        .parse::<f64>()
        .is_ok_and(|seconds| seconds.is_finite() && seconds >= 0.0)
}

#[cfg(target_os = "linux")]
#[derive(Debug)]
struct FullJavaStartupInputs {
    universe: String,
    temporary_directory: String,
    native_agent: String,
}

#[cfg(target_os = "linux")]
struct Phase8PromotionStartupProbe {
    token: String,
    runtime_inputs_digest: String,
    server_properties_digest: String,
    server_properties_raw_sha256: String,
    loaded_server_properties_digest: String,
    expected_sequence: u64,
    player_uuid: String,
    expected_diamonds: i32,
}

#[cfg(target_os = "linux")]
impl Phase8PromotionStartupProbe {
    fn matches_hybrid_loaded_server_properties(&self, loaded_digest: &str) -> bool {
        self.loaded_server_properties_digest == loaded_digest
    }
}

#[cfg(target_os = "linux")]
struct Phase8PromotionInputsFingerprint {
    runtime_digest: String,
    server_properties: ServerPropertiesFingerprint,
}

#[cfg(target_os = "linux")]
struct ServerPropertiesFingerprint {
    digest: String,
    raw_sha256: Option<String>,
    properties: Option<JavaProperties>,
}

#[cfg(target_os = "linux")]
impl ServerPropertiesFingerprint {
    fn matches_loaded_properties(&self, loaded_digest: &str) -> bool {
        self.properties
            .as_ref()
            .is_some_and(|properties| properties.canonical_digest() == loaded_digest)
    }
}

#[cfg(target_os = "linux")]
struct Phase8HybridWorkerCompletion {
    exit_code: i32,
    evidence: Phase8PromotionWorkerEvidence,
    server_properties: ServerPropertiesFingerprint,
    loaded_server_properties_digest: String,
}

const MAX_LAUNCH_CONFIG_BYTES: u64 = 16 * 1024 * 1024;
const MAX_LAUNCH_ATTESTATION_BYTES: u64 = 64 * 1024;
const MAX_MOD_FILES: usize = 16_384;
const MAX_MOD_DIRECTORY_ENTRIES: usize = 65_536;
const MAX_MOD_FILE_BYTES: u64 = 8 * 1024 * 1024 * 1024;
const MAX_MODPACK_BYTES: u64 = 16 * 1024 * 1024 * 1024;
const MAX_MOD_DIRECTORY_DEPTH: usize = 16;
const LOOM_SERVER_LAUNCHER: &str = "net.fabricmc.devlaunchinjector.Main";
const FABRIC_SERVER_MAIN: &str = "net.fabricmc.loader.impl.launch.knot.KnotServer";
const PHASE4_RUN_MARKER: &str = ".rs-fabric-phase4-generated";
const PHASE4_RUN_MARKER_CONTENT: &str = "generated by writeEmbeddedRuntimeConfig";
#[cfg(target_os = "linux")]
const PHASE8_WORKER_STARTUP_TIMEOUT: Duration = Duration::from_secs(900);
#[cfg(target_os = "linux")]
const FULL_JAVA_STARTUP_TIMEOUT: Duration = Duration::from_secs(900);

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum StartupMode {
    FullJava,
}

#[derive(Clone, Debug, Eq, PartialEq)]
pub enum LaunchOutcome {
    FullJava { exit_code: i32 },
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct ModFileFingerprint {
    relative_path: String,
    byte_length: u64,
    sha256: String,
}

#[derive(Clone, Debug, Eq, PartialEq)]
struct ModDirectoryFingerprint {
    relative_path: String,
    child_names: Vec<String>,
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
    directories: Vec<ModDirectoryFingerprint>,
    digest: String,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct FabricLaunchConfig {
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
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct GeneratedLaunchAttestation {
    #[serde(rename = "embeddedRuntimeConfigSha256")]
    embedded_runtime_config_sha256: String,
    #[serde(rename = "classpathSha256")]
    classpath_sha256: String,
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
    dli_launch_config_bytes: Vec<u8>,
    fingerprint: Option<ModpackFingerprint>,
    fingerprint_failure: Option<String>,
}

#[cfg(target_os = "linux")]
struct DliLaunchConfigSnapshot {
    file: File,
}

#[cfg(target_os = "linux")]
impl DliLaunchConfigSnapshot {
    fn create(bytes: &[u8]) -> Result<Self, String> {
        Self::create_named(bytes, "rs-fabric-dli-config")
    }

    fn create_named(bytes: &[u8], name: &str) -> Result<Self, String> {
        const REQUIRED_SEALS: libc::c_int =
            libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
        let name = std::ffi::CString::new(name)
            .map_err(|_| "immutable config memfd name contains a NUL byte".to_string())?;
        // SAFETY: memfd_create reads the NUL-terminated name and returns one
        // owned descriptor or -1; the descriptor is immediately wrapped below.
        let descriptor = unsafe {
            libc::memfd_create(name.as_ptr(), libc::MFD_CLOEXEC | libc::MFD_ALLOW_SEALING)
        };
        if descriptor == -1 {
            return Err(format!(
                "cannot create immutable config memfd: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: descriptor was returned by memfd_create and is transferred
        // into exactly one File owner.
        let mut file = unsafe { File::from_raw_fd(descriptor) };
        file.write_all(bytes)
            .map_err(|error| format!("cannot write Loom config memfd: {error}"))?;
        // SAFETY: F_ADD_SEALS only changes immutable memfd metadata for this
        // valid descriptor; all requested seals are supported by Linux memfd.
        let sealed = unsafe { libc::fcntl(file.as_raw_fd(), libc::F_ADD_SEALS, REQUIRED_SEALS) };
        if sealed == -1 {
            return Err(format!(
                "cannot seal Loom config memfd: {}",
                std::io::Error::last_os_error()
            ));
        }
        // SAFETY: F_GET_SEALS reads the immutable-seal mask for this live memfd.
        let actual_seals = unsafe { libc::fcntl(file.as_raw_fd(), libc::F_GET_SEALS) };
        if actual_seals == -1 || actual_seals & REQUIRED_SEALS != REQUIRED_SEALS {
            return Err("config memfd did not retain all required immutability seals".into());
        }
        Ok(Self { file })
    }

    fn descriptor_number(&self) -> i32 {
        self.file.as_raw_fd()
    }

    fn path(&self) -> PathBuf {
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

/// Runs the Linux-only Phase 8 F transition proof with one authority lease held
/// by this process across the separate Hybrid worker and FullJava server.
pub fn run_phase8_promotion_smoke(config_path: &Path) -> Result<LaunchOutcome, String> {
    #[cfg(target_os = "linux")]
    {
        run_phase8_promotion_smoke_linux(config_path, take_phase8_smoke_private_readiness_writer()?)
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = config_path;
        Err(
            "Phase 8 Hybrid-to-FullJava promotion requires the Linux world descriptor backend"
                .into(),
        )
    }
}

#[cfg(target_os = "linux")]
fn run_phase8_promotion_smoke_linux(
    config_path: &Path,
    smoke_private_readiness: Option<File>,
) -> Result<LaunchOutcome, String> {
    let resolved = resolve_launch(config_path)?;
    let token = std::env::var("RS_FABRIC_PHASE8_PROMOTION_TOKEN")
        .map_err(|_| "RS_FABRIC_PHASE8_PROMOTION_TOKEN is required for Phase 8 F".to_string())?;
    if token.is_empty()
        || token.len() > 64
        || !token
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
    {
        return Err(
            "Phase 8 promotion token must be 1 to 64 ASCII letters, digits, or hyphens".into(),
        );
    }
    let player_uuid = Uuid::parse_str(
        &std::env::var("RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID").map_err(|_| {
            "RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID is required for Phase 8 F".to_string()
        })?,
    )
    .map_err(|error| format!("Phase 8 promotion player UUID is invalid: {error}"))?
    .to_string();
    let gate = std::env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE")
        .map(PathBuf::from)
        .ok_or_else(|| {
            "Phase 8 promotion requires a protocol gate for player save setup".to_string()
        })?;
    if !gate.is_absolute() || gate.exists() {
        return Err(format!(
            "Phase 8 promotion protocol gate must be an unused absolute path: {}",
            gate.display()
        ));
    }

    let native_agent = expected_world_authority_native_agent(&resolved.config.working_directory)?;
    let java_executable = java17_executable()?;
    let pinned_inputs =
        fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)?;
    let server_properties_input_raw_sha256 = pinned_inputs
        .server_properties
        .raw_sha256
        .as_deref()
        .ok_or_else(|| {
            "Phase 8 promotion requires a present server.properties startup snapshot".to_string()
        })?;
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_INPUTS_PINNED digest={} server_properties={} profile={}",
        pinned_inputs.runtime_digest,
        pinned_inputs.server_properties.digest,
        resolved
            .fingerprint
            .as_ref()
            .map_or("unavailable", |fingerprint| fingerprint.digest.as_str())
    );
    let startup_inputs = prepare_full_java_startup_inputs(
        &resolved.game_directory,
        &native_agent,
        std::env::var_os("TMPDIR").map(PathBuf::from),
    )?;
    let prepared_world = prepare_world_root(&resolved.game_directory, &resolved.world_name)?;
    let world_authority = WorldAuthorityLease::acquire_prepared(prepared_world)?;
    let world_id = world_authority.world_id();
    let world_root = world_authority.world_root().to_path_buf();
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_AUTHORITY_HELD world_id={world_id} root={}",
        world_root.display()
    );
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_PROFILE_FIXED minecraft={} loader={} fabric_api={} fingerprint={} world_name={} world_id={world_id}",
        resolved.config.minecraft_version,
        resolved.config.fabric_loader_version,
        resolved.config.fabric_api_version,
        resolved
            .fingerprint
            .as_ref()
            .map_or("unavailable", |fingerprint| fingerprint.digest.as_str()),
        resolved.world_name
    );

    let launch_config_snapshot = DliLaunchConfigSnapshot::create_named(
        &resolved.launch_config_bytes,
        "rs-fabric-phase8-launch",
    )?;
    let dli_config_snapshot = DliLaunchConfigSnapshot::create(&resolved.dli_launch_config_bytes)?;
    let handoff = world_authority.prepare_child_handoff()?;
    let authority_fd = handoff.descriptor_number();
    let (readiness_reader, readiness_writer) = child_authority_readiness_pipe()?;
    let readiness_fd = readiness_writer.as_raw_fd();
    let (promotion_evidence_reader, promotion_evidence_writer) =
        child_phase8_promotion_evidence_pipe()?;
    let promotion_evidence_fd = promotion_evidence_writer.as_raw_fd();
    let launch_config_fd = launch_config_snapshot.descriptor_number();
    let dli_config_fd = dli_config_snapshot.descriptor_number();
    let executable = std::env::current_exe()
        .map_err(|error| format!("cannot resolve the Rust supervisor executable: {error}"))?;
    let mut command = Command::new(executable);
    command
        .arg("--phase8-hybrid-worker")
        .current_dir(&resolved.game_directory)
        .env("TMPDIR", &startup_inputs.temporary_directory)
        .env(
            "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG",
            format!("/proc/self/fd/{launch_config_fd}"),
        )
        .env("RS_FABRIC_GAME_DIRECTORY", &resolved.game_directory)
        .env("RS_FABRIC_PHASE4_MODE", "phase8-guard")
        .env("RS_FABRIC_PHASE8_PROMOTION_WORKER", "1")
        .env("RS_FABRIC_WORLD_AUTHORITY_FD", authority_fd.to_string())
        .env(
            "RS_FABRIC_WORLD_AUTHORITY_READINESS_FD",
            readiness_fd.to_string(),
        )
        .env(
            "RS_FABRIC_PHASE8_PROMOTION_EVIDENCE_FD",
            promotion_evidence_fd.to_string(),
        )
        .env("RS_FABRIC_DLI_CONFIG_FD", dli_config_fd.to_string())
        .env("RS_FABRIC_WORLD_AUTHORITY_AGENT", &native_agent)
        .env("RS_FABRIC_WORLD_ROOT", &world_root)
        .env("RS_FABRIC_WORLD_ID", world_id.to_string())
        .env("RS_FABRIC_RESOLVED_WORLD_NAME", &resolved.world_name)
        .env("RS_FABRIC_PHASE8_PROMOTION_TOKEN", &token)
        .env("RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID", &player_uuid)
        .env(
            "RS_FABRIC_PHASE8_SERVER_PROPERTIES_INPUT_RAW_SHA256",
            server_properties_input_raw_sha256,
        )
        .stdin(Stdio::inherit())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    clear_java_launcher_injection_environment(&mut command);
    command.env_remove("RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA");
    command.env_remove(PHASE8_SMOKE_PRIVATE_READINESS_FD);
    let child = world_authority.spawn_child_with_inherited_fds(
        &mut command,
        &handoff,
        &[
            readiness_fd,
            promotion_evidence_fd,
            launch_config_fd,
            dli_config_fd,
        ],
    )?;
    let worker_pid = child.id();
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED pid={worker_pid} world_id={world_id} authority_fd={authority_fd}"
    );
    drop(readiness_writer);
    drop(promotion_evidence_writer);
    drop(handoff);
    let worker_completion = supervise_phase8_hybrid_worker(
        child,
        readiness_reader,
        promotion_evidence_reader,
        &resolved.game_directory.join("server.properties"),
        pinned_inputs.server_properties.properties.as_ref(),
        &format!("phase8-promotion:{token}"),
        &player_uuid,
        PHASE8_WORKER_STARTUP_TIMEOUT,
    )?;
    drop(launch_config_snapshot);
    drop(dli_config_snapshot);

    let worker_exit_code = worker_completion.exit_code;
    if worker_exit_code != 0 {
        return Err(format!(
            "Phase 8 Hybrid worker returned {worker_exit_code}; refusing FULL_JAVA restart"
        ));
    }
    let saved_sequence = worker_completion.evidence.saved_state_sequence;
    world_authority.verify_visible_path()?;
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_EXITED pid={worker_pid} exit_code={worker_exit_code} world_id={world_id} saved_sequence={saved_sequence}"
    );

    let observed_runtime_inputs_digest =
        fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)?;
    if observed_runtime_inputs_digest.runtime_digest != pinned_inputs.runtime_digest {
        return Err(format!(
            "Phase 8 runtime inputs changed while Hybrid was running (pinned={}, observed={}); refusing FULL_JAVA restart",
            pinned_inputs.runtime_digest, observed_runtime_inputs_digest.runtime_digest
        ));
    }
    if observed_runtime_inputs_digest.server_properties.digest
        != worker_completion.server_properties.digest
    {
        return Err(format!(
            "Phase 8 server.properties changed after Hybrid became ready (pinned={}, observed={}); refusing FULL_JAVA restart",
            worker_completion.server_properties.digest,
            observed_runtime_inputs_digest.server_properties.digest
        ));
    }

    let promotion_probe = Phase8PromotionStartupProbe {
        token,
        runtime_inputs_digest: pinned_inputs.runtime_digest,
        server_properties_digest: worker_completion.server_properties.digest.clone(),
        server_properties_raw_sha256: worker_completion
            .server_properties
            .raw_sha256
            .clone()
            .ok_or_else(|| {
                "Phase 8 Hybrid worker completed without the raw server.properties SHA-256"
                    .to_string()
            })?,
        loaded_server_properties_digest: worker_completion.loaded_server_properties_digest,
        expected_sequence: saved_sequence,
        player_uuid,
        expected_diamonds: 3,
    };
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING world_id={world_id} saved_sequence={saved_sequence}"
    );
    let outcome = run_full_java_linux(
        resolved,
        Some(&world_authority),
        Some(&promotion_probe),
        smoke_private_readiness,
    )?;
    match outcome {
        LaunchOutcome::FullJava { exit_code: 0 } => {
            world_authority.verify_visible_path()?;
            println!(
                "PHASE8_PROMOTION_OK world_id={world_id} saved_sequence={saved_sequence} player_uuid={} diamonds=3 authority_held_across_worker_and_full_java=true",
                promotion_probe.player_uuid
            );
            Ok(outcome)
        }
        LaunchOutcome::FullJava { exit_code } => Err(format!(
            "Phase 8 FullJava restart did not complete the saved-state and player reconnect proof: exit_code={exit_code}"
        )),
    }
}

fn resolve_launch(config_path: &Path) -> Result<ResolvedLaunch, String> {
    let config_bytes =
        read_regular_file(config_path, MAX_LAUNCH_CONFIG_BYTES, "Fabric launch config")?;
    let config: FabricLaunchConfig = serde_json::from_slice(&config_bytes)
        .map_err(|error| format!("invalid Fabric launch config: {error}"))?;
    validate_launch_config(&config)?;
    let dli_launch_config_bytes =
        validate_generated_launch_config(config_path, &config, &config_bytes)?;

    let game_directory = match std::env::var_os("RS_FABRIC_GAME_DIRECTORY") {
        Some(directory) => PathBuf::from(directory),
        None => config.working_directory.clone(),
    };
    fs::create_dir_all(&game_directory).map_err(|error| {
        format!(
            "cannot create Fabric game directory {}: {error}",
            game_directory.display()
        )
    })?;
    let game_directory = game_directory.canonicalize().map_err(|error| {
        format!(
            "cannot resolve Fabric game directory {}: {error}",
            game_directory.display()
        )
    })?;

    let fingerprint_result = fingerprint_modpack(
        &game_directory.join("mods"),
        &config.minecraft_version,
        &config.fabric_loader_version,
        &config.fabric_api_version,
    );
    let (fingerprint, fingerprint_failure) = match fingerprint_result {
        Ok(fingerprint) => (Some(fingerprint), None),
        Err(reason) => (None, Some(reason)),
    };
    let properties_path = game_directory.join("server.properties");
    let world_name = match fs::symlink_metadata(&properties_path) {
        Ok(_) => load_properties_file(&properties_path)?
            .get("level-name")?
            .unwrap_or_else(|| "world".into()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => "world".into(),
        Err(error) => {
            return Err(format!(
                "cannot inspect server properties {}: {error}",
                properties_path.display()
            ));
        }
    };
    world_directory_for_level_name(&game_directory, &world_name)?;
    Ok(ResolvedLaunch {
        config,
        launch_config_bytes: config_bytes,
        game_directory,
        world_name,
        dli_launch_config_bytes,
        fingerprint,
        fingerprint_failure,
    })
}

fn validate_launch_config(config: &FabricLaunchConfig) -> Result<(), String> {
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
    if config.main_class != LOOM_SERVER_LAUNCHER {
        return Err(format!(
            "FULL_JAVA launch requires the Loom server launcher {LOOM_SERVER_LAUNCHER:?}, got {:?}",
            config.main_class
        ));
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
    let expected_agent = expected_observer_agent(&config.working_directory)?;
    let mut has_fabric_server_main = false;
    let mut has_observer_agent = false;
    let mut has_server_environment = false;
    let mut has_loom_config = false;
    for argument in &config.jvm_args {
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
            let configured_agent = Path::new(agent).canonicalize().map_err(|error| {
                format!("cannot resolve configured Java agent {agent:?}: {error}")
            })?;
            if configured_agent != expected_agent {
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
    if !has_fabric_server_main {
        return Err(format!(
            "Fabric launch config must select {FABRIC_SERVER_MAIN:?} through the Loom launcher"
        ));
    }
    if !has_observer_agent {
        return Err(
            "Fabric launch config is missing the generated post-Mixin observer agent".into(),
        );
    }
    if !has_server_environment || !has_loom_config {
        return Err(
            "Fabric launch config is missing its generated Loom server environment or launch config".into(),
        );
    }
    Ok(())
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
) -> Result<Vec<u8>, String> {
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
) -> Result<Vec<u8>, String> {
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

    Ok(dli_bytes)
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
    let mut directories = Vec::new();
    let mut total_bytes = 0_u64;
    let mut directory_entries = 0_usize;
    let root_metadata = match fs::symlink_metadata(mods_directory) {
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
        Ok(metadata) => {
            collect_mod_files(
                mods_directory,
                &metadata,
                &mut files,
                &mut directories,
                &mut total_bytes,
                &mut directory_entries,
            )?;
            Some(metadata)
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(error) => {
            return Err(format!(
                "cannot inspect Mod directory {}: {error}",
                mods_directory.display()
            ))
        }
    };
    files.sort_by(|first, second| first.relative_path.cmp(&second.relative_path));
    directories.sort_by(|first, second| first.relative_path.cmp(&second.relative_path));

    let mut hasher = Sha256::new();
    hash_field(&mut hasher, b"rs-fabric-modpack-fingerprint-v2");
    hash_field(&mut hasher, minecraft_version.as_bytes());
    hash_field(&mut hasher, fabric_loader_version.as_bytes());
    hash_field(&mut hasher, fabric_api_version.as_bytes());
    hash_field(&mut hasher, b"mods-directory-state");
    hash_field(
        &mut hasher,
        if root_metadata.is_some() {
            b"present"
        } else {
            b"absent"
        },
    );
    for directory in &directories {
        hash_field(&mut hasher, b"directory");
        hash_field(&mut hasher, directory.relative_path.as_bytes());
        hash_field(
            &mut hasher,
            &(directory.child_names.len() as u64).to_le_bytes(),
        );
        for child_name in &directory.child_names {
            hash_field(&mut hasher, child_name.as_bytes());
        }
    }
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
        directories,
        digest: encode_hex(&hasher.finalize()),
    })
}

#[cfg(target_os = "linux")]
fn fingerprint_server_properties(path: &Path) -> Result<ServerPropertiesFingerprint, String> {
    const MAX_SERVER_PROPERTIES_BYTES: u64 = 1024 * 1024;

    let metadata = match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.file_type().is_symlink() => {
            return Err(format!(
                "Phase 8 server.properties must not be a symbolic link: {}",
                path.display()
            ));
        }
        Ok(metadata) if metadata.is_file() => metadata,
        Ok(_) => {
            return Err(format!(
                "Phase 8 server.properties must be a regular file: {}",
                path.display()
            ));
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            let mut hasher = Sha256::new();
            hash_field(&mut hasher, b"rs-fabric-phase8-server-properties-v1");
            hash_field(&mut hasher, b"absent");
            return Ok(ServerPropertiesFingerprint {
                digest: encode_hex(&hasher.finalize()),
                raw_sha256: None,
                properties: None,
            });
        }
        Err(error) => {
            return Err(format!(
                "cannot inspect Phase 8 server.properties {}: {error}",
                path.display()
            ));
        }
    };

    let file = open_absolute_regular_file(path, "Phase 8 server.properties")?;
    let opened_metadata = file.metadata().map_err(|error| {
        format!(
            "cannot inspect opened Phase 8 server.properties {}: {error}",
            path.display()
        )
    })?;
    if mod_file_metadata_snapshot(&opened_metadata) != mod_file_metadata_snapshot(&metadata) {
        return Err(format!(
            "Phase 8 server.properties changed while opening: {}",
            path.display()
        ));
    }
    let mut bytes = Vec::new();
    file.take(MAX_SERVER_PROPERTIES_BYTES + 1)
        .read_to_end(&mut bytes)
        .map_err(|error| {
            format!(
                "cannot read Phase 8 server.properties {}: {error}",
                path.display()
            )
        })?;
    if bytes.len() as u64 > MAX_SERVER_PROPERTIES_BYTES {
        return Err(format!(
            "Phase 8 server.properties exceeds {MAX_SERVER_PROPERTIES_BYTES} bytes: {}",
            path.display()
        ));
    }
    let after = fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot re-inspect Phase 8 server.properties {}: {error}",
            path.display()
        )
    })?;
    if !after.is_file()
        || after.file_type().is_symlink()
        || mod_file_metadata_snapshot(&after) != mod_file_metadata_snapshot(&metadata)
    {
        return Err(format!(
            "Phase 8 server.properties changed while fingerprinting: {}",
            path.display()
        ));
    }
    let properties = parse_properties(&bytes)?;
    let raw_sha256 = encode_hex(&Sha256::digest(&bytes));
    let mut hasher = Sha256::new();
    hash_field(&mut hasher, b"rs-fabric-phase8-server-properties-v1");
    hash_field(&mut hasher, b"present");
    hash_field(&mut hasher, &bytes);
    Ok(ServerPropertiesFingerprint {
        digest: encode_hex(&hasher.finalize()),
        raw_sha256: Some(raw_sha256),
        properties: Some(properties),
    })
}

#[cfg(target_os = "linux")]
fn validate_server_properties_world_name(
    properties: Option<&JavaProperties>,
    resolved_world_name: &str,
) -> Result<(), String> {
    let fingerprinted_world_name = properties
        .map(|properties| properties.get("level-name"))
        .transpose()?
        .flatten()
        .unwrap_or_else(|| "world".to_string());
    if fingerprinted_world_name != resolved_world_name {
        return Err(format!(
            "Phase 8 server.properties level-name changed between launch resolution and the pre-claim fingerprint (resolved={resolved_world_name:?}, fingerprinted={fingerprinted_world_name:?})"
        ));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn fingerprint_phase8_promotion_inputs(
    resolved: &ResolvedLaunch,
    native_agent: &Path,
    java_executable: &Path,
) -> Result<Phase8PromotionInputsFingerprint, String> {
    let expected_modpack = resolved.fingerprint.as_ref().ok_or_else(|| {
        format!(
            "Phase 8 promotion requires a verified Modpack fingerprint before world claim: {}",
            resolved
                .fingerprint_failure
                .as_deref()
                .unwrap_or("fingerprint is unavailable")
        )
    })?;
    if !expected_modpack
        .files
        .iter()
        .any(|file| file.relative_path == "rs-fabric-noop-mod.jar")
    {
        return Err(
            "Phase 8 promotion requires the exact rs-fabric-noop-mod.jar fixture in mods/".into(),
        );
    }
    let observed_modpack = fingerprint_modpack(
        &resolved.game_directory.join("mods"),
        &resolved.config.minecraft_version,
        &resolved.config.fabric_loader_version,
        &resolved.config.fabric_api_version,
    )?;
    if &observed_modpack != expected_modpack {
        return Err("Modpack changed after its Phase 8 launch profile was resolved".into());
    }

    let mut artifact_paths =
        std::env::split_paths(std::ffi::OsStr::new(&resolved.config.classpath)).collect::<Vec<_>>();
    if artifact_paths.is_empty() {
        return Err("Phase 8 launch classpath is empty".into());
    }
    for argument in &resolved.config.jvm_args {
        if let Some(agent) = argument.strip_prefix("-javaagent:") {
            let agent_path = agent.split_once('=').map_or(agent, |(path, _)| path);
            artifact_paths.push(PathBuf::from(agent_path));
        }
    }
    artifact_paths.push(native_agent.to_path_buf());
    artifact_paths.push(java_executable.to_path_buf());
    let server_properties_path = resolved.game_directory.join("server.properties");
    let server_properties = fingerprint_server_properties(&server_properties_path)?;
    validate_server_properties_world_name(
        server_properties.properties.as_ref(),
        &resolved.world_name,
    )?;
    let mod_config_directory = resolved.game_directory.join("config");
    let mod_config_metadata = match fs::symlink_metadata(&mod_config_directory) {
        Ok(metadata) if metadata.file_type().is_symlink() => {
            return Err(format!(
                "Phase 8 Mod config directory must not be a symbolic link: {}",
                mod_config_directory.display()
            ));
        }
        Ok(metadata) if metadata.is_dir() => {
            artifact_paths.push(mod_config_directory.clone());
            Some(metadata)
        }
        Ok(_) => {
            return Err(format!(
                "Phase 8 Mod config path must be a directory: {}",
                mod_config_directory.display()
            ));
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => None,
        Err(error) => {
            return Err(format!(
                "cannot inspect Phase 8 Mod config directory {}: {error}",
                mod_config_directory.display()
            ));
        }
    };
    let java_home = java_executable
        .parent()
        .and_then(Path::parent)
        .ok_or_else(|| "configured Java executable has no JDK home".to_string())?;
    // The child loads JVM native libraries and runtime configuration lazily.
    // Pin the complete JDK runtime directories so a same-path replacement of
    // libjava/libnio/libjli or a security/network config cannot evade the
    // Hybrid-to-FullJava continuity check.
    for relative in ["release", "lib", "conf"] {
        artifact_paths.push(java_home.join(relative));
    }

    let dli_text = std::str::from_utf8(&resolved.dli_launch_config_bytes)
        .map_err(|error| format!("attested DLI launch config is not UTF-8: {error}"))?;
    for line in dli_text.lines() {
        if let Some((key, value)) = line.trim().split_once('=') {
            if matches!(key, "log4j.configurationFile" | "fabric.remapClasspathFile") {
                artifact_paths.push(PathBuf::from(value));
            }
        }
    }

    let mut unique_paths = Vec::new();
    for path in artifact_paths {
        if !path.is_absolute() {
            return Err(format!(
                "Phase 8 runtime input path must be absolute: {}",
                path.display()
            ));
        }
        if !unique_paths.contains(&path) {
            unique_paths.push(path);
        }
    }
    if unique_paths.len() > 512 {
        return Err(format!(
            "Phase 8 runtime input count exceeds the 512-artifact limit: {}",
            unique_paths.len()
        ));
    }

    let mut hasher = Sha256::new();
    hash_field(&mut hasher, b"rs-fabric-phase8-promotion-inputs-v6");
    hash_field(&mut hasher, expected_modpack.digest.as_bytes());
    hash_field(&mut hasher, resolved.config.main_class.as_bytes());
    hash_field(&mut hasher, resolved.config.classpath.as_bytes());
    for argument in &resolved.config.jvm_args {
        hash_field(&mut hasher, argument.as_bytes());
    }
    for argument in &resolved.config.program_args {
        hash_field(&mut hasher, argument.as_bytes());
    }
    hash_field(
        &mut hasher,
        &Sha256::digest(&resolved.dli_launch_config_bytes),
    );
    hash_field(&mut hasher, b"mod-config-directory-state");
    hash_field(
        &mut hasher,
        if mod_config_metadata.is_some() {
            b"present"
        } else {
            b"absent"
        },
    );

    let mut runtime_artifact_bytes = 0_u64;
    let mut runtime_artifact_entries = 0_usize;
    let mut runtime_artifact_files = Vec::new();
    let mut runtime_artifact_directories = Vec::new();
    for path in unique_paths {
        let canonical_path = path.canonicalize().map_err(|error| {
            format!(
                "cannot resolve Phase 8 runtime input {}: {error}",
                path.display()
            )
        })?;
        if canonical_path != path {
            return Err(format!(
                "Phase 8 runtime input path must not traverse symbolic links or aliases: {}",
                path.display()
            ));
        }
        let metadata = fs::symlink_metadata(&path).map_err(|error| {
            format!(
                "cannot inspect Phase 8 runtime input {}: {error}",
                path.display()
            )
        })?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "Phase 8 runtime input must not be a symbolic link: {}",
                path.display()
            ));
        }
        let label = path.to_str().ok_or_else(|| {
            format!(
                "Phase 8 runtime input path is not valid UTF-8: {}",
                path.display()
            )
        })?;
        hash_field(&mut hasher, label.as_bytes());
        if metadata.is_dir() {
            let start = runtime_artifact_files.len();
            let directory_start = runtime_artifact_directories.len();
            collect_mod_files(
                &path,
                &metadata,
                &mut runtime_artifact_files,
                &mut runtime_artifact_directories,
                &mut runtime_artifact_bytes,
                &mut runtime_artifact_entries,
            )?;
            for file in &mut runtime_artifact_files[start..] {
                file.relative_path = format!("{label}/{}", file.relative_path);
            }
            // The collector has already appended this root's entries above;
            // prefix only those records, keeping previous artifact roots intact.
            for directory in &mut runtime_artifact_directories[directory_start..] {
                directory.relative_path = if directory.relative_path.is_empty() {
                    label.to_owned()
                } else {
                    format!("{label}/{}", directory.relative_path)
                };
            }
        } else if metadata.is_file() {
            runtime_artifact_files.push(fingerprint_regular_file(
                &path,
                label,
                &metadata,
                &mut runtime_artifact_bytes,
            )?);
        } else {
            return Err(format!(
                "Phase 8 runtime input must be a regular file or directory: {}",
                path.display()
            ));
        }
    }
    runtime_artifact_files.sort_by(|first, second| {
        first
            .relative_path
            .cmp(&second.relative_path)
            .then_with(|| first.sha256.cmp(&second.sha256))
    });
    runtime_artifact_directories
        .sort_by(|first, second| first.relative_path.cmp(&second.relative_path));
    for directory in &runtime_artifact_directories {
        hash_field(&mut hasher, b"runtime-directory");
        hash_field(&mut hasher, directory.relative_path.as_bytes());
        hash_field(
            &mut hasher,
            &(directory.child_names.len() as u64).to_le_bytes(),
        );
        for child_name in &directory.child_names {
            hash_field(&mut hasher, child_name.as_bytes());
        }
    }
    for file in &runtime_artifact_files {
        hash_field(&mut hasher, file.relative_path.as_bytes());
        hash_field(&mut hasher, &file.byte_length.to_le_bytes());
        hash_field(&mut hasher, file.sha256.as_bytes());
    }
    let server_properties_after = fingerprint_server_properties(&server_properties_path)?;
    if server_properties_after.digest != server_properties.digest {
        return Err(format!(
            "server.properties changed while fingerprinting: {}",
            server_properties_path.display()
        ));
    }
    match (
        &mod_config_metadata,
        fs::symlink_metadata(&mod_config_directory),
    ) {
        (None, Err(error)) if error.kind() == std::io::ErrorKind::NotFound => {}
        (Some(initial), Ok(after))
            if after.is_dir()
                && !after.file_type().is_symlink()
                && same_linux_directory_metadata(&after, initial) => {}
        _ => {
            return Err(format!(
                "Mod config directory changed while fingerprinting: {}",
                mod_config_directory.display()
            ));
        }
    }
    Ok(Phase8PromotionInputsFingerprint {
        runtime_digest: encode_hex(&hasher.finalize()),
        server_properties,
    })
}

fn fingerprint_regular_file(
    path: &Path,
    label: &str,
    initial_metadata: &Metadata,
    total_bytes: &mut u64,
) -> Result<ModFileFingerprint, String> {
    if !initial_metadata.is_file() || initial_metadata.len() > MAX_MOD_FILE_BYTES {
        return Err(format!(
            "runtime input must be a regular file within the per-file byte limit: {}",
            path.display()
        ));
    }
    #[cfg(target_os = "linux")]
    let file = open_absolute_regular_file(path, "Phase 8 runtime input")?;
    #[cfg(not(target_os = "linux"))]
    let file = open_regular_file(path, "Phase 8 runtime input")?;
    let opened_metadata = file.metadata().map_err(|error| {
        format!(
            "cannot inspect opened runtime input {}: {error}",
            path.display()
        )
    })?;
    if mod_file_metadata_snapshot(&opened_metadata) != mod_file_metadata_snapshot(initial_metadata)
    {
        return Err(format!(
            "runtime input changed while fingerprinting: {}",
            path.display()
        ));
    }
    let fingerprint = fingerprint_opened_regular_file(file, label, total_bytes)?;
    #[cfg(target_os = "linux")]
    let path_after = open_absolute_regular_file(path, "Phase 8 runtime input recheck")?;
    #[cfg(not(target_os = "linux"))]
    let path_after = open_regular_file(path, "Phase 8 runtime input recheck")?;
    let path_after_metadata = path_after.metadata().map_err(|error| {
        format!(
            "cannot re-inspect runtime input path {}: {error}",
            path.display()
        )
    })?;
    if mod_file_metadata_snapshot(&path_after_metadata)
        != mod_file_metadata_snapshot(initial_metadata)
    {
        return Err(format!(
            "runtime input changed while fingerprinting: {}",
            path.display()
        ));
    }
    Ok(fingerprint)
}

fn fingerprint_opened_regular_file(
    mut file: File,
    label: &str,
    total_bytes: &mut u64,
) -> Result<ModFileFingerprint, String> {
    let initial_metadata = file
        .metadata()
        .map_err(|error| format!("cannot inspect opened fingerprint input {label}: {error}"))?;
    if !initial_metadata.is_file() || initial_metadata.len() > MAX_MOD_FILE_BYTES {
        return Err(format!(
            "fingerprint input must be a regular file within the per-file byte limit: {label}"
        ));
    }
    *total_bytes = total_bytes
        .checked_add(initial_metadata.len())
        .ok_or_else(|| "fingerprint input byte count overflow".to_string())?;
    if *total_bytes > MAX_MODPACK_BYTES {
        return Err(format!(
            "fingerprint inputs exceed the {MAX_MODPACK_BYTES}-byte limit"
        ));
    }
    let mut hasher = Sha256::new();
    let mut buffer = [0_u8; 64 * 1024];
    let mut bytes_read = 0_u64;
    loop {
        let count = file
            .read(&mut buffer)
            .map_err(|error| format!("cannot hash fingerprint input {label}: {error}"))?;
        if count == 0 {
            break;
        }
        bytes_read = bytes_read
            .checked_add(count as u64)
            .ok_or_else(|| format!("fingerprint input size overflow: {label}"))?;
        if bytes_read > initial_metadata.len() {
            return Err(format!("fingerprint input changed while hashing: {label}"));
        }
        hasher.update(&buffer[..count]);
    }
    let final_metadata = file
        .metadata()
        .map_err(|error| format!("cannot re-inspect fingerprint input {label}: {error}"))?;
    if bytes_read != initial_metadata.len()
        || mod_file_metadata_snapshot(&final_metadata)
            != mod_file_metadata_snapshot(&initial_metadata)
    {
        return Err(format!("fingerprint input changed while hashing: {label}"));
    }
    Ok(ModFileFingerprint {
        relative_path: label.to_owned(),
        byte_length: bytes_read,
        sha256: encode_hex(&hasher.finalize()),
    })
}

#[cfg(target_os = "linux")]
#[derive(Clone, Debug, Eq, PartialEq)]
struct LinuxFingerprintStat {
    device: u64,
    inode: u64,
    mode: u32,
    size: i64,
    modified_seconds: i64,
    modified_nanoseconds: i64,
    changed_seconds: i64,
    changed_nanoseconds: i64,
}

#[cfg(target_os = "linux")]
impl LinuxFingerprintStat {
    fn from_stat(stat: &libc::stat) -> Self {
        Self {
            device: stat.st_dev,
            inode: stat.st_ino,
            mode: stat.st_mode,
            size: stat.st_size,
            modified_seconds: stat.st_mtime,
            modified_nanoseconds: stat.st_mtime_nsec,
            changed_seconds: stat.st_ctime,
            changed_nanoseconds: stat.st_ctime_nsec,
        }
    }

    fn from_metadata(metadata: &Metadata) -> Self {
        use std::os::unix::fs::MetadataExt;
        Self {
            device: metadata.dev(),
            inode: metadata.ino(),
            mode: metadata.mode(),
            size: metadata.size() as i64,
            modified_seconds: metadata.mtime(),
            modified_nanoseconds: metadata.mtime_nsec(),
            changed_seconds: metadata.ctime(),
            changed_nanoseconds: metadata.ctime_nsec(),
        }
    }

    fn file_type(&self) -> u32 {
        self.mode & libc::S_IFMT
    }

    fn same_directory(&self, other: &Self) -> bool {
        // Directory st_size is not a portable measure of contents. Some
        // mounted filesystems (including FUSE-backed NTFS) report different
        // values before and after enumeration without any directory mutation.
        // Identity, timestamps, and the separately captured child-name list
        // provide the race checks we need for directories.
        self.device == other.device
            && self.inode == other.inode
            && self.mode == other.mode
            && self.modified_seconds == other.modified_seconds
            && self.modified_nanoseconds == other.modified_nanoseconds
            && self.changed_seconds == other.changed_seconds
            && self.changed_nanoseconds == other.changed_nanoseconds
    }
}

#[cfg(target_os = "linux")]
fn same_linux_directory_metadata(first: &Metadata, second: &Metadata) -> bool {
    LinuxFingerprintStat::from_metadata(first)
        .same_directory(&LinuxFingerprintStat::from_metadata(second))
}

#[cfg(target_os = "linux")]
enum CapturedLinuxEntry {
    Directory {
        name: Vec<u8>,
        state: CapturedLinuxDirectory,
    },
    File {
        name: Vec<u8>,
        snapshot: LinuxFingerprintStat,
    },
}

#[cfg(target_os = "linux")]
struct CapturedLinuxDirectory {
    components: Vec<Vec<u8>>,
    snapshot: LinuxFingerprintStat,
    child_names: Vec<Vec<u8>>,
    children: Vec<CapturedLinuxEntry>,
}

#[cfg(target_os = "linux")]
fn collect_mod_files(
    root: &Path,
    initial_root_metadata: &Metadata,
    files: &mut Vec<ModFileFingerprint>,
    directories: &mut Vec<ModDirectoryFingerprint>,
    total_bytes: &mut u64,
    directory_entries: &mut usize,
) -> Result<(), String> {
    let root_directory = open_absolute_directory(root, "fingerprint root")?;
    let opened_metadata = root_directory.metadata().map_err(|error| {
        format!(
            "cannot inspect opened fingerprint root {}: {error}",
            root.display()
        )
    })?;
    if !opened_metadata.is_dir()
        || !same_linux_directory_metadata(&opened_metadata, initial_root_metadata)
    {
        return Err(format!(
            "fingerprint root changed while opening: {}",
            root.display()
        ));
    }
    let captured = scan_linux_directory(
        &root_directory,
        Vec::new(),
        0,
        files,
        directories,
        total_bytes,
        directory_entries,
    )?;
    verify_linux_directory(&root_directory, &captured)?;

    let visible_root = open_absolute_directory(root, "fingerprint root recheck")?;
    let visible_metadata = visible_root.metadata().map_err(|error| {
        format!(
            "cannot re-inspect fingerprint root {}: {error}",
            root.display()
        )
    })?;
    if !LinuxFingerprintStat::from_metadata(&visible_metadata).same_directory(&captured.snapshot) {
        return Err(format!(
            "fingerprint root path changed while scanning: {} (captured={:?}, visible={:?})",
            root.display(),
            captured.snapshot,
            LinuxFingerprintStat::from_metadata(&visible_metadata)
        ));
    }
    Ok(())
}

#[cfg(not(target_os = "linux"))]
fn collect_mod_files(
    root: &Path,
    initial_root_metadata: &Metadata,
    files: &mut Vec<ModFileFingerprint>,
    directories: &mut Vec<ModDirectoryFingerprint>,
    total_bytes: &mut u64,
    directory_entries: &mut usize,
) -> Result<(), String> {
    let current = fs::symlink_metadata(root).map_err(|error| {
        format!(
            "cannot re-inspect fingerprint root {}: {error}",
            root.display()
        )
    })?;
    if current.file_type().is_symlink()
        || !current.is_dir()
        || mod_file_metadata_snapshot(&current) != mod_file_metadata_snapshot(initial_root_metadata)
    {
        return Err(format!(
            "fingerprint root changed while opening: {}",
            root.display()
        ));
    }
    collect_mod_files_portable(
        root,
        root,
        0,
        files,
        directories,
        total_bytes,
        directory_entries,
    )
}

#[cfg(not(target_os = "linux"))]
fn collect_mod_files_portable(
    root: &Path,
    directory: &Path,
    depth: usize,
    files: &mut Vec<ModFileFingerprint>,
    directories: &mut Vec<ModDirectoryFingerprint>,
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
    let mut child_names = Vec::with_capacity(entries.len());
    for entry in entries {
        let path = entry.path();
        let name = entry.file_name();
        let name_text = name
            .to_str()
            .ok_or_else(|| format!("Modpack input path is not valid UTF-8: {}", path.display()))?
            .to_owned();
        child_names.push(name_text);
        let metadata = fs::symlink_metadata(&path)
            .map_err(|error| format!("cannot inspect Modpack input {}: {error}", path.display()))?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "Modpack input must not be a symbolic link: {}",
                path.display()
            ));
        }
        if metadata.is_dir() {
            collect_mod_files_portable(
                root,
                &path,
                depth + 1,
                files,
                directories,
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
        let relative_path = path
            .strip_prefix(root)
            .map_err(|error| format!("cannot relativize Modpack input: {error}"))?
            .to_str()
            .ok_or_else(|| format!("Modpack input path is not valid UTF-8: {}", path.display()))?
            .replace(std::path::MAIN_SEPARATOR, "/");
        let fingerprint = fingerprint_regular_file(&path, &relative_path, &metadata, total_bytes)?;
        files.push(fingerprint);
    }
    let current = fs::symlink_metadata(directory).map_err(|error| {
        format!(
            "cannot re-inspect Mod directory {}: {error}",
            directory.display()
        )
    })?;
    if current.file_type().is_symlink() || !current.is_dir() {
        return Err(format!(
            "Mod directory changed while fingerprinting: {}",
            directory.display()
        ));
    }
    let relative_path = directory
        .strip_prefix(root)
        .map_err(|error| format!("cannot relativize Mod directory: {error}"))?
        .to_str()
        .ok_or_else(|| {
            format!(
                "Mod directory path is not valid UTF-8: {}",
                directory.display()
            )
        })?
        .replace(std::path::MAIN_SEPARATOR, "/");
    directories.push(ModDirectoryFingerprint {
        relative_path,
        child_names,
    });
    Ok(())
}

#[cfg(target_os = "linux")]
fn scan_linux_directory(
    directory: &File,
    components: Vec<Vec<u8>>,
    depth: usize,
    files: &mut Vec<ModFileFingerprint>,
    directories: &mut Vec<ModDirectoryFingerprint>,
    total_bytes: &mut u64,
    directory_entries: &mut usize,
) -> Result<CapturedLinuxDirectory, String> {
    if depth > MAX_MOD_DIRECTORY_DEPTH {
        return Err(format!(
            "Mod directory nesting exceeds {MAX_MOD_DIRECTORY_DEPTH}"
        ));
    }
    let before = linux_fstat(directory.as_raw_fd(), "fingerprint directory")?;
    if before.file_type() != libc::S_IFDIR {
        return Err("fingerprint traversal encountered a non-directory descriptor".into());
    }
    let child_names = linux_read_directory_names(directory.as_raw_fd())?;
    for _ in &child_names {
        increment_directory_entry_count(directory_entries, MAX_MOD_DIRECTORY_ENTRIES)?;
    }
    let child_names_text = child_names
        .iter()
        .map(|name| {
            std::str::from_utf8(name)
                .map(str::to_owned)
                .map_err(|_| "Modpack input path is not valid UTF-8".to_string())
        })
        .collect::<Result<Vec<_>, _>>()?;
    let relative_directory = linux_components_to_string(&components)?;

    let mut children = Vec::with_capacity(child_names.len());
    for name in &child_names {
        std::str::from_utf8(name)
            .map_err(|_| "Modpack input path is not valid UTF-8".to_string())?;
        let observed = linux_stat_at(directory.as_raw_fd(), name)?;
        let child_path = linux_components_to_string_with(&components, name)?;
        match observed.file_type() {
            libc::S_IFDIR => {
                let child = linux_open_child_checked(directory.as_raw_fd(), name, &observed, true)
                    .map_err(|error| format!("cannot open Mod directory {child_path}: {error}"))?;
                let mut child_components = components.clone();
                child_components.push(name.clone());
                let state = scan_linux_directory(
                    &child,
                    child_components,
                    depth + 1,
                    files,
                    directories,
                    total_bytes,
                    directory_entries,
                )?;
                children.push(CapturedLinuxEntry::Directory {
                    name: name.clone(),
                    state,
                });
            }
            libc::S_IFREG => {
                if files.len() >= MAX_MOD_FILES {
                    return Err(format!(
                        "Modpack exceeds the {MAX_MOD_FILES}-file fingerprint limit"
                    ));
                }
                let child = linux_open_child_checked(directory.as_raw_fd(), name, &observed, false)
                    .map_err(|error| format!("cannot open Modpack input {child_path}: {error}"))?;
                let fingerprint = fingerprint_opened_regular_file(child, &child_path, total_bytes)?;
                let snapshot = observed;
                files.push(fingerprint);
                children.push(CapturedLinuxEntry::File {
                    name: name.clone(),
                    snapshot,
                });
            }
            libc::S_IFLNK => {
                return Err(format!(
                    "Modpack input must not be a symbolic link: {child_path}"
                ))
            }
            _ => {
                return Err(format!(
                    "Modpack input must be a regular file or directory: {child_path}"
                ))
            }
        }
    }
    let after = linux_fstat(directory.as_raw_fd(), "fingerprint directory recheck")?;
    let names_after = linux_read_directory_names(directory.as_raw_fd())?;
    if !after.same_directory(&before) || names_after != child_names {
        return Err(format!(
            "Mod directory changed while fingerprinting: {relative_directory}"
        ));
    }
    directories.push(ModDirectoryFingerprint {
        relative_path: relative_directory,
        child_names: child_names_text,
    });
    Ok(CapturedLinuxDirectory {
        components,
        snapshot: before,
        child_names,
        children,
    })
}

#[cfg(target_os = "linux")]
fn verify_linux_directory(
    directory: &File,
    captured: &CapturedLinuxDirectory,
) -> Result<(), String> {
    if !linux_fstat(directory.as_raw_fd(), "fingerprint verification directory")?
        .same_directory(&captured.snapshot)
    {
        return Err("Mod directory identity or metadata changed during fingerprinting".into());
    }
    if linux_read_directory_names(directory.as_raw_fd())? != captured.child_names {
        return Err("Mod directory entries changed during fingerprinting".into());
    }
    for child in &captured.children {
        match child {
            CapturedLinuxEntry::Directory { name, state } => {
                let observed = linux_stat_at(directory.as_raw_fd(), name)?;
                if !observed.same_directory(&state.snapshot) {
                    return Err(format!(
                        "Mod directory changed during fingerprint verification: {}",
                        linux_components_to_string(&state.components)?
                    ));
                }
                let opened =
                    linux_open_child_checked(directory.as_raw_fd(), name, &observed, true)?;
                verify_linux_directory(&opened, state)?;
            }
            CapturedLinuxEntry::File { name, snapshot } => {
                let observed = linux_stat_at(directory.as_raw_fd(), name)?;
                if &observed != snapshot {
                    return Err("Modpack file changed during fingerprint verification".into());
                }
                let opened =
                    linux_open_child_checked(directory.as_raw_fd(), name, snapshot, false)?;
                if linux_fstat(opened.as_raw_fd(), "fingerprint verification file")? != *snapshot {
                    return Err("Modpack file changed during fingerprint verification".into());
                }
            }
        }
    }
    if !linux_fstat(
        directory.as_raw_fd(),
        "fingerprint verification directory recheck",
    )?
    .same_directory(&captured.snapshot)
        || linux_read_directory_names(directory.as_raw_fd())? != captured.child_names
    {
        return Err("Mod directory changed during fingerprint verification".into());
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn linux_components_to_string(components: &[Vec<u8>]) -> Result<String, String> {
    components
        .iter()
        .map(|component| {
            std::str::from_utf8(component)
                .map(str::to_owned)
                .map_err(|_| "fingerprint path is not valid UTF-8".to_string())
        })
        .collect::<Result<Vec<_>, _>>()
        .map(|parts| parts.join("/"))
}

#[cfg(target_os = "linux")]
fn linux_components_to_string_with(components: &[Vec<u8>], name: &[u8]) -> Result<String, String> {
    let mut result = linux_components_to_string(components)?;
    if !result.is_empty() {
        result.push('/');
    }
    result.push_str(
        std::str::from_utf8(name).map_err(|_| "fingerprint path is not valid UTF-8".to_string())?,
    );
    Ok(result)
}

#[cfg(target_os = "linux")]
fn linux_fstat(fd: libc::c_int, context: &str) -> Result<LinuxFingerprintStat, String> {
    let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
    if unsafe { libc::fstat(fd, stat.as_mut_ptr()) } != 0 {
        return Err(format!(
            "cannot inspect {context}: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(LinuxFingerprintStat::from_stat(unsafe {
        &stat.assume_init()
    }))
}

#[cfg(target_os = "linux")]
fn linux_stat_at(parent: libc::c_int, name: &[u8]) -> Result<LinuxFingerprintStat, String> {
    let name = CString::new(name).map_err(|_| "fingerprint entry name contains NUL".to_string())?;
    let mut stat = std::mem::MaybeUninit::<libc::stat>::uninit();
    if unsafe {
        libc::fstatat(
            parent,
            name.as_ptr(),
            stat.as_mut_ptr(),
            libc::AT_SYMLINK_NOFOLLOW,
        )
    } != 0
    {
        return Err(format!(
            "cannot inspect fingerprint entry: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(LinuxFingerprintStat::from_stat(unsafe {
        &stat.assume_init()
    }))
}

#[cfg(target_os = "linux")]
fn linux_open_child_checked(
    parent: libc::c_int,
    name: &[u8],
    expected: &LinuxFingerprintStat,
    directory: bool,
) -> Result<File, String> {
    let name = CString::new(name).map_err(|_| "fingerprint entry name contains NUL".to_string())?;
    let mut flags = libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW;
    if directory {
        flags |= libc::O_DIRECTORY;
    } else {
        flags |= libc::O_NONBLOCK;
    }
    let fd = unsafe { libc::openat(parent, name.as_ptr(), flags) };
    if fd < 0 {
        return Err(std::io::Error::last_os_error().to_string());
    }
    let file = File::from(unsafe { OwnedFd::from_raw_fd(fd) });
    let actual = linux_fstat(file.as_raw_fd(), "opened fingerprint entry")?;
    let wanted_type = if directory {
        libc::S_IFDIR
    } else {
        libc::S_IFREG
    };
    let same_metadata = if directory {
        actual.same_directory(expected)
    } else {
        actual == *expected
    };
    if !same_metadata || actual.file_type() != wanted_type {
        return Err("fingerprint entry changed between inspection and no-follow open".into());
    }
    Ok(file)
}

#[cfg(target_os = "linux")]
fn linux_read_directory_names(fd: libc::c_int) -> Result<Vec<Vec<u8>>, String> {
    // `dup` would share the directory offset with the pinned descriptor. Open
    // `.` relative to it to get an independent stream while staying on the
    // same directory inode.
    let dot = CString::new(".").expect("static path has no NUL");
    let duplicate = unsafe {
        libc::openat(
            fd,
            dot.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if duplicate < 0 {
        return Err(format!(
            "cannot open fingerprint directory stream: {}",
            std::io::Error::last_os_error()
        ));
    }
    let stream = unsafe { libc::fdopendir(duplicate) };
    if stream.is_null() {
        unsafe { libc::close(duplicate) };
        return Err(format!(
            "cannot enumerate fingerprint directory: {}",
            std::io::Error::last_os_error()
        ));
    }
    struct DirectoryStream(*mut libc::DIR);
    impl Drop for DirectoryStream {
        fn drop(&mut self) {
            unsafe {
                libc::closedir(self.0);
            }
        }
    }
    let stream = DirectoryStream(stream);
    let mut names = Vec::new();
    loop {
        unsafe {
            *libc::__errno_location() = 0;
        }
        let entry = unsafe { libc::readdir(stream.0) };
        if entry.is_null() {
            let error = unsafe { *libc::__errno_location() };
            if error != 0 {
                return Err(format!(
                    "cannot enumerate fingerprint directory: {}",
                    std::io::Error::from_raw_os_error(error)
                ));
            }
            break;
        }
        let name = unsafe { CStr::from_ptr((*entry).d_name.as_ptr()) }.to_bytes();
        if name != b"." && name != b".." {
            names.push(name.to_vec());
        }
    }
    names.sort();
    Ok(names)
}

#[cfg(target_os = "linux")]
fn open_absolute_directory(path: &Path, context: &str) -> Result<File, String> {
    if !path.is_absolute() {
        return Err(format!(
            "{context} path must be absolute: {}",
            path.display()
        ));
    }
    let slash = CString::new("/").expect("static path has no NUL");
    let root_fd = unsafe {
        libc::open(
            slash.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
        )
    };
    if root_fd < 0 {
        return Err(format!(
            "cannot open filesystem root for {context}: {}",
            std::io::Error::last_os_error()
        ));
    }
    let mut current = File::from(unsafe { OwnedFd::from_raw_fd(root_fd) });
    for component in path.components() {
        match component {
            std::path::Component::RootDir => {}
            std::path::Component::Normal(name) => {
                let name = CString::new(name.as_bytes())
                    .map_err(|_| format!("{context} path contains NUL: {}", path.display()))?;
                let fd = unsafe {
                    libc::openat(
                        current.as_raw_fd(),
                        name.as_ptr(),
                        libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC | libc::O_NOFOLLOW,
                    )
                };
                if fd < 0 {
                    return Err(format!(
                        "cannot open no-follow {context} component in {}: {}",
                        path.display(),
                        std::io::Error::last_os_error()
                    ));
                }
                current = File::from(unsafe { OwnedFd::from_raw_fd(fd) });
            }
            _ => {
                return Err(format!(
                    "{context} path contains an unsupported component: {}",
                    path.display()
                ))
            }
        }
    }
    Ok(current)
}

#[cfg(target_os = "linux")]
fn open_absolute_regular_file(path: &Path, context: &str) -> Result<File, String> {
    if !path.is_absolute() {
        return Err(format!(
            "{context} path must be absolute: {}",
            path.display()
        ));
    }
    let parent = path
        .parent()
        .ok_or_else(|| format!("{context} path has no parent: {}", path.display()))?;
    let name = path
        .file_name()
        .ok_or_else(|| format!("{context} path has no filename: {}", path.display()))?;
    let parent = open_absolute_directory(parent, context)?;
    let name =
        CString::new(name.as_bytes()).map_err(|_| format!("{context} filename contains NUL"))?;
    let fd = unsafe {
        libc::openat(
            parent.as_raw_fd(),
            name.as_ptr(),
            libc::O_RDONLY | libc::O_CLOEXEC | libc::O_NOFOLLOW | libc::O_NONBLOCK,
        )
    };
    if fd < 0 {
        return Err(format!(
            "cannot open no-follow {context} {}: {}",
            path.display(),
            std::io::Error::last_os_error()
        ));
    }
    let file = File::from(unsafe { OwnedFd::from_raw_fd(fd) });
    if linux_fstat(file.as_raw_fd(), context)?.file_type() != libc::S_IFREG {
        return Err(format!(
            "{context} must be a regular file: {}",
            path.display()
        ));
    }
    Ok(file)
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
    run_full_java_linux(
        resolved,
        None,
        None,
        take_phase8_smoke_private_readiness_writer()?,
    )
}

#[cfg(target_os = "linux")]
fn full_java_promotion_jvm_arguments(probe: &Phase8PromotionStartupProbe) -> Vec<String> {
    vec![
        "-Drsfabric.phase8.promotionProbe=true".into(),
        "-Drsfabric.phase8.promotionWorker=false".into(),
        "-Drsfabric.observer.runtimeGuard=true".into(),
        format!("-Drsfabric.phase8.promotionToken={}", probe.token),
        format!(
            "-Drsfabric.phase8.expectedServerPropertiesDigest={}",
            probe.loaded_server_properties_digest
        ),
        format!(
            "-Drsfabric.phase8.expectedServerPropertiesRawSha256={}",
            probe.server_properties_raw_sha256
        ),
        format!(
            "-Drsfabric.phase8.expectedServerPropertiesInputRawSha256={}",
            probe.server_properties_raw_sha256
        ),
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
    ]
}

#[cfg(target_os = "linux")]
pub(crate) fn phase8_server_properties_read_gate_jvm_arguments(
    expected_role: &str,
    expected_phase: &str,
) -> Result<Vec<String>, String> {
    phase8_server_properties_read_gate_jvm_arguments_for(
        expected_role,
        expected_phase,
        std::env::var_os("RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_DIR"),
        std::env::var("RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_ROLE").ok(),
        std::env::var("RS_FABRIC_PHASE8_SERVER_PROPERTIES_READ_GATE_PHASE").ok(),
    )
}

#[cfg(target_os = "linux")]
fn phase8_server_properties_read_gate_jvm_arguments_for(
    expected_role: &str,
    expected_phase: &str,
    directory: Option<std::ffi::OsString>,
    role: Option<String>,
    phase: Option<String>,
) -> Result<Vec<String>, String> {
    let Some(directory) = directory else {
        return if phase.is_some() || role.is_some() {
            Err("Phase 8 server.properties read gate requires directory, role, and phase".into())
        } else {
            Ok(Vec::new())
        };
    };
    let role = role.ok_or_else(|| {
        "Phase 8 server.properties read gate requires directory, role, and phase".to_string()
    })?;
    let phase = phase.ok_or_else(|| {
        "Phase 8 server.properties read gate requires directory, role, and phase".to_string()
    })?;
    if role != "hybrid" && role != "full-java" {
        return Err("Phase 8 server.properties read gate role is invalid".into());
    }
    if phase != "before-snapshot" && phase != "after-read" {
        return Err("Phase 8 server.properties read gate phase is invalid".into());
    }
    let path = PathBuf::from(directory);
    let metadata = fs::symlink_metadata(&path).map_err(|error| {
        format!(
            "cannot inspect Phase 8 server.properties read gate directory {}: {error}",
            path.display()
        )
    })?;
    if !path.is_absolute()
        || metadata.file_type().is_symlink()
        || !metadata.is_dir()
        || path.canonicalize().map_err(|error| {
            format!("cannot resolve Phase 8 server.properties read gate: {error}")
        })? != path
    {
        return Err(
            "Phase 8 server.properties read gate must be a canonical absolute directory".into(),
        );
    }
    if role != expected_role
        || (phase != expected_phase
            && !(expected_role == "hybrid"
                && expected_phase == "before-snapshot"
                && phase == "after-read"))
    {
        return Ok(Vec::new());
    }
    Ok(vec![
        format!(
            "-Drsfabric.phase8.serverPropertiesReadGateDirectory={}",
            path.display()
        ),
        format!("-Drsfabric.phase8.serverPropertiesReadGatePhase={phase}"),
    ])
}

#[cfg(target_os = "linux")]
fn run_full_java_linux(
    resolved: ResolvedLaunch,
    inherited_authority: Option<&WorldAuthorityLease>,
    promotion_probe: Option<&Phase8PromotionStartupProbe>,
    mut smoke_private_readiness: Option<File>,
) -> Result<LaunchOutcome, String> {
    let fingerprint = resolved.fingerprint.as_ref();
    let reason = if promotion_probe.is_some() {
        "phase8_runtime_requirement_after_saved_hybrid"
    } else {
        resolved
            .fingerprint_failure
            .as_deref()
            .map_or("no_exact_verified_hybrid_profile", |_| {
                "fingerprint_unavailable_fail_safe"
            })
    };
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

    let java_executable = java17_executable()?;
    let native_agent = expected_world_authority_native_agent(&resolved.config.working_directory)?;
    let startup_inputs = prepare_full_java_startup_inputs(
        &resolved.game_directory,
        &native_agent,
        std::env::var_os("TMPDIR").map(PathBuf::from),
    )?;
    let dli_snapshot = DliLaunchConfigSnapshot::create(&resolved.dli_launch_config_bytes)?;
    let dli_snapshot_path = dli_snapshot.path();
    let mut jvm_arguments = jvm_arguments_with_dli_snapshot(&resolved.config, &dli_snapshot_path)?;
    if let Some(probe) = promotion_probe {
        jvm_arguments.extend(full_java_promotion_jvm_arguments(probe));
        jvm_arguments.extend(phase8_server_properties_read_gate_jvm_arguments(
            "full-java",
            "after-read",
        )?);
    }
    let (readiness_reader, readiness_writer) = child_authority_readiness_pipe()?;
    if let Some(probe) = promotion_probe {
        let observed =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)?;
        if observed.runtime_digest != probe.runtime_inputs_digest {
            return Err(format!(
                "Phase 8 runtime inputs changed before FullJava child spawn (pinned={}, observed={}); refusing restart",
                probe.runtime_inputs_digest, observed.runtime_digest
            ));
        }
        if observed.server_properties.digest != probe.server_properties_digest {
            return Err(format!(
                "Phase 8 server.properties changed after Hybrid stopped (pinned={}, observed={}); refusing restart",
                probe.server_properties_digest, observed.server_properties.digest
            ));
        }
    }
    let owned_authority = if inherited_authority.is_none() {
        let prepared_world = prepare_world_root(&resolved.game_directory, &resolved.world_name)?;
        Some(WorldAuthorityLease::acquire_prepared(prepared_world)?)
    } else {
        None
    };
    let world_authority = inherited_authority
        .or(owned_authority.as_ref())
        .ok_or_else(|| "FULL_JAVA launch has no world authority lease".to_string())?;
    if inherited_authority.is_some() {
        world_authority.verify_visible_path()?;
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
    let mut arguments = vec![format!(
        "-agentpath:{}={authority_fd},{readiness_fd},{dli_config_fd}",
        startup_inputs.native_agent
    )];
    arguments.extend(jvm_arguments);
    arguments.extend([
        format!("-Duser.dir={}", startup_inputs.universe),
        format!("-Djava.io.tmpdir={}", startup_inputs.temporary_directory),
        format!("-Drsfabric.worldAuthority.fd={authority_fd}"),
        "-cp".into(),
        resolved.config.classpath.clone(),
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
        .current_dir(&resolved.game_directory)
        .env("TMPDIR", &startup_inputs.temporary_directory)
        .env_remove(PHASE8_SMOKE_PRIVATE_READINESS_FD);
    clear_java_launcher_injection_environment(&mut command);
    if promotion_probe.is_some() {
        command.env("RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA", "1");
    }
    command
        .stdin(Stdio::inherit())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());

    let child_result = world_authority.spawn_child_with_inherited_fds(
        &mut command,
        &handoff,
        &[readiness_fd, dli_config_fd],
    );
    drop(handoff);
    let mut child = child_result?;
    drop(readiness_writer);
    println!("RS_FABRIC_FULL_JAVA_LAUNCH_STARTED pid={}", child.id());
    let child_stdout = child
        .stdout
        .take()
        .ok_or_else(|| "FULL_JAVA child stdout was not captured by its supervisor".to_string())?;
    let child_stderr = child
        .stderr
        .take()
        .ok_or_else(|| "FULL_JAVA child stderr was not captured by its supervisor".to_string())?;
    let (log_sender, log_receiver) = mpsc::sync_channel(32);
    let stdout_reader =
        forward_child_output(ChildOutputStream::Stdout, child_stdout, log_sender.clone());
    let stderr_reader =
        forward_child_output(ChildOutputStream::Stderr, child_stderr, log_sender.clone());
    let readiness_reader_running = Arc::new(AtomicBool::new(true));
    let readiness_reader = forward_child_authority_readiness(
        readiness_reader,
        log_sender.clone(),
        readiness_reader_running.clone(),
    );
    drop(log_sender);
    let mut server_ready = false;
    let mut readiness_protocol_failed = false;
    let mut startup_properties_failure = None;
    let mut startup_properties_verified = false;
    let mut startup_properties_finalized = false;
    let mut startup_properties_digest_at_load = None;
    let mut stdout = std::io::stdout().lock();
    let mut stderr = std::io::stderr().lock();
    let mut readiness = FullJavaReadinessDetector::new();
    if promotion_probe.is_some() {
        readiness.require_promotion_world_state();
    }
    let startup_deadline = Instant::now() + FULL_JAVA_STARTUP_TIMEOUT;
    let mut startup_timed_out = false;
    let status = loop {
        match log_receiver.recv_timeout(Duration::from_millis(50)) {
            Ok(chunk) => relay_full_java_child_output(
                chunk,
                &mut stdout,
                &mut stderr,
                &mut readiness,
                &mut server_ready,
                &mut smoke_private_readiness,
            ),
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => thread::sleep(Duration::from_millis(50)),
        }
        if !readiness.authority_records_valid {
            readiness_protocol_failed = true;
            eprintln!(
                "RS_FABRIC_FULL_JAVA_READINESS_PROTOCOL_FAILED records_seen={}",
                readiness.authority_records_seen
            );
            break kill_and_reap_child(&mut child, "FULL_JAVA readiness protocol")?;
        }
        if readiness.loaded_properties_digest().is_some() && !startup_properties_verified {
            let loaded_digest = readiness
                .loaded_properties_digest()
                .expect("the C receipt requires the loaded properties digest");
            let raw_sha256 = readiness
                .raw_server_properties_sha256()
                .expect("the C receipt requires the raw server.properties digest");
            if promotion_probe
                .is_some_and(|probe| !probe.matches_hybrid_loaded_server_properties(loaded_digest))
            {
                startup_properties_failure = Some(
                    "FullJava loaded server.properties differs from the settings loaded by Hybrid"
                        .to_string(),
                );
            } else {
                match fingerprint_server_properties(
                    &resolved.game_directory.join("server.properties"),
                ) {
                    Ok(snapshot)
                        if snapshot.matches_loaded_properties(loaded_digest)
                            && snapshot.raw_sha256.as_deref() == Some(raw_sha256) =>
                    {
                        // The native C frame carries both the active Java settings and
                        // the raw file hash captured synchronously by that authenticated
                        // callback. Compare the filesystem against that event-time receipt
                        // before pinning its exact byte snapshot through D.
                        startup_properties_digest_at_load = Some(snapshot.digest);
                        startup_properties_verified = true;
                        println!("RS_FABRIC_FULL_JAVA_LOADED_SERVER_PROPERTIES_VERIFIED");
                    }
                    Ok(_) => {
                        startup_properties_failure = Some(
                            "server.properties bytes or settings differ from the authenticated C-time snapshot".to_string(),
                        );
                    }
                    Err(error) => startup_properties_failure = Some(error),
                }
            }
            if startup_properties_failure.is_some() {
                break kill_and_reap_child(&mut child, "FULL_JAVA server.properties validation")?;
            }
        }
        if readiness.minecraft_ready && startup_properties_verified && !startup_properties_finalized
        {
            let loaded_digest = readiness
                .loaded_properties_digest()
                .expect("the D receipt requires the loaded properties digest");
            let raw_sha256 = readiness
                .raw_server_properties_sha256()
                .expect("the D receipt requires the C-time raw server.properties digest");
            let digest_at_load = startup_properties_digest_at_load
                .as_deref()
                .expect("the C receipt must pin the FullJava server.properties snapshot");
            match fingerprint_server_properties(&resolved.game_directory.join("server.properties"))
            {
                Ok(snapshot)
                    if snapshot.matches_loaded_properties(loaded_digest)
                        && snapshot.raw_sha256.as_deref() == Some(raw_sha256)
                        && snapshot.digest == digest_at_load =>
                {
                    startup_properties_finalized = true;
                    println!("RS_FABRIC_FULL_JAVA_SERVER_PROPERTIES_FINALIZED");
                }
                Ok(_) => {
                    startup_properties_failure = Some(
                        "server.properties changed while FullJava was preparing the world"
                            .to_string(),
                    );
                }
                Err(error) => startup_properties_failure = Some(error),
            }
            if startup_properties_failure.is_some() {
                break kill_and_reap_child(&mut child, "FULL_JAVA server.properties validation")?;
            }
        }
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {}
            Err(error) => {
                let _ = kill_and_reap_child(&mut child, "FULL_JAVA");
                readiness_reader_running.store(false, Ordering::Release);
                drop(log_receiver);
                drop(stdout_reader);
                drop(stderr_reader);
                drop(readiness_reader);
                return Err(format!("cannot inspect FULL_JAVA child status: {error}"));
            }
        }
        if !server_ready && Instant::now() >= startup_deadline {
            startup_timed_out = true;
            break kill_and_reap_child(&mut child, "FULL_JAVA")?;
        }
    };

    // A fork+exec descendant may intentionally outlive the JVM and keep the
    // captured stdout/stderr pipe open. Drain a bounded tail after the JVM exits,
    // then detach any blocked readers so descendants cannot retain the world lease.
    let output_drain_deadline = Instant::now() + Duration::from_millis(250);
    while Instant::now() < output_drain_deadline {
        let remaining = output_drain_deadline.saturating_duration_since(Instant::now());
        match log_receiver.recv_timeout(remaining) {
            Ok(chunk) => relay_full_java_child_output(
                chunk,
                &mut stdout,
                &mut stderr,
                &mut readiness,
                &mut server_ready,
                &mut smoke_private_readiness,
            ),
            Err(mpsc::RecvTimeoutError::Timeout | mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
    drop(log_receiver);
    readiness_reader_running.store(false, Ordering::Release);
    drop(stdout);
    drop(stderr);
    // Dropping JoinHandle detaches a reader that is still blocked by a descendant
    // holding the inherited pipe. The supervisor process exit closes its read end.
    drop(stdout_reader);
    drop(stderr_reader);
    drop(readiness_reader);
    if let Some(error) = startup_properties_failure {
        return Err(format!(
            "FULL_JAVA did not establish a stable server.properties baseline: {error}"
        ));
    }
    if startup_timed_out {
        return Err(format!(
            "FULL_JAVA child did not emit Minecraft Done and authenticated private readiness within {} seconds; child was killed and reaped",
            FULL_JAVA_STARTUP_TIMEOUT.as_secs()
        ));
    }
    let child_exit_code = status.code().unwrap_or(1);
    let readiness_satisfied_at_exit = readiness.is_ready();
    let mut exit_code = if readiness_satisfied_at_exit {
        child_exit_code
    } else {
        eprintln!(
            "RS_FABRIC_FULL_JAVA_SERVER_NEVER_READY child_exit_code={child_exit_code} readiness_protocol_failed={readiness_protocol_failed} minecraft_done={} minecraft_ready={} authority_readiness_records={} authority_readiness_valid={}",
            readiness.minecraft_done,
            readiness.minecraft_ready,
            readiness.authority_records_seen,
            readiness.authority_records_valid
        );
        if status.success() {
            1
        } else {
            child_exit_code
        }
    };
    if promotion_probe.is_some() && !readiness.promotion_player_restored {
        eprintln!(
            "RS_FABRIC_PHASE8_PROMOTION_PLAYER_NOT_RESTORED player_state_marker={}",
            readiness.promotion_player_restored
        );
        if exit_code == 0 {
            exit_code = 1;
        }
    }
    println!("RS_FABRIC_FULL_JAVA_LAUNCH_STOPPED exit_code={exit_code}");
    Ok(LaunchOutcome::FullJava { exit_code })
}

#[cfg(target_os = "linux")]
fn jvm_arguments_with_dli_snapshot(
    config: &FabricLaunchConfig,
    snapshot_path: &Path,
) -> Result<Vec<String>, String> {
    let snapshot_path = snapshot_path.to_str().ok_or_else(|| {
        format!(
            "private Loom config snapshot path is not valid UTF-8: {}",
            snapshot_path.display()
        )
    })?;
    let mut matches = 0;
    let arguments = config
        .jvm_args
        .iter()
        .map(|argument| {
            if argument.starts_with("-Dfabric.dli.config=") {
                matches += 1;
                format!("-Dfabric.dli.config={snapshot_path}")
            } else {
                argument.clone()
            }
        })
        .collect::<Vec<_>>();
    if matches != 1 {
        return Err(format!(
            "expected one attested Loom config argument, found {matches}"
        ));
    }
    Ok(arguments)
}

#[cfg(target_os = "linux")]
fn relay_full_java_child_output(
    chunk: ChildOutputChunk,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    readiness: &mut FullJavaReadinessDetector,
    server_ready: &mut bool,
    smoke_private_readiness: &mut Option<File>,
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
    }
    if matches!(chunk.stream, ChildOutputStream::Stderr) {
        readiness.observe(ChildOutputStream::Stderr, &chunk.bytes);
    }
    let is_ready = readiness.is_ready();
    if !*server_ready && is_ready {
        *server_ready = true;
        if let Some(mut writer) = smoke_private_readiness.take() {
            if let Err(error) = writer
                .write_all(PHASE8_SMOKE_PRIVATE_READINESS_RECORD)
                .and_then(|()| writer.flush())
            {
                eprintln!("RS_FABRIC_PHASE8_SMOKE_PRIVATE_READINESS_FAILED error={error}");
            }
        }
        let _ = writeln!(stdout, "RS_FABRIC_FULL_JAVA_SERVER_READY");
        let _ = stdout.flush();
    }
}

#[cfg(target_os = "linux")]
fn forward_child_authority_readiness(
    mut reader: File,
    sender: mpsc::SyncSender<ChildOutputChunk>,
    running: Arc<AtomicBool>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        let mut bytes = [0_u8; 16];
        while running.load(Ordering::Acquire) {
            match std::io::Read::read(&mut reader, &mut bytes) {
                Ok(0) => break,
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
    })
}

#[cfg(target_os = "linux")]
fn supervise_phase8_hybrid_worker(
    mut child: std::process::Child,
    readiness_reader: File,
    promotion_evidence_reader: File,
    server_properties_path: &Path,
    original_server_properties: Option<&JavaProperties>,
    expected_mod_state: &str,
    expected_player_uuid: &str,
    startup_timeout: Duration,
) -> Result<Phase8HybridWorkerCompletion, String> {
    let child_stdout = child
        .stdout
        .take()
        .ok_or_else(|| "Phase 8 Hybrid worker stdout was not captured".to_string())?;
    let child_stderr = child
        .stderr
        .take()
        .ok_or_else(|| "Phase 8 Hybrid worker stderr was not captured".to_string())?;
    let (sender, receiver) = mpsc::sync_channel(32);
    let stdout_reader =
        forward_child_output(ChildOutputStream::Stdout, child_stdout, sender.clone());
    let stderr_reader =
        forward_child_output(ChildOutputStream::Stderr, child_stderr, sender.clone());
    let readiness_reader_running = Arc::new(AtomicBool::new(true));
    let readiness_reader = forward_child_authority_readiness(
        readiness_reader,
        sender.clone(),
        readiness_reader_running.clone(),
    );
    drop(sender);

    let mut readiness = FullJavaReadinessDetector::new();
    let mut stdout = std::io::stdout().lock();
    let mut stderr = std::io::stderr().lock();
    let startup_deadline = Instant::now() + startup_timeout;
    let mut startup_timed_out = false;
    let mut readiness_protocol_failed = false;
    let mut startup_properties_failure = None;
    let mut server_properties_at_ready = None;
    let mut server_properties_finalized = false;
    let status = loop {
        match receiver.recv_timeout(Duration::from_millis(50)) {
            Ok(chunk) => match chunk.stream {
                ChildOutputStream::Stdout => {
                    readiness.observe(ChildOutputStream::Stdout, &chunk.bytes);
                    let _ = stdout.write_all(&chunk.bytes);
                    let _ = stdout.flush();
                }
                ChildOutputStream::Stderr => {
                    readiness.observe(ChildOutputStream::Stderr, &chunk.bytes);
                    let _ = stderr.write_all(&chunk.bytes);
                    let _ = stderr.flush();
                }
                ChildOutputStream::AuthorityReadiness => {
                    for record in readiness.observe_authority_readiness(&chunk.bytes) {
                        let _ = writeln!(
                            stdout,
                            "RS_FABRIC_PHASE8_HYBRID_AUTHORITY_READINESS record={record}"
                        );
                        let _ = stdout.flush();
                    }
                }
            },
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => thread::sleep(Duration::from_millis(50)),
        }
        if readiness.loaded_properties_digest().is_some() && server_properties_at_ready.is_none() {
            match fingerprint_server_properties(server_properties_path) {
                Ok(snapshot) => {
                    let original_settings_preserved =
                        original_server_properties.map_or(true, |original| {
                            snapshot
                                .properties
                                .as_ref()
                                .is_some_and(|current| current.preserves(original))
                        });
                    if !original_settings_preserved {
                        startup_properties_failure = Some(
                            "Hybrid startup changed or removed an original server.properties setting"
                                .to_string(),
                        );
                        break kill_and_reap_child(
                            &mut child,
                            "Phase 8 Hybrid server.properties validation",
                        )?;
                    }
                    let loaded_digest = readiness.loaded_properties_digest().expect(
                        "the Hybrid C receipt requires Minecraft's loaded properties digest",
                    );
                    let raw_sha256 = readiness.raw_server_properties_sha256().expect(
                        "the Hybrid C receipt requires the event-time raw server.properties digest",
                    );
                    if !snapshot.matches_loaded_properties(loaded_digest)
                        || snapshot.raw_sha256.as_deref() != Some(raw_sha256)
                    {
                        startup_properties_failure = Some(
                            "server.properties differs from the authenticated C-time settings snapshot".to_string(),
                        );
                        break kill_and_reap_child(
                            &mut child,
                            "Phase 8 Hybrid loaded server.properties validation",
                        )?;
                    }
                    server_properties_at_ready = Some(snapshot);
                }
                Err(error) => {
                    startup_properties_failure = Some(error);
                    break kill_and_reap_child(
                        &mut child,
                        "Phase 8 Hybrid server.properties capture",
                    )?;
                }
            }
        }
        if readiness.minecraft_ready && !server_properties_finalized {
            let loaded_digest = readiness
                .loaded_properties_digest()
                .expect("the Hybrid D receipt requires Minecraft's loaded properties digest");
            let raw_sha256 = readiness
                .raw_server_properties_sha256()
                .expect("the Hybrid D receipt requires the C-time raw server.properties digest");
            let initial_digest = server_properties_at_ready
                .as_ref()
                .expect("the Hybrid C receipt must capture a server.properties baseline")
                .digest
                .clone();
            match fingerprint_server_properties(server_properties_path) {
                Ok(snapshot)
                    if snapshot.digest == initial_digest
                        && snapshot.matches_loaded_properties(loaded_digest)
                        && snapshot.raw_sha256.as_deref() == Some(raw_sha256) =>
                {
                    server_properties_at_ready = Some(snapshot);
                    server_properties_finalized = true;
                }
                Ok(_) => {
                    startup_properties_failure = Some(
                        "server.properties changed while Hybrid was preparing the world"
                            .to_string(),
                    );
                }
                Err(error) => startup_properties_failure = Some(error),
            }
            if startup_properties_failure.is_some() {
                break kill_and_reap_child(
                    &mut child,
                    "Phase 8 Hybrid server.properties validation",
                )?;
            }
        }
        if !readiness.authority_records_valid {
            readiness_protocol_failed = true;
            eprintln!(
                "RS_FABRIC_PHASE8_HYBRID_READINESS_PROTOCOL_FAILED records_seen={}",
                readiness.authority_records_seen
            );
            break kill_and_reap_child(&mut child, "Phase 8 Hybrid readiness protocol")?;
        }
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {}
            Err(error) => {
                let _ = kill_and_reap_child(&mut child, "Phase 8 Hybrid worker");
                readiness_reader_running.store(false, Ordering::Release);
                drop(receiver);
                drop(stdout_reader);
                drop(stderr_reader);
                drop(readiness_reader);
                return Err(format!(
                    "cannot inspect Phase 8 Hybrid worker status: {error}"
                ));
            }
        }
        if !readiness.is_ready() && Instant::now() >= startup_deadline {
            startup_timed_out = true;
            break kill_and_reap_child(&mut child, "Phase 8 Hybrid worker")?;
        }
    };

    let drain_deadline = Instant::now() + Duration::from_millis(250);
    while Instant::now() < drain_deadline {
        let remaining = drain_deadline.saturating_duration_since(Instant::now());
        match receiver.recv_timeout(remaining) {
            Ok(chunk) => match chunk.stream {
                ChildOutputStream::Stdout => {
                    readiness.observe(ChildOutputStream::Stdout, &chunk.bytes);
                    let _ = stdout.write_all(&chunk.bytes);
                    let _ = stdout.flush();
                }
                ChildOutputStream::Stderr => {
                    readiness.observe(ChildOutputStream::Stderr, &chunk.bytes);
                    let _ = stderr.write_all(&chunk.bytes);
                    let _ = stderr.flush();
                }
                ChildOutputStream::AuthorityReadiness => {
                    for record in readiness.observe_authority_readiness(&chunk.bytes) {
                        let _ = writeln!(
                            stdout,
                            "RS_FABRIC_PHASE8_HYBRID_AUTHORITY_READINESS record={record}"
                        );
                        let _ = stdout.flush();
                    }
                }
            },
            Err(mpsc::RecvTimeoutError::Timeout | mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
    readiness_reader_running.store(false, Ordering::Release);
    drop(receiver);
    drop(stdout);
    drop(stderr);
    drop(stdout_reader);
    drop(stderr_reader);
    drop(readiness_reader);

    if let Some(error) = startup_properties_failure {
        return Err(format!(
            "Phase 8 Hybrid did not establish a stable server.properties baseline: {error}"
        ));
    }
    if readiness_protocol_failed {
        return Err(format!(
            "Phase 8 Hybrid worker emitted an invalid authenticated readiness protocol after {} records; child was killed and reaped, refusing FULL_JAVA restart",
            readiness.authority_records_seen
        ));
    }
    if startup_timed_out {
        return Err(format!(
            "Phase 8 Hybrid worker did not emit Minecraft Done and authenticated private readiness within {} seconds; child was killed and reaped, refusing FULL_JAVA restart",
            startup_timeout.as_secs()
        ));
    }

    let exit_code = status.code().unwrap_or(1);
    if !status.success() {
        return Err(format!(
            "Phase 8 Hybrid worker exited with {exit_code}; refusing FULL_JAVA restart"
        ));
    }
    if !readiness.minecraft_done || !readiness.minecraft_ready || !readiness.authority_is_ready() {
        return Err(format!(
            "Phase 8 Hybrid worker exited without Minecraft Done and authenticated private HOOK/REDIRECT/MINECRAFT_SERVER_READY records (minecraft_done={}, minecraft_ready={}, authority_records={}, records_valid={}); refusing FULL_JAVA restart",
            readiness.minecraft_done,
            readiness.minecraft_ready,
            readiness.authority_records_seen,
            readiness.authority_records_valid
        ));
    }
    if !server_properties_finalized {
        return Err(
            "Phase 8 Hybrid worker exited without a finalized server.properties snapshot".into(),
        );
    }
    let evidence = read_phase8_promotion_evidence(promotion_evidence_reader)?;
    if evidence.saved_state_marker != expected_mod_state
        || evidence.saved_player_uuid != expected_player_uuid
        || evidence.saved_diamond_count != 3
    {
        return Err(format!(
            "Phase 8 Hybrid worker private save evidence did not match the requested state: guard_dispatches={}, saved_sequence={}, marker={:?}, player_uuid={:?}, diamonds={}",
            evidence.guard_dispatches,
            evidence.saved_state_sequence,
            evidence.saved_state_marker,
            evidence.saved_player_uuid,
            evidence.saved_diamond_count,
        ));
    }
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_PRIVATE_EVIDENCE_VERIFIED sequence={} player_uuid={} diamonds={}",
        evidence.saved_state_sequence,
        evidence.saved_player_uuid,
        evidence.saved_diamond_count
    );
    let server_properties = server_properties_at_ready.ok_or_else(|| {
        "Phase 8 Hybrid worker exited without a server.properties readiness snapshot".to_string()
    })?;
    let loaded_server_properties_digest = readiness
        .loaded_properties_digest()
        .ok_or_else(|| {
            "Phase 8 Hybrid worker exited without its loaded server.properties digest".to_string()
        })?
        .to_string();
    Ok(Phase8HybridWorkerCompletion {
        exit_code,
        evidence,
        server_properties,
        loaded_server_properties_digest,
    })
}

#[cfg(target_os = "linux")]
fn forward_child_output<R>(
    stream: ChildOutputStream,
    output: R,
    sender: mpsc::SyncSender<ChildOutputChunk>,
) -> thread::JoinHandle<()>
where
    R: std::io::Read + Send + 'static,
{
    thread::spawn(move || {
        let mut reader = output;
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
    })
}

#[cfg(target_os = "linux")]
fn kill_and_reap_child(
    child: &mut std::process::Child,
    description: &str,
) -> Result<std::process::ExitStatus, String> {
    match child.kill() {
        Ok(()) => {}
        Err(kill_error) => match child.try_wait() {
            Ok(Some(status)) => return Ok(status),
            Ok(None) => {
                return Err(format!(
                    "cannot kill stalled {description} child: {kill_error}"
                ));
            }
            Err(wait_error) => {
                return Err(format!(
                    "cannot kill or inspect stalled {description} child: kill={kill_error}; wait={wait_error}"
                ));
            }
        },
    }
    child
        .wait()
        .map_err(|error| format!("cannot reap stalled {description} child: {error}"))
}

fn clear_java_launcher_injection_environment(command: &mut Command) {
    // These variables inject JVM options or native code before the validated
    // Java argument vector. Keep both workers on the same pinned launch inputs.
    command
        .env_remove("JDK_JAVA_OPTIONS")
        .env_remove("JAVA_TOOL_OPTIONS")
        .env_remove("_JAVA_OPTIONS")
        .env_remove("LD_PRELOAD")
        .env_remove("LD_AUDIT")
        .env_remove("LD_LIBRARY_PATH");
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
        sync::atomic::{AtomicU64, Ordering},
        thread,
        time::Duration,
    };

    #[cfg(unix)]
    use super::java17_executable;
    use super::{
        clear_java_launcher_injection_environment, encode_hex, fingerprint_modpack,
        increment_directory_entry_count, java_major_version, select_startup_mode,
        validate_generated_launch_config, validate_launch_config, FabricLaunchConfig,
        GeneratedLaunchAttestation, ModpackFingerprint, StartupMode, FABRIC_SERVER_MAIN,
        LOOM_SERVER_LAUNCHER, PHASE4_RUN_MARKER, PHASE4_RUN_MARKER_CONTENT,
    };

    use sha2::{Digest, Sha256};

    #[cfg(target_os = "linux")]
    use super::{
        fingerprint_phase8_promotion_inputs, fingerprint_server_properties,
        full_java_promotion_jvm_arguments, jvm_arguments_with_dli_snapshot, kill_and_reap_child,
        linux_open_child_checked, linux_stat_at, open_absolute_directory,
        phase8_server_properties_read_gate_jvm_arguments_for, prepare_full_java_startup_inputs,
        read_phase8_promotion_evidence, supervise_phase8_hybrid_worker,
        temporary_directory_with_setting, validate_server_properties_world_name, ChildOutputStream,
        DliLaunchConfigSnapshot, FullJavaReadinessDetector, LinuxFingerprintStat,
        Phase8PromotionStartupProbe, Phase8PromotionWorkerEvidence, ResolvedLaunch,
    };

    #[cfg(target_os = "linux")]
    fn observe_loaded_properties_record(detector: &mut FullJavaReadinessDetector) {
        assert!(detector.observe_authority_readiness(b"C").is_empty());
        let mut digests =
            b"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_vec();
        digests
            .extend_from_slice(b"fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210");
        assert_eq!(
            detector.observe_authority_readiness(&digests),
            vec!["LOADED_SERVER_PROPERTIES"]
        );
        assert_eq!(
            detector.loaded_properties_digest(),
            Some("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
        );
        assert_eq!(
            detector.raw_server_properties_sha256(),
            Some("fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210")
        );
    }

    #[cfg(target_os = "linux")]
    fn observe_server_ready_records(detector: &mut FullJavaReadinessDetector) {
        assert_eq!(detector.observe_authority_readiness(b"H"), vec!["HOOK"]);
        assert_eq!(detector.observe_authority_readiness(b"R"), vec!["REDIRECT"]);
        observe_loaded_properties_record(detector);
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["MINECRAFT_SERVER_READY"]
        );
    }

    static NEXT_TEST_DIRECTORY: AtomicU64 = AtomicU64::new(0);

    #[cfg(target_os = "linux")]
    #[test]
    fn minecraft_done_log_is_diagnostic_and_private_server_ready_is_required() {
        let mut detector = FullJavaReadinessDetector::new();
        detector.observe(
            ChildOutputStream::Stdout,
            b"[03:28:14] [rs-fabric-embedded-server/INFO] (Minecraft) [STDOUT]: [Server thread/INFO] (Minecraft) Done (0.001s)! For help, type \"help\"\n[03:28:14] [rs-fabric-embedded-server/INFO] (Minecraft) [STDOUT]: RS_FABRIC_FULL_JAVA_SERVER_READY\n[03:28:14] [rs-fabric-embedded-server/INFO] (Minecraft) [STDOUT]: [Server thread/INFO] (Minecraft) Done (0.002s)! For help, type \"help\"\n",
        );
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
        assert!(
            !detector.is_ready(),
            "forged public readiness and Done text plus session hooks must not satisfy readiness"
        );
        observe_loaded_properties_record(&mut detector);
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["MINECRAFT_SERVER_READY"]
        );
        assert!(detector.minecraft_ready);
        assert!(
            !detector.minecraft_done,
            "the nested counterfeit Done log must not count as Minecraft startup"
        );
        assert!(!detector.is_ready());

        detector.observe(
            ChildOutputStream::Stdout,
            b"[03:28:15] [Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n",
        );
        assert!(detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authenticated_private_readiness_without_minecraft_done_is_not_ready() {
        let mut detector = FullJavaReadinessDetector::new();
        observe_server_ready_records(&mut detector);
        assert!(detector.minecraft_ready);
        assert!(!detector.minecraft_done);
        assert!(
            !detector.is_ready(),
            "private records do not replace Minecraft's actual Done log"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn invalid_private_data_revokes_readiness_that_was_already_latched() {
        let mut detector = FullJavaReadinessDetector::new();
        detector.observe(
            ChildOutputStream::Stdout,
            b"[03:28:15] [Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n",
        );
        observe_server_ready_records(&mut detector);
        assert!(detector.is_ready());

        assert!(detector.observe_authority_readiness(b"\0").is_empty());
        assert!(!detector.authority_records_valid);
        assert!(!detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn loaded_server_properties_digest_is_required_and_may_arrive_in_fragments() {
        let mut detector = FullJavaReadinessDetector::new();
        assert_eq!(detector.observe_authority_readiness(b"H"), vec!["HOOK"]);
        assert_eq!(detector.observe_authority_readiness(b"R"), vec!["REDIRECT"]);
        assert!(detector.observe_authority_readiness(b"C").is_empty());
        assert!(detector
            .observe_authority_readiness(b"0123456789abcdef0123456789abcdef")
            .is_empty());
        assert!(detector
            .observe_authority_readiness(b"0123456789abcdef0123456789abcdef")
            .is_empty());
        assert!(detector.loaded_properties_digest().is_none());
        assert_eq!(
            detector.observe_authority_readiness(
                b"fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210",
            ),
            vec!["LOADED_SERVER_PROPERTIES"]
        );
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["MINECRAFT_SERVER_READY"]
        );
        assert!(detector.authority_is_ready());

        let mut malformed = FullJavaReadinessDetector::new();
        assert_eq!(malformed.observe_authority_readiness(b"H"), vec!["HOOK"]);
        assert_eq!(
            malformed.observe_authority_readiness(b"R"),
            vec!["REDIRECT"]
        );
        assert!(malformed.observe_authority_readiness(b"C").is_empty());
        assert!(malformed.observe_authority_readiness(b"G").is_empty());
        assert!(!malformed.authority_records_valid);
        assert!(!malformed.authority_is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn minecraft_done_detection_waits_for_a_complete_log_line() {
        let mut detector = FullJavaReadinessDetector::new();
        detector.observe(
            ChildOutputStream::Stdout,
            b"[03:28:15] [Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"",
        );
        assert!(!detector.minecraft_done);

        detector.observe(ChildOutputStream::Stdout, b" injected\n");
        assert!(
            !detector.minecraft_done,
            "an incomplete prefix must not become readiness after a later suffix"
        );

        detector.observe(
            ChildOutputStream::Stderr,
            b"[03:28:16] [Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n",
        );
        assert!(detector.minecraft_done);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn startup_timeout_kills_and_reaps_the_child_process() {
        let mut child = std::process::Command::new("sleep")
            .arg("30")
            .spawn()
            .expect("sleep test child should start");
        let status = kill_and_reap_child(&mut child, "readiness timeout").unwrap();
        assert!(
            !status.success(),
            "a timed out child must not exit successfully"
        );
        assert!(
            child.try_wait().unwrap().is_some(),
            "timed out child was not reaped"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn full_java_promotion_does_not_enable_the_hybrid_source_receipt_probe() {
        let probe = Phase8PromotionStartupProbe {
            token: "promotion-test-token".into(),
            runtime_inputs_digest: "0".repeat(64),
            server_properties_digest: "1".repeat(64),
            server_properties_raw_sha256: "3".repeat(64),
            loaded_server_properties_digest: "2".repeat(64),
            expected_sequence: 41,
            player_uuid: "00000000-0000-0000-0000-000000000001".into(),
            expected_diamonds: 3,
        };
        let arguments = full_java_promotion_jvm_arguments(&probe);

        assert!(arguments
            .iter()
            .any(|argument| { argument == "-Drsfabric.phase8.promotionProbe=true" }));
        assert!(arguments
            .iter()
            .any(|argument| { argument == "-Drsfabric.phase8.promotionWorker=false" }));
        assert!(arguments
            .iter()
            .any(|argument| argument == "-Drsfabric.observer.runtimeGuard=true"));
        assert!(arguments
            .iter()
            .any(|argument| argument == "-Drsfabric.phase8.promotionExpectedSequence=41"));
        assert!(arguments.iter().any(|argument| {
            argument
                == &format!(
                    "-Drsfabric.phase8.expectedServerPropertiesDigest={}",
                    probe.loaded_server_properties_digest
                )
        }));
        assert!(arguments.iter().any(|argument| {
            argument
                == &format!(
                    "-Drsfabric.phase8.expectedServerPropertiesRawSha256={}",
                    probe.server_properties_raw_sha256
                )
        }));
        assert!(arguments.iter().any(|argument| {
            argument
                == &format!(
                    "-Drsfabric.phase8.expectedServerPropertiesInputRawSha256={}",
                    probe.server_properties_raw_sha256
                )
        }));
        assert!(!arguments
            .iter()
            .any(|argument| { argument.starts_with("-Drsfabric.phase8.sourceRequirementProbe=") }));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn full_java_promotion_requires_the_exact_hybrid_loaded_server_properties_map() {
        let digest = "0123456789abcdef".repeat(4);
        let probe = Phase8PromotionStartupProbe {
            token: "promotion-test-token".into(),
            runtime_inputs_digest: "0".repeat(64),
            server_properties_digest: "1".repeat(64),
            server_properties_raw_sha256: "3".repeat(64),
            loaded_server_properties_digest: digest.clone(),
            expected_sequence: 41,
            player_uuid: "00000000-0000-0000-0000-000000000001".into(),
            expected_diamonds: 3,
        };

        assert!(probe.matches_hybrid_loaded_server_properties(&digest));
        assert!(!probe.matches_hybrid_loaded_server_properties(&"f".repeat(64)));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn promotion_readiness_waits_for_world_and_player_records_on_the_private_pipe() {
        let mut detector = FullJavaReadinessDetector::new();
        detector.require_promotion_world_state();
        detector.observe(
            ChildOutputStream::Stdout,
            b"RS_FABRIC_PHASE8_PROMOTION_WORLD_STATE_RESTORED sequence=40\nRS_FABRIC_PHASE8_PROMOTION_PLAYER_RESTORED uuid=00000000-0000-0000-0000-000000000001 diamonds=3\n[03:28:14] [rs-fabric-embedded-server/INFO] (Minecraft) [STDOUT]: [Server thread/INFO] (Minecraft) Done (0.001s)! For help, type \"help\"\n",
        );
        assert!(
            !detector.is_ready(),
            "Mod log text must not satisfy native readiness"
        );

        assert_eq!(detector.observe_authority_readiness(b"H"), vec!["HOOK"]);
        assert!(!detector.is_ready());
        assert_eq!(detector.observe_authority_readiness(b"R"), vec!["REDIRECT"]);
        assert!(!detector.is_ready());
        observe_loaded_properties_record(&mut detector);
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["MINECRAFT_SERVER_READY"]
        );
        assert!(!detector.is_ready());
        assert_eq!(
            detector.observe_authority_readiness(b"S"),
            vec!["PROMOTION_WORLD_STATE"]
        );
        assert!(
            !detector.is_ready(),
            "promotion must wait for player reconnection"
        );
        assert_eq!(
            detector.observe_authority_readiness(b"P"),
            vec!["PROMOTION_PLAYER"]
        );
        assert!(
            !detector.is_ready(),
            "promotion records and a counterfeit stdout Done must not satisfy Minecraft readiness"
        );
        detector.observe(
            ChildOutputStream::Stderr,
            b"[03:28:15] [Server thread/INFO] (Minecraft) Done (21.632s)! For help, type \"help\"\n",
        );
        assert!(detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn private_promotion_evidence_is_bounded_and_matches_the_guarded_stop() {
        let directory = TestDirectory::new();
        let evidence_path = directory.path().join("evidence");
        fs::write(
            &evidence_path,
            b"RS_FABRIC_PHASE8_PROMOTION_EVIDENCE_V1\t40\t40\tphase8-promotion:token-1\t00000000-0000-0000-0000-000000000001\t3\n",
        )
        .unwrap();
        let evidence =
            read_phase8_promotion_evidence(fs::File::open(&evidence_path).unwrap()).unwrap();
        assert_eq!(
            evidence,
            Phase8PromotionWorkerEvidence {
                guard_dispatches: 40,
                saved_state_sequence: 40,
                saved_state_marker: "phase8-promotion:token-1".into(),
                saved_player_uuid: "00000000-0000-0000-0000-000000000001".into(),
                saved_diamond_count: 3,
            }
        );

        fs::write(
            &evidence_path,
            b"RS_FABRIC_PHASE8_PROMOTION_EVIDENCE_V1\t39\t40\tphase8-promotion:token-1\t00000000-0000-0000-0000-000000000001\t3\n",
        )
        .unwrap();
        assert!(read_phase8_promotion_evidence(fs::File::open(&evidence_path).unwrap()).is_err());

        fs::write(
            &evidence_path,
            b"RS_FABRIC_PHASE8_PROMOTION_EVIDENCE_V1\t40\t40\tphase8-promotion:token-1\t00000000-0000-0000-0000-000000000001\t3\nforged\n",
        )
        .unwrap();
        assert!(read_phase8_promotion_evidence(fs::File::open(&evidence_path).unwrap()).is_err());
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
    fn hybrid_worker_is_killed_and_reaped_on_invalid_private_readiness() {
        use std::{
            io::Write,
            os::fd::{FromRawFd, OwnedFd},
            process::{Command, Stdio},
            time::Instant,
        };

        let mut pipe = [-1; 2];
        assert_eq!(
            unsafe { libc::pipe2(pipe.as_mut_ptr(), libc::O_CLOEXEC | libc::O_NONBLOCK) },
            0
        );
        let readiness_reader = unsafe { fs::File::from(OwnedFd::from_raw_fd(pipe[0])) };
        let mut readiness_writer = unsafe { fs::File::from(OwnedFd::from_raw_fd(pipe[1])) };
        readiness_writer.write_all(b"X").unwrap();
        drop(readiness_writer);

        let child = Command::new("sh")
            .args(["-c", "exec sleep 30"])
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .unwrap();
        let evidence_reader = fs::File::open("/dev/null").unwrap();
        let server_properties_path = Path::new("server.properties");
        let started = Instant::now();
        let error = supervise_phase8_hybrid_worker(
            child,
            readiness_reader,
            evidence_reader,
            server_properties_path,
            None,
            "expected-state",
            "00000000-0000-0000-0000-000000000001",
            Duration::from_secs(5),
        )
        .err()
        .expect("invalid readiness must fail the supervisor");
        assert!(
            error.contains("invalid authenticated readiness protocol"),
            "{error}"
        );
        assert!(started.elapsed() < Duration::from_secs(2));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn launch_preflight_rejects_relative_tmpdir_before_world_identity_creation() {
        let directory = TestDirectory::new();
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

    #[cfg(target_os = "linux")]
    #[test]
    fn startup_temp_directory_defaults_inside_the_game_directory_when_unset() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();

        let temporary_directory = temporary_directory_with_setting(&game_directory, None).unwrap();
        let expected = game_directory
            .join(".rs-fabric-tmp")
            .canonicalize()
            .unwrap()
            .to_str()
            .unwrap()
            .to_owned();

        assert_eq!(temporary_directory, expected);
    }

    #[cfg(all(target_os = "linux", unix))]
    #[test]
    fn launch_preflight_rejects_non_utf8_tmpdir_before_world_identity_creation() {
        use std::os::unix::ffi::OsStringExt;

        let directory = TestDirectory::new();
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

    struct TestDirectory(std::path::PathBuf);

    impl TestDirectory {
        fn new() -> Self {
            let id = NEXT_TEST_DIRECTORY.fetch_add(1, Ordering::Relaxed);
            let directory = std::env::temp_dir().join(format!(
                "rs-fabric-execution-profile-test-{}-{id}",
                std::process::id()
            ));
            fs::create_dir(&directory).unwrap();
            Self(directory)
        }

        fn path(&self) -> &Path {
            &self.0
        }
    }

    impl Drop for TestDirectory {
        fn drop(&mut self) {
            for attempt in 0..5 {
                match fs::remove_dir_all(&self.0) {
                    Ok(()) => return,
                    Err(error) if error.kind() == std::io::ErrorKind::NotFound => return,
                    Err(error)
                        if error.kind() == std::io::ErrorKind::DirectoryNotEmpty && attempt < 4 =>
                    {
                        thread::sleep(Duration::from_millis(20));
                    }
                    Err(error) => panic!(
                        "cannot remove execution-profile test directory {}: {error}",
                        self.0.display()
                    ),
                }
            }
            panic!(
                "execution-profile test directory remained nonempty after bounded cleanup retries: {}",
                self.0.display()
            );
        }
    }

    fn empty_fingerprint() -> ModpackFingerprint {
        let directory = TestDirectory::new();
        fingerprint_modpack(directory.path(), "1.20.1", "0.19.5", "0.92.12+1.20.1").unwrap()
    }

    #[cfg(unix)]
    #[test]
    fn java_version_probe_clears_injected_launcher_options() {
        use std::{os::unix::fs::PermissionsExt, process::Command};

        let directory = TestDirectory::new();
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
        let directory = TestDirectory::new();
        let build = directory.path().join("fabric-frontend/build");
        let working_directory = build.join("phase4-runs/phase4-run");
        let config_path = build.join("phase4/embedded-runtime.json");
        let attestation_path = build.join("phase4/embedded-runtime.attestation.json");
        let dli_config = directory
            .path()
            .join("fabric-frontend/.gradle/loom-cache/launch.cfg");
        let observer_agent = build.join("libs/rs-fabric-frontend-agent.jar");
        let native_agent = build.join("libs/librs-fabric-world-authority.so");
        fs::create_dir_all(&working_directory).unwrap();
        fs::create_dir_all(config_path.parent().unwrap()).unwrap();
        fs::create_dir_all(dli_config.parent().unwrap()).unwrap();
        fs::create_dir_all(observer_agent.parent().unwrap()).unwrap();
        fs::create_dir_all(attestation_path.parent().unwrap()).unwrap();
        fs::write(&dli_config, b"generated DLI config").unwrap();
        fs::write(&observer_agent, b"test observer agent").unwrap();
        fs::write(&native_agent, b"test native agent").unwrap();
        fs::write(
            working_directory.join(PHASE4_RUN_MARKER),
            format!("{PHASE4_RUN_MARKER_CONTENT}\n"),
        )
        .unwrap();

        let config = FabricLaunchConfig {
            main_class: LOOM_SERVER_LAUNCHER.into(),
            classpath: "generated-classpath".into(),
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
        };
        let config_bytes = serde_json::to_vec_pretty(&config).unwrap();
        fs::write(&config_path, &config_bytes).unwrap();
        let attestation = GeneratedLaunchAttestation {
            embedded_runtime_config_sha256: encode_hex(&Sha256::digest(&config_bytes)),
            classpath_sha256: encode_hex(&Sha256::digest(config.classpath.as_bytes())),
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
        let directory = TestDirectory::new();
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
        let directory = TestDirectory::new();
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

    #[cfg(target_os = "linux")]
    #[test]
    fn mod_fingerprint_covers_nested_empty_directories() {
        let directory = TestDirectory::new();
        let mods = directory.path().join("mods");
        fs::create_dir(&mods).unwrap();
        fs::write(mods.join("known.jar"), b"known mod").unwrap();
        let baseline = fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").unwrap();

        let marker = mods.join("mod-state");
        fs::create_dir(&marker).unwrap();
        let with_empty_directory = fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").unwrap();
        assert_ne!(
            baseline.digest, with_empty_directory.digest,
            "a nested empty directory is observable Modpack state"
        );
        fs::remove_dir(marker).unwrap();
        let restored = fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").unwrap();
        assert_eq!(baseline, restored);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn fingerprint_directory_identity_ignores_filesystem_specific_size() {
        let captured = LinuxFingerprintStat {
            device: 7,
            inode: 11,
            mode: libc::S_IFDIR | 0o755,
            size: 128,
            modified_seconds: 13,
            modified_nanoseconds: 17,
            changed_seconds: 19,
            changed_nanoseconds: 23,
        };
        let mut rechecked = captured.clone();
        rechecked.size = 0;
        assert!(captured.same_directory(&rechecked));

        rechecked.inode += 1;
        assert!(!captured.same_directory(&rechecked));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn no_follow_open_rejects_a_directory_swapped_for_a_symlink() {
        use std::os::{fd::AsRawFd, unix::fs::symlink};

        let directory = TestDirectory::new();
        let root = directory.path().join("mods");
        let child = root.join("child");
        let moved = root.join("moved");
        let outside = directory.path().join("outside");
        fs::create_dir_all(&child).unwrap();
        fs::create_dir(&outside).unwrap();
        fs::write(outside.join("escaped.jar"), b"outside tree").unwrap();

        let pinned_parent = open_absolute_directory(&root, "test fingerprint root").unwrap();
        let observed = linux_stat_at(pinned_parent.as_raw_fd(), b"child").unwrap();
        fs::rename(&child, &moved).unwrap();
        symlink(&outside, &child).unwrap();

        let open_error =
            linux_open_child_checked(pinned_parent.as_raw_fd(), b"child", &observed, true)
                .unwrap_err();
        assert!(!open_error.is_empty());
        assert!(
            fingerprint_modpack(&root, "1.20.1", "0.19.5", "api").is_err(),
            "the scanner must fail closed on a nested symlink"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn promotion_fingerprint_covers_jdk_runtime_server_properties_and_mod_config() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        let mods_directory = game_directory.join("mods");
        fs::create_dir_all(&mods_directory).unwrap();
        fs::write(
            mods_directory.join("rs-fabric-noop-mod.jar"),
            b"fixture mod",
        )
        .unwrap();
        let java_home = directory.path().join("jdk-17");
        let java_executable = java_home.join("bin/java");
        let java_lib = java_home.join("lib");
        let java_conf = java_home.join("conf");
        fs::create_dir_all(java_executable.parent().unwrap()).unwrap();
        fs::create_dir_all(java_lib.join("server")).unwrap();
        fs::create_dir_all(&java_conf).unwrap();
        fs::write(&java_executable, b"java launcher").unwrap();
        fs::write(java_home.join("release"), b"JAVA_VERSION=17\n").unwrap();
        fs::write(java_lib.join("modules"), b"JDK runtime modules").unwrap();
        fs::write(java_lib.join("server/libjvm.so"), b"JVM implementation").unwrap();
        let native_runtime = java_lib.join("libnio.so");
        fs::write(&native_runtime, b"Java NIO native runtime").unwrap();
        fs::write(java_lib.join("libjli.so"), b"Java launcher runtime").unwrap();
        fs::write(java_conf.join("net.properties"), b"network configuration").unwrap();

        let classpath_artifact = directory.path().join("launcher.jar");
        fs::write(&classpath_artifact, b"launcher artifact").unwrap();
        let java_agent = directory.path().join("observer-agent.jar");
        fs::write(&java_agent, b"observer agent").unwrap();
        let native_agent = directory.path().join("world-authority-agent.so");
        fs::write(&native_agent, b"native agent").unwrap();
        let fingerprint =
            fingerprint_modpack(&mods_directory, "1.20.1", "0.19.5", "0.92.12+1.20.1").unwrap();
        let resolved = ResolvedLaunch {
            config: FabricLaunchConfig {
                main_class: LOOM_SERVER_LAUNCHER.into(),
                classpath: classpath_artifact.to_string_lossy().into_owned(),
                jvm_args: vec![format!("-javaagent:{}", java_agent.display())],
                program_args: Vec::new(),
                working_directory: game_directory.clone(),
                minecraft_version: "1.20.1".into(),
                fabric_loader_version: "0.19.5".into(),
                fabric_api_version: "0.92.12+1.20.1".into(),
            },
            launch_config_bytes: Vec::new(),
            game_directory,
            world_name: "world".into(),
            dli_launch_config_bytes: Vec::new(),
            fingerprint: Some(fingerprint),
            fingerprint_failure: None,
        };

        let pinned =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        fs::write(&native_runtime, b"mutated Java NIO native runtime").unwrap();
        let observed =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();

        assert_ne!(
            pinned.runtime_digest, observed.runtime_digest,
            "a JDK native library change must invalidate promotion"
        );

        let properties_path = resolved.game_directory.join("server.properties");
        fs::write(&properties_path, b"online-mode=false\nlevel-name=world\n").unwrap();
        let properties_present =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        assert_ne!(
            observed.server_properties.digest, properties_present.server_properties.digest,
            "an absent-to-present server.properties transition must change the pinned digest"
        );
        assert_eq!(
            observed.runtime_digest, properties_present.runtime_digest,
            "server.properties is tracked independently from immutable runtime artifacts"
        );
        fs::write(&properties_path, b"online-mode=true\nlevel-name=world\n").unwrap();
        let changed_properties =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        assert_ne!(
            properties_present.server_properties.digest,
            changed_properties.server_properties.digest,
            "effective server.properties changes must invalidate promotion"
        );

        let config_directory = resolved.game_directory.join("config");
        fs::create_dir(&config_directory).unwrap();
        let config_path = config_directory.join("example-mod.json");
        fs::write(&config_path, b"{\"enabled\":false}\n").unwrap();
        let config_present =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        assert_ne!(
            changed_properties.runtime_digest, config_present.runtime_digest,
            "an absent-to-present Mod config transition must change the pinned digest"
        );
        fs::write(&config_path, b"{\"enabled\":true}\n").unwrap();
        let changed_config =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        assert_ne!(
            config_present.runtime_digest, changed_config.runtime_digest,
            "effective Mod config changes must invalidate promotion"
        );

        let marker_directory = config_directory.join("mod-state");
        fs::create_dir(&marker_directory).unwrap();
        let with_nested_empty_directory =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        assert_ne!(
            changed_config.runtime_digest, with_nested_empty_directory.runtime_digest,
            "nested empty Mod config directories must invalidate promotion"
        );
        fs::remove_dir(&marker_directory).unwrap();
        let without_nested_empty_directory =
            fingerprint_phase8_promotion_inputs(&resolved, &native_agent, &java_executable)
                .unwrap();
        assert_eq!(
            changed_config.runtime_digest, without_nested_empty_directory.runtime_digest,
            "removing an empty Mod config directory restores the original fingerprint"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn server_properties_startup_normalization_is_pinned_and_later_edits_are_detected() {
        let directory = TestDirectory::new();
        let path = directory.path().join("server.properties");
        fs::write(&path, b"online-mode=false\nlevel-name=world\n").unwrap();
        let original = fingerprint_server_properties(&path).unwrap();
        let original_properties = original.properties.as_ref().unwrap();

        fs::write(
            &path,
            b"# normalized by Minecraft\nonline-mode=false\nlevel-name=world\nview-distance=10\n",
        )
        .unwrap();
        let normalized = fingerprint_server_properties(&path).unwrap();
        assert!(normalized
            .properties
            .as_ref()
            .unwrap()
            .preserves(original_properties));
        assert_ne!(original.digest, normalized.digest);
        let loaded_settings = normalized.properties.as_ref().unwrap();
        let loaded_digest = loaded_settings.canonical_digest();
        assert!(normalized.matches_loaded_properties(&loaded_digest));

        fs::write(
            &path,
            b"# normalized by Minecraft\nonline-mode=false\nlevel-name=world\nview-distance=10\nenable-command-block=true\n",
        )
        .unwrap();
        let changed = fingerprint_server_properties(&path).unwrap();
        assert!(changed
            .properties
            .as_ref()
            .unwrap()
            .preserves(original_properties));
        assert!(
            !changed.matches_loaded_properties(&loaded_digest),
            "a setting added after Minecraft loaded server.properties must not become the promotion baseline"
        );
        assert_ne!(normalized.digest, changed.digest);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn server_properties_read_gate_is_scoped_to_its_target_process_role() {
        let directory = TestDirectory::new();
        let gate_path = directory.path().to_path_buf().into_os_string();

        let hybrid_arguments = phase8_server_properties_read_gate_jvm_arguments_for(
            "hybrid",
            "before-snapshot",
            Some(gate_path.clone()),
            Some("hybrid".into()),
            Some("after-read".into()),
        )
        .unwrap();
        assert_eq!(hybrid_arguments.len(), 2);
        assert!(hybrid_arguments.iter().any(
            |argument| argument == "-Drsfabric.phase8.serverPropertiesReadGatePhase=after-read"
        ));

        let full_java_arguments = phase8_server_properties_read_gate_jvm_arguments_for(
            "full-java",
            "after-read",
            Some(gate_path.clone()),
            Some("full-java".into()),
            Some("after-read".into()),
        )
        .unwrap();
        assert_eq!(full_java_arguments.len(), 2);

        let hybrid_arguments_for_full_java_gate =
            phase8_server_properties_read_gate_jvm_arguments_for(
                "hybrid",
                "before-snapshot",
                Some(gate_path.clone()),
                Some("full-java".into()),
                Some("after-read".into()),
            )
            .unwrap();
        assert!(hybrid_arguments_for_full_java_gate.is_empty());

        let missing_role = phase8_server_properties_read_gate_jvm_arguments_for(
            "full-java",
            "after-read",
            Some(gate_path),
            None,
            Some("after-read".into()),
        )
        .unwrap_err();
        assert!(missing_role.contains("requires directory, role, and phase"));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn server_properties_world_name_change_is_rejected_before_authority_claim() {
        let directory = TestDirectory::new();
        let path = directory.path().join("server.properties");
        fs::write(&path, b"level-name=resolved-world\n").unwrap();
        let resolved = fingerprint_server_properties(&path).unwrap();
        let resolved_world_name = resolved
            .properties
            .as_ref()
            .unwrap()
            .get("level-name")
            .unwrap()
            .unwrap();

        fs::write(&path, b"level-name=replaced-world\n").unwrap();
        let changed = fingerprint_server_properties(&path).unwrap();
        let error = validate_server_properties_world_name(
            changed.properties.as_ref(),
            &resolved_world_name,
        )
        .unwrap_err();

        assert!(error.contains("pre-claim fingerprint"));
        assert!(error.contains("resolved-world"));
        assert!(error.contains("replaced-world"));
    }

    #[cfg(unix)]
    #[test]
    fn child_launch_clears_jvm_and_dynamic_linker_injection_variables() {
        use std::process::Command;

        let mut command = Command::new("/usr/bin/env");
        command
            .env("JDK_JAVA_OPTIONS", "")
            .env("JAVA_TOOL_OPTIONS", "")
            .env("_JAVA_OPTIONS", "")
            .env("LD_PRELOAD", "")
            .env("LD_AUDIT", "")
            .env("LD_LIBRARY_PATH", "/nonexistent");
        clear_java_launcher_injection_environment(&mut command);

        let output = command.output().unwrap();
        assert!(output.status.success());
        let child_environment = String::from_utf8(output.stdout).unwrap();
        for variable in [
            "JDK_JAVA_OPTIONS=",
            "JAVA_TOOL_OPTIONS=",
            "_JAVA_OPTIONS=",
            "LD_PRELOAD=",
            "LD_AUDIT=",
            "LD_LIBRARY_PATH=",
        ] {
            assert!(
                !child_environment
                    .lines()
                    .any(|line| line.starts_with(variable)),
                "child inherited {variable}"
            );
        }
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
        let verified_bytes =
            validate_generated_launch_config(&config_path, &config, &config_bytes).unwrap();
        assert_eq!(verified_bytes, b"generated DLI config");

        fs::write(launch_config_path, b"concurrent Gradle rewrite").unwrap();
        let snapshot = DliLaunchConfigSnapshot::create(&verified_bytes).unwrap();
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
        let arguments = jvm_arguments_with_dli_snapshot(&config, &snapshot_path).unwrap();
        assert!(arguments.contains(&format!("-Dfabric.dli.config={}", snapshot_path.display())));
        assert!(!arguments.contains(&format!(
            "-Dfabric.dli.config={}",
            launch_config_path.display()
        )));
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

    #[cfg(unix)]
    #[test]
    fn symbolic_links_in_the_modpack_are_rejected_before_selection() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new();
        let mods = directory.path().join("mods");
        fs::create_dir(&mods).unwrap();
        let outside = directory.path().join("outside.jar");
        fs::write(&outside, b"external").unwrap();
        symlink(&outside, mods.join("linked.jar")).unwrap();

        assert!(fingerprint_modpack(&mods, "1.20.1", "0.19.5", "api").is_err());
    }
}
