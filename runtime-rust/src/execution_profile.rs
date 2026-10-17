#[cfg(target_os = "linux")]
use std::{
    collections::HashSet,
    net::{IpAddr, Ipv4Addr, Ipv6Addr},
};
#[cfg(target_os = "linux")]
use std::{
    fs::File,
    io::Write,
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    process::{Child, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc,
    },
    thread,
    time::{Duration, Instant},
};
use std::{
    fs::{self, Metadata},
    io::Read,
    path::{Path, PathBuf},
    process::Command,
    time::SystemTime,
};

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[cfg(target_os = "linux")]
use crate::world_authority::{prepare_world_root, WorldAuthorityLease};
use crate::{
    bounded_io::{open_regular_file, read_regular_file},
    java_properties::JavaProperties,
    world_authority::world_directory_for_level_name,
    TARGET_MINECRAFT_VERSION,
};

#[cfg(target_os = "linux")]
const MISSING_SERVER_PROPERTIES_SHA256: &str =
    "64ffd8a3cb4bcd836d75b2cc1b4286e3aac673f24bbbbe88162f6696467c4560";

#[cfg(target_os = "linux")]
use crate::java_properties::parse_properties;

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
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct FullJavaBindEndpoint {
    address: IpAddr,
    port: u16,
    socket_inode: u64,
}

#[cfg(target_os = "linux")]
#[derive(Default)]
struct FullJavaReadinessDetector {
    server_ready_record_seen: bool,
    startup_shutdown_record_seen: bool,
    authority_records_seen: usize,
    authority_records_valid: bool,
    reading_properties_payload: bool,
    properties_payload: Vec<u8>,
    reading_bind_payload: bool,
    bind_payload: Vec<u8>,
    bind_endpoint: Option<FullJavaBindEndpoint>,
    loaded_properties_digest: Option<String>,
    raw_properties_sha256: Option<String>,
    expected_properties_digest: Option<String>,
    server_properties_file_was_present: bool,
    properties_snapshot_checked: bool,
    server_listener_verified: bool,
}

#[cfg(target_os = "linux")]
#[derive(Default)]
struct FullJavaChildOutputFramer {
    stdout_at_line_start: bool,
    stderr_at_line_start: bool,
    stdout_after_carriage_return: bool,
    stderr_after_carriage_return: bool,
}

#[cfg(target_os = "linux")]
impl FullJavaChildOutputFramer {
    fn new() -> Self {
        Self {
            stdout_at_line_start: true,
            stderr_at_line_start: true,
            stdout_after_carriage_return: false,
            stderr_after_carriage_return: false,
        }
    }

    fn frame(&mut self, stream: ChildOutputStream, bytes: &[u8]) -> Vec<u8> {
        let (at_line_start, after_carriage_return, label) = match stream {
            ChildOutputStream::Stdout => (
                &mut self.stdout_at_line_start,
                &mut self.stdout_after_carriage_return,
                b"[FULL_JAVA child stdout] ".as_slice(),
            ),
            ChildOutputStream::Stderr => (
                &mut self.stderr_at_line_start,
                &mut self.stderr_after_carriage_return,
                b"[FULL_JAVA child stderr] ".as_slice(),
            ),
            ChildOutputStream::AuthorityReadiness => return bytes.to_vec(),
        };
        let mut framed = Vec::with_capacity(bytes.len() + label.len());
        for byte in bytes {
            if *after_carriage_return {
                *after_carriage_return = false;
                if *byte == b'\n' {
                    framed.push(*byte);
                    continue;
                }
            }
            if *at_line_start {
                framed.extend_from_slice(label);
                *at_line_start = false;
            }
            framed.push(*byte);
            match *byte {
                b'\n' => *at_line_start = true,
                b'\r' => {
                    *at_line_start = true;
                    *after_carriage_return = true;
                }
                _ => {}
            }
        }
        framed
    }

    fn finish_line(&mut self, stream: ChildOutputStream) -> Option<&'static [u8]> {
        let (at_line_start, after_carriage_return) = match stream {
            ChildOutputStream::Stdout => (
                &mut self.stdout_at_line_start,
                &mut self.stdout_after_carriage_return,
            ),
            ChildOutputStream::Stderr => (
                &mut self.stderr_at_line_start,
                &mut self.stderr_after_carriage_return,
            ),
            ChildOutputStream::AuthorityReadiness => return None,
        };
        *after_carriage_return = false;
        if *at_line_start {
            None
        } else {
            *at_line_start = true;
            Some(b"\n")
        }
    }
}

#[cfg(target_os = "linux")]
impl FullJavaReadinessDetector {
    fn new() -> Self {
        Self {
            server_ready_record_seen: false,
            startup_shutdown_record_seen: false,
            authority_records_seen: 0,
            authority_records_valid: true,
            reading_properties_payload: false,
            properties_payload: Vec::with_capacity(128),
            reading_bind_payload: false,
            bind_payload: Vec::with_capacity(19),
            bind_endpoint: None,
            loaded_properties_digest: None,
            raw_properties_sha256: None,
            expected_properties_digest: None,
            server_properties_file_was_present: false,
            properties_snapshot_checked: false,
            server_listener_verified: false,
        }
    }

    fn new_for_launch(
        expected_properties_digest: String,
        server_properties_file_was_present: bool,
    ) -> Self {
        Self {
            expected_properties_digest: Some(expected_properties_digest),
            server_properties_file_was_present,
            ..Self::new()
        }
    }

    fn is_ready(&self) -> bool {
        self.server_ready_record_seen
            && !self.startup_shutdown_record_seen
            && self.authority_records_valid
            && !self.reading_properties_payload
            && !self.reading_bind_payload
            && self.authority_records_seen == 5
            && self.bind_endpoint.is_some()
            && self.loaded_properties_digest.is_some()
            && self.raw_properties_sha256.is_some()
            && self.properties_snapshot_checked
            && self.server_listener_verified
    }

    fn observe_authority_readiness(&mut self, bytes: &[u8]) -> Vec<&'static str> {
        let mut observed = Vec::new();
        for byte in bytes {
            if !self.authority_records_valid {
                continue;
            }
            if self.reading_bind_payload {
                self.bind_payload.push(*byte);
                if self.bind_payload.len() == 27 {
                    let family = self.bind_payload[0];
                    let port = u16::from_be_bytes([self.bind_payload[1], self.bind_payload[2]]);
                    let address_bytes = &self.bind_payload[3..19];
                    let socket_inode = u64::from_be_bytes(
                        self.bind_payload[19..27]
                            .try_into()
                            .expect("bind record has 8 socket inode bytes"),
                    );
                    let address = match family {
                        4 if address_bytes[4..].iter().all(|byte| *byte == 0) => {
                            IpAddr::V4(Ipv4Addr::new(
                                address_bytes[0],
                                address_bytes[1],
                                address_bytes[2],
                                address_bytes[3],
                            ))
                        }
                        6 => IpAddr::V6(Ipv6Addr::from(
                            <[u8; 16]>::try_from(address_bytes)
                                .expect("bind record has 16 address bytes"),
                        )),
                        _ => {
                            self.authority_records_valid = false;
                            continue;
                        }
                    };
                    if port == 0 || socket_inode == 0 {
                        self.authority_records_valid = false;
                        continue;
                    }
                    self.bind_endpoint = Some(FullJavaBindEndpoint {
                        address,
                        port,
                        socket_inode,
                    });
                    self.reading_bind_payload = false;
                    self.authority_records_seen = 4;
                    observed.push("BIND");
                }
                continue;
            }
            if self.reading_properties_payload {
                if !byte.is_ascii_hexdigit() || byte.is_ascii_uppercase() {
                    self.authority_records_valid = false;
                    continue;
                }
                self.properties_payload.push(*byte);
                if self.properties_payload.len() == 128 {
                    let loaded = std::str::from_utf8(&self.properties_payload[..64])
                        .expect("validated readiness digest is ASCII");
                    let raw = std::str::from_utf8(&self.properties_payload[64..])
                        .expect("validated readiness digest is ASCII");
                    self.loaded_properties_digest = Some(loaded.to_owned());
                    self.raw_properties_sha256 = Some(raw.to_owned());
                    self.reading_properties_payload = false;
                    self.authority_records_seen = 3;
                    observed.push("PROPERTIES");
                }
                continue;
            }

            let expected = match self.authority_records_seen {
                0 => b'H',
                1 => b'R',
                2 => b'C',
                3 => b'B',
                4 if *byte == b'D' || *byte == b'S' => *byte,
                _ => {
                    self.authority_records_valid = false;
                    continue;
                }
            };
            if *byte != expected {
                self.authority_records_valid = false;
                continue;
            }
            match expected {
                b'H' => {
                    self.authority_records_seen = 1;
                    observed.push("HOOK");
                }
                b'R' => {
                    self.authority_records_seen = 2;
                    observed.push("REDIRECT");
                }
                b'C' => {
                    self.reading_properties_payload = true;
                    self.properties_payload.clear();
                }
                b'B' => {
                    self.reading_bind_payload = true;
                    self.bind_payload.clear();
                }
                b'D' => {
                    self.authority_records_seen = 5;
                    self.server_ready_record_seen = true;
                    observed.push("SERVER_READY");
                }
                b'S' => {
                    self.authority_records_seen = 5;
                    self.startup_shutdown_record_seen = true;
                    observed.push("STARTUP_STOP_REQUESTED");
                }
                _ => unreachable!(),
            }
        }
        observed
    }

    fn verify_properties_snapshot(
        &mut self,
        game_directory: &Path,
        original_properties: &JavaProperties,
    ) -> Result<(), String> {
        if self.loaded_properties_digest.is_none() {
            return Ok(());
        }
        if self.loaded_properties_digest.as_deref() != self.expected_properties_digest.as_deref()
            && self.expected_properties_digest.is_some()
        {
            return Err("Minecraft's loaded server.properties map differs from the immutable Rust preflight map".into());
        }
        let path = game_directory.join("server.properties");
        if let Err(error) = fs::symlink_metadata(&path) {
            if error.kind() == std::io::ErrorKind::NotFound
                && !self.server_properties_file_was_present
            {
                if self.raw_properties_sha256.as_deref() != Some(MISSING_SERVER_PROPERTIES_SHA256) {
                    return Err(
                        "Minecraft's missing server.properties snapshot used an invalid sentinel"
                            .into(),
                    );
                }
                self.properties_snapshot_checked = true;
                return Ok(());
            }
            return Err(format!(
                "cannot inspect FULL_JAVA server.properties {}: {error}",
                path.display()
            ));
        }
        let bytes = read_regular_file(&path, 1024 * 1024, "FULL_JAVA server properties")?;
        let raw_digest = sha256_hex(&bytes);
        let receipt_raw_digest = self.raw_properties_sha256.as_deref();
        if receipt_raw_digest != Some(raw_digest.as_str()) {
            return Err(
                "FULL_JAVA server.properties changed while its private readiness receipt was in transit"
                    .into(),
            );
        }
        let current_properties = parse_properties(&bytes)?;
        if !current_properties.matches_minecraft_1_20_1_startup(original_properties) {
            return Err(
                "Minecraft startup server.properties differs from the pinned defaults and launch overrides"
                    .into(),
            );
        }
        self.properties_snapshot_checked = true;
        Ok(())
    }
}

#[cfg(target_os = "linux")]
fn sha256_hex(bytes: &[u8]) -> String {
    let mut encoded = String::with_capacity(64);
    for byte in Sha256::digest(bytes) {
        use std::fmt::Write as _;
        write!(encoded, "{byte:02x}").expect("writing to a String cannot fail");
    }
    encoded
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
const FULL_JAVA_STARTUP_TIMEOUT: Duration = Duration::from_secs(900);
#[cfg(target_os = "linux")]
const FULL_JAVA_GRACEFUL_SHUTDOWN_TIMEOUT: Duration = Duration::from_secs(900);
#[cfg(target_os = "linux")]
const FULL_JAVA_TERM_GRACE: Duration = Duration::from_secs(120);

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
    #[serde(rename = "mainClass")]
    main_class: String,
    classpath: String,
    #[serde(rename = "systemClasspath")]
    system_classpath: String,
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
    #[serde(rename = "systemClasspathSha256")]
    system_classpath_sha256: String,
    #[serde(rename = "dliLaunchConfigPath")]
    dli_launch_config_path: PathBuf,
    #[serde(rename = "dliLaunchConfigSha256")]
    dli_launch_config_sha256: String,
}

#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
struct ResolvedLaunch {
    config: FabricLaunchConfig,
    game_directory: PathBuf,
    world_name: String,
    original_server_properties: JavaProperties,
    expected_server_properties_digest: String,
    server_properties_file_was_present: bool,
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
        const REQUIRED_SEALS: libc::c_int =
            libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
        let name = std::ffi::CString::new("rs-fabric-dli-config")
            .expect("static memfd name has no interior NUL");
        // SAFETY: memfd_create reads the NUL-terminated name and returns one
        // owned descriptor or -1; the descriptor is immediately wrapped below.
        let descriptor = unsafe {
            libc::memfd_create(name.as_ptr(), libc::MFD_CLOEXEC | libc::MFD_ALLOW_SEALING)
        };
        if descriptor == -1 {
            return Err(format!(
                "cannot create immutable Loom config memfd: {}",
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
            return Err("Loom config memfd did not retain all required immutability seals".into());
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
    let (original_server_properties, server_properties_file_was_present) =
        match fs::symlink_metadata(&properties_path) {
            Ok(_) => {
                let bytes = read_regular_file(&properties_path, 1024 * 1024, "server properties")?;
                let properties = crate::java_properties::parse_properties(&bytes)?;
                (properties, true)
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                (JavaProperties::default(), false)
            }
            Err(error) => {
                return Err(format!(
                    "cannot inspect server properties {}: {error}",
                    properties_path.display()
                ));
            }
        };
    let expected_server_properties_digest = original_server_properties
        .minecraft_1_20_1_effective_map()
        .ok_or_else(|| {
            "server.properties cannot be normalized using the pinned Minecraft 1.20.1 rules"
                .to_string()
        })?
        .canonical_digest();
    let world_name = original_server_properties
        .get("level-name")?
        .unwrap_or_else(|| "world".into());
    world_directory_for_level_name(&game_directory, &world_name)?;
    Ok(ResolvedLaunch {
        config,
        game_directory,
        world_name,
        original_server_properties,
        expected_server_properties_digest,
        server_properties_file_was_present,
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
        || config.system_classpath.is_empty()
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
    validate_system_classpath_projection(&config.classpath, &config.system_classpath)?;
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
            || argument.starts_with("-Djava.class.path=")
            || argument.starts_with("-Drsfabric.observer.systemClasspath=")
            || argument.starts_with("-Drsfabric.observer.knotClasspath=")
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

pub(crate) fn validate_system_classpath_projection(
    complete_classpath: &str,
    system_classpath: &str,
) -> Result<(), String> {
    let complete =
        std::env::split_paths(std::ffi::OsStr::new(complete_classpath)).collect::<Vec<_>>();
    let system = std::env::split_paths(std::ffi::OsStr::new(system_classpath)).collect::<Vec<_>>();
    if complete.iter().any(|entry| entry.as_os_str().is_empty())
        || system.iter().any(|entry| entry.as_os_str().is_empty())
    {
        return Err("generated Fabric classpaths contain an empty entry".into());
    }
    let is_minecraft_game_jar = |entry: &PathBuf| {
        entry
            .file_name()
            .and_then(|name| name.to_str())
            .is_some_and(|name| name.starts_with("minecraft-merged-"))
            && entry.extension().and_then(|extension| extension.to_str()) == Some("jar")
    };
    if complete
        .iter()
        .filter(|entry| is_minecraft_game_jar(entry))
        .count()
        != 1
        || system.iter().any(|entry| is_minecraft_game_jar(entry))
    {
        return Err(
            "generated system classpath must contain no Minecraft game jar and Knot must contain exactly one"
                .into(),
        );
    }

    let mut system_entries = system.iter().peekable();
    let mut omitted_minecraft_game_jar = None;
    for entry in &complete {
        if system_entries
            .peek()
            .is_some_and(|system_entry| **system_entry == *entry)
        {
            system_entries.next();
            continue;
        }
        if omitted_minecraft_game_jar.is_some() || !is_minecraft_game_jar(entry) {
            return Err(
                "system classpath must preserve the generated Knot classpath except for its one Loom Minecraft game jar"
                    .into(),
            );
        }
        omitted_minecraft_game_jar = Some(entry);
    }
    if system_entries.next().is_some() || omitted_minecraft_game_jar.is_none() {
        return Err(
            "system classpath must omit exactly the generated Loom Minecraft game jar".into(),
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
    let system_classpath_digest = encode_hex(&Sha256::digest(config.system_classpath.as_bytes()));
    if attestation.system_classpath_sha256 != system_classpath_digest {
        return Err(
            "generated Fabric system classpath does not match its build attestation".into(),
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

    let java_executable = java17_executable()?;
    let native_agent = expected_world_authority_native_agent(&resolved.config.working_directory)?;
    let startup_inputs = prepare_full_java_startup_inputs(
        &resolved.game_directory,
        &native_agent,
        std::env::var_os("TMPDIR").map(PathBuf::from),
    )?;
    let dli_snapshot = DliLaunchConfigSnapshot::create(&resolved.dli_launch_config_bytes)?;
    let dli_snapshot_path = dli_snapshot.path();
    let jvm_arguments = jvm_arguments_with_dli_snapshot(&resolved.config, &dli_snapshot_path)?;
    let (readiness_reader, readiness_writer) = child_authority_readiness_pipe()?;
    let prepared_world = prepare_world_root(&resolved.game_directory, &resolved.world_name)?;
    let world_authority = WorldAuthorityLease::acquire_prepared(prepared_world)?;
    println!(
        "RS_FABRIC_WORLD_AUTHORITY_CLAIMED world_id={} root={}",
        world_authority.world_id(),
        world_authority.world_root().display()
    );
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
        "-agentpath:{}={authority_fd},{readiness_fd},{dli_config_fd},{}",
        startup_inputs.native_agent, resolved.expected_server_properties_digest
    )];
    arguments.extend(jvm_arguments);
    arguments.extend([
        format!("-Duser.dir={}", startup_inputs.universe),
        format!("-Djava.io.tmpdir={}", startup_inputs.temporary_directory),
        format!("-Drsfabric.worldAuthority.fd={authority_fd}"),
        "-cp".into(),
        resolved.config.system_classpath.clone(),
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
        .env("TMPDIR", &startup_inputs.temporary_directory)
        .current_dir(&resolved.game_directory);
    clear_java_launcher_injection_environment(&mut command);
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
    let child_stdout = match child.stdout.take() {
        Some(stdout) => stdout,
        None => {
            let _ = child.kill();
            let status = child.wait();
            return Err(format!(
                "FULL_JAVA child stdout was not captured; child was reaped (status={status:?})"
            ));
        }
    };
    let child_stderr = match child.stderr.take() {
        Some(stderr) => stderr,
        None => {
            let _ = child.kill();
            let status = child.wait();
            return Err(format!(
                "FULL_JAVA child stderr was not captured; child was reaped (status={status:?})"
            ));
        }
    };
    let (log_sender, log_receiver) = mpsc::sync_channel(32);
    let readiness_reader_running = Arc::new(AtomicBool::new(true));
    let stdout_reader =
        match forward_child_output(ChildOutputStream::Stdout, child_stdout, log_sender.clone()) {
            Ok(reader) => reader,
            Err(error) => {
                return Err(kill_and_reap_child_after_reader_setup_failure(
                    &mut child,
                    &readiness_reader_running,
                    log_sender,
                    log_receiver,
                    Vec::new(),
                    "stdout",
                    error,
                ));
            }
        };
    let stderr_reader =
        match forward_child_output(ChildOutputStream::Stderr, child_stderr, log_sender.clone()) {
            Ok(reader) => reader,
            Err(error) => {
                return Err(kill_and_reap_child_after_reader_setup_failure(
                    &mut child,
                    &readiness_reader_running,
                    log_sender,
                    log_receiver,
                    vec![stdout_reader],
                    "stderr",
                    error,
                ));
            }
        };
    let readiness_reader = match forward_child_authority_readiness(
        readiness_reader,
        log_sender.clone(),
        readiness_reader_running.clone(),
    ) {
        Ok(reader) => reader,
        Err(error) => {
            return Err(kill_and_reap_child_after_reader_setup_failure(
                &mut child,
                &readiness_reader_running,
                log_sender,
                log_receiver,
                vec![stdout_reader, stderr_reader],
                "authority-readiness",
                error,
            ));
        }
    };
    drop(log_sender);
    let mut server_ready = false;
    let mut stdout = std::io::stdout().lock();
    let mut stderr = std::io::stderr().lock();
    let mut child_output_framer = FullJavaChildOutputFramer::new();
    let mut readiness = FullJavaReadinessDetector::new_for_launch(
        resolved.expected_server_properties_digest.clone(),
        resolved.server_properties_file_was_present,
    );
    let mut startup_deadline = Some(Instant::now() + FULL_JAVA_STARTUP_TIMEOUT);
    let mut java_requested_stop_deadline: Option<Instant> = None;
    let mut term_grace_deadline: Option<Instant> = None;
    let mut readiness_failure: Option<String> = None;
    let status = loop {
        match log_receiver.recv_timeout(Duration::from_millis(50)) {
            Ok(chunk) => {
                relay_full_java_child_output(
                    chunk,
                    &mut stdout,
                    &mut stderr,
                    &mut readiness,
                    &mut child_output_framer,
                );
                if !readiness.authority_records_valid {
                    let reason =
                        "FULL_JAVA private readiness pipe emitted malformed or out-of-order data";
                    if readiness_failure.is_none() {
                        readiness_failure = Some(reason.to_owned());
                        startup_deadline = None;
                        java_requested_stop_deadline = None;
                        let _ = signal_full_java_child(&mut child, libc::SIGTERM);
                        term_grace_deadline = Some(Instant::now() + FULL_JAVA_TERM_GRACE);
                    }
                }
                if readiness.startup_shutdown_record_seen && readiness_failure.is_none() {
                    readiness_failure = Some(
                        "Minecraft rejected FullJava startup after loading its world properties"
                            .into(),
                    );
                    startup_deadline = None;
                    java_requested_stop_deadline =
                        Some(Instant::now() + FULL_JAVA_GRACEFUL_SHUTDOWN_TIMEOUT);
                }
                if readiness.server_ready_record_seen
                    && !server_ready
                    && readiness_failure.is_none()
                {
                    match verify_properties_before_server_ready(
                        &mut readiness,
                        server_ready,
                        &resolved.game_directory,
                        &resolved.original_server_properties,
                    )
                    .and_then(|()| {
                        let endpoint = readiness.bind_endpoint.ok_or_else(|| {
                            "FULL_JAVA server-ready record did not include an authenticated bind endpoint"
                                .to_owned()
                        })?;
                        verify_full_java_server_listener(
                            child.id(),
                            &resolved.original_server_properties,
                            endpoint,
                        )
                    }) {
                        Ok(()) => {
                            readiness.server_listener_verified = true;
                            report_full_java_server_ready(
                                &mut stdout,
                                &mut stderr,
                                &mut child_output_framer,
                                &readiness,
                                &mut server_ready,
                            );
                            if server_ready {
                                startup_deadline = None;
                            }
                        }
                        Err(error) => {
                            finish_full_java_child_output_lines(
                                &mut child_output_framer,
                                &mut stdout,
                                &mut stderr,
                            );
                            let _ = writeln!(
                                stderr,
                                "RS_FABRIC_FULL_JAVA_READINESS_REJECTED detail={error}"
                            );
                            let _ = stderr.flush();
                            readiness_failure = Some(error);
                            startup_deadline = None;
                            let _ = signal_full_java_child(&mut child, libc::SIGTERM);
                            term_grace_deadline = Some(Instant::now() + FULL_JAVA_TERM_GRACE);
                        }
                    }
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => thread::sleep(Duration::from_millis(50)),
        }
        let now = Instant::now();
        if !server_ready
            && readiness_failure.is_none()
            && startup_deadline.is_some_and(|deadline| now >= deadline)
        {
            readiness_failure = Some(
                "FULL_JAVA child did not provide private readiness before the 900-second deadline"
                    .into(),
            );
            startup_deadline = None;
            let _ = signal_full_java_child(&mut child, libc::SIGTERM);
            term_grace_deadline = Some(now + FULL_JAVA_TERM_GRACE);
        }
        if readiness_failure.is_some()
            && term_grace_deadline.is_none()
            && java_requested_stop_deadline.is_some_and(|deadline| now >= deadline)
        {
            let _ = signal_full_java_child(&mut child, libc::SIGTERM);
            java_requested_stop_deadline = None;
            term_grace_deadline = Some(now + FULL_JAVA_TERM_GRACE);
        }
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {
                if term_grace_deadline.is_some_and(|deadline| now >= deadline) {
                    let _ = child.kill();
                    let status = child.wait().map_err(|error| {
                        format!(
                            "cannot reap FULL_JAVA child after graceful shutdown timeout: {error}"
                        )
                    })?;
                    readiness_reader_running.store(false, Ordering::Release);
                    return Err(format!(
                        "{}; JVM did not exit after SIGTERM and was force-stopped (status={status})",
                        readiness_failure
                            .as_deref()
                            .unwrap_or("FULL_JAVA graceful shutdown timed out")
                    ));
                }
            }
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                readiness_reader_running.store(false, Ordering::Release);
                drop(log_receiver);
                drop(stdout_reader);
                drop(stderr_reader);
                drop(readiness_reader);
                return Err(format!("cannot inspect FULL_JAVA child status: {error}"));
            }
        }
    };

    // A fork+exec descendant may intentionally outlive the JVM and keep the
    // captured stdout/stderr pipe open. Drain a bounded tail after the JVM exits,
    // then detach any blocked readers so descendants cannot retain the world lease.
    let output_drain_deadline = Instant::now() + Duration::from_millis(250);
    while Instant::now() < output_drain_deadline {
        let remaining = output_drain_deadline.saturating_duration_since(Instant::now());
        match log_receiver.recv_timeout(remaining) {
            Ok(chunk) => {
                relay_full_java_child_output(
                    chunk,
                    &mut stdout,
                    &mut stderr,
                    &mut readiness,
                    &mut child_output_framer,
                );
                if !readiness.authority_records_valid {
                    readiness_failure.get_or_insert_with(|| {
                        "FULL_JAVA private readiness pipe emitted malformed or out-of-order data after child exit"
                            .into()
                    });
                }
            }
            Err(mpsc::RecvTimeoutError::Timeout | mpsc::RecvTimeoutError::Disconnected) => break,
        }
        if readiness.startup_shutdown_record_seen && readiness_failure.is_none() {
            readiness_failure = Some(
                "Minecraft rejected FullJava startup after loading its world properties".into(),
            );
        }
        if readiness.server_ready_record_seen && !server_ready && readiness_failure.is_none() {
            if let Err(error) = verify_properties_before_server_ready(
                &mut readiness,
                server_ready,
                &resolved.game_directory,
                &resolved.original_server_properties,
            )
            .and_then(|()| {
                let endpoint = readiness.bind_endpoint.ok_or_else(|| {
                    "FULL_JAVA server-ready record did not include an authenticated bind endpoint"
                        .to_owned()
                })?;
                verify_full_java_server_listener(
                    child.id(),
                    &resolved.original_server_properties,
                    endpoint,
                )
            }) {
                readiness_failure = Some(error);
            } else {
                readiness.server_listener_verified = true;
            }
        }
        report_full_java_server_ready(
            &mut stdout,
            &mut stderr,
            &mut child_output_framer,
            &readiness,
            &mut server_ready,
        );
    }
    finish_full_java_child_output_lines(&mut child_output_framer, &mut stdout, &mut stderr);
    drop(log_receiver);
    readiness_reader_running.store(false, Ordering::Release);
    drop(stdout);
    drop(stderr);
    // Dropping JoinHandle detaches a reader that is still blocked by a descendant
    // holding the inherited pipe. The supervisor process exit closes its read end.
    drop(stdout_reader);
    drop(stderr_reader);
    drop(readiness_reader);
    let child_exit_code = status.code().unwrap_or(1);
    let exit_code = if server_ready && readiness_failure.is_none() {
        child_exit_code
    } else {
        eprintln!(
            "RS_FABRIC_FULL_JAVA_SERVER_NEVER_READY child_exit_code={child_exit_code} private_server_ready_record={} startup_stop_requested={} authority_readiness_records={} authority_readiness_valid={} reason={}",
            readiness.server_ready_record_seen,
            readiness.startup_shutdown_record_seen,
            readiness.authority_records_seen,
            readiness.authority_records_valid,
            readiness_failure.as_deref().unwrap_or("private readiness was not completed")
        );
        if status.success() {
            1
        } else {
            child_exit_code
        }
    };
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
    let mut arguments = arguments;
    arguments.push(format!(
        "-Drsfabric.observer.systemClasspath={}",
        config.system_classpath
    ));
    arguments.push(format!(
        "-Drsfabric.observer.knotClasspath={}",
        config.classpath
    ));
    Ok(arguments)
}

#[cfg(target_os = "linux")]
fn relay_full_java_child_output(
    chunk: ChildOutputChunk,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    readiness: &mut FullJavaReadinessDetector,
    framer: &mut FullJavaChildOutputFramer,
) {
    match chunk.stream {
        ChildOutputStream::Stdout => {
            let _ = stdout.write_all(&framer.frame(chunk.stream, &chunk.bytes));
            let _ = stdout.flush();
        }
        ChildOutputStream::Stderr => {
            let _ = stderr.write_all(&framer.frame(chunk.stream, &chunk.bytes));
            let _ = stderr.flush();
        }
        ChildOutputStream::AuthorityReadiness => {
            finish_full_java_child_output_lines(framer, stdout, stderr);
            for record in readiness.observe_authority_readiness(&chunk.bytes) {
                let _ = writeln!(stdout, "RS_FABRIC_FULL_JAVA_READINESS record={record}");
                let _ = stdout.flush();
            }
        }
    }
}

#[cfg(target_os = "linux")]
fn finish_full_java_child_output_lines(
    framer: &mut FullJavaChildOutputFramer,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
) {
    if let Some(newline) = framer.finish_line(ChildOutputStream::Stdout) {
        let _ = stdout.write_all(newline);
        let _ = stdout.flush();
    }
    if let Some(newline) = framer.finish_line(ChildOutputStream::Stderr) {
        let _ = stderr.write_all(newline);
        let _ = stderr.flush();
    }
}

#[cfg(target_os = "linux")]
fn report_full_java_server_ready(
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    framer: &mut FullJavaChildOutputFramer,
    readiness: &FullJavaReadinessDetector,
    server_ready: &mut bool,
) {
    if !*server_ready && readiness.is_ready() {
        finish_full_java_child_output_lines(framer, stdout, stderr);
        *server_ready = true;
        let _ = writeln!(
            stdout,
            "RS_FABRIC_FULL_JAVA_SERVER_READY source=private-readiness properties=verified"
        );
        let _ = stdout.flush();
    }
}

#[cfg(target_os = "linux")]
fn signal_full_java_child(child: &mut Child, signal: libc::c_int) -> Result<(), String> {
    if child
        .try_wait()
        .map_err(|error| format!("cannot inspect FULL_JAVA child before signal: {error}"))?
        .is_some()
    {
        return Ok(());
    }
    let pid = libc::pid_t::try_from(child.id())
        .map_err(|_| "FULL_JAVA child process id exceeds pid_t range".to_owned())?;
    // SAFETY: the live child id is owned by this supervisor and the signal
    // constant is supplied by the caller from libc.
    if unsafe { libc::kill(pid, signal) } == 0 {
        return Ok(());
    }
    let error = std::io::Error::last_os_error();
    if error.raw_os_error() == Some(libc::ESRCH) {
        return Ok(());
    }
    Err(format!(
        "cannot signal FULL_JAVA child with {signal}: {error}"
    ))
}

#[cfg(target_os = "linux")]
fn forward_child_authority_readiness(
    mut reader: File,
    sender: mpsc::SyncSender<ChildOutputChunk>,
    running: Arc<AtomicBool>,
) -> Result<thread::JoinHandle<()>, std::io::Error> {
    thread::Builder::new()
        .name("rs-fabric-full-java-readiness-reader".into())
        .spawn(move || {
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
fn forward_child_output<R>(
    stream: ChildOutputStream,
    output: R,
    sender: mpsc::SyncSender<ChildOutputChunk>,
) -> Result<thread::JoinHandle<()>, std::io::Error>
where
    R: std::io::Read + Send + 'static,
{
    let thread_name = match stream {
        ChildOutputStream::Stdout => "rs-fabric-full-java-stdout-reader",
        ChildOutputStream::Stderr => "rs-fabric-full-java-stderr-reader",
        ChildOutputStream::AuthorityReadiness => "rs-fabric-full-java-output-reader",
    };
    thread::Builder::new()
        .name(thread_name.into())
        .spawn(move || {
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
fn kill_and_reap_child_after_reader_setup_failure(
    child: &mut Child,
    readiness_reader_running: &AtomicBool,
    log_sender: mpsc::SyncSender<ChildOutputChunk>,
    log_receiver: mpsc::Receiver<ChildOutputChunk>,
    reader_handles: Vec<thread::JoinHandle<()>>,
    stream_name: &str,
    spawn_error: std::io::Error,
) -> String {
    readiness_reader_running.store(false, Ordering::Release);
    drop(log_sender);
    drop(log_receiver);
    let kill_error = child.kill().err();
    let reap_status = child.wait();
    drop(reader_handles);
    match reap_status {
        Ok(status) => format!(
            "cannot start FULL_JAVA {stream_name} reader: {spawn_error}; child was killed and reaped (status={status}, kill_error={kill_error:?})"
        ),
        Err(error) => format!(
            "cannot start FULL_JAVA {stream_name} reader: {spawn_error}; child kill error={kill_error:?}; cannot reap child: {error}"
        ),
    }
}

fn clear_java_launcher_injection_environment(command: &mut Command) {
    // These variables inject options before the validated argument vector or
    // native code before the JVM can authenticate its private readiness pipe.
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
fn verify_properties_before_server_ready(
    readiness: &mut FullJavaReadinessDetector,
    server_ready: bool,
    game_directory: &Path,
    original_properties: &JavaProperties,
) -> Result<(), String> {
    if server_ready || !readiness.server_ready_record_seen || readiness.startup_shutdown_record_seen
    {
        return Ok(());
    }
    readiness.verify_properties_snapshot(game_directory, original_properties)
}

#[cfg(target_os = "linux")]
fn normalize_ip_address(address: IpAddr) -> IpAddr {
    match address {
        IpAddr::V4(_) => address,
        IpAddr::V6(address) => address
            .to_ipv4_mapped()
            .map(IpAddr::V4)
            .unwrap_or(IpAddr::V6(address)),
    }
}

#[cfg(target_os = "linux")]
#[derive(Debug, PartialEq, Eq)]
struct ProcTcpListener {
    inode: u64,
    address: IpAddr,
    port: u16,
}

#[cfg(target_os = "linux")]
fn verify_full_java_server_listener(
    child_pid: u32,
    original_properties: &JavaProperties,
    endpoint: FullJavaBindEndpoint,
) -> Result<(), String> {
    let effective = original_properties
        .minecraft_1_20_1_effective_map()
        .ok_or_else(|| {
            "cannot resolve effective Minecraft 1.20.1 server properties for bind proof".to_owned()
        })?;
    let server_ip = effective.get("server-ip")?.unwrap_or_default();
    let configured_port = effective
        .get("server-port")?
        .unwrap_or_else(|| "25565".to_owned())
        .parse::<u16>()
        .map_err(|error| format!("configured server-port is not a TCP port: {error}"))?;
    let endpoint_address = normalize_ip_address(endpoint.address);
    if endpoint.port == 0 || (configured_port != 0 && endpoint.port != configured_port) {
        return Err(format!(
            "authenticated FULL_JAVA bind endpoint does not match server-port={configured_port}: {}:{}",
            endpoint_address, endpoint.port
        ));
    }
    if server_ip.is_empty() && !endpoint_address.is_unspecified() {
        return Err(format!(
            "authenticated FULL_JAVA bind endpoint is not wildcard for empty server-ip: {}:{}",
            endpoint_address, endpoint.port
        ));
    }
    if let Ok(configured_address) = server_ip.parse::<IpAddr>() {
        if normalize_ip_address(configured_address) != endpoint_address {
            return Err(format!(
                "authenticated FULL_JAVA bind endpoint differs from numeric server-ip {server_ip:?}: {}:{}",
                endpoint_address, endpoint.port
            ));
        }
    }

    let descriptor_directory = PathBuf::from(format!("/proc/{child_pid}/fd"));
    let mut owned_socket_inodes = HashSet::new();
    let descriptors = fs::read_dir(&descriptor_directory).map_err(|error| {
        format!(
            "cannot inspect FULL_JAVA child socket descriptors {}: {error}",
            descriptor_directory.display()
        )
    })?;
    for descriptor in descriptors {
        let descriptor = descriptor.map_err(|error| {
            format!("cannot enumerate FULL_JAVA child socket descriptors: {error}")
        })?;
        let target = match fs::read_link(descriptor.path()) {
            Ok(target) => target,
            // A socket may close while /proc/<pid>/fd is being enumerated.
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
            Err(error) => {
                return Err(format!(
                    "cannot read FULL_JAVA child descriptor {}: {error}",
                    descriptor.path().display()
                ));
            }
        };
        if let Some(inode) = target
            .to_str()
            .and_then(|target| target.strip_prefix("socket:["))
            .and_then(|inode| inode.strip_suffix(']'))
            .and_then(|inode| inode.parse::<u64>().ok())
        {
            owned_socket_inodes.insert(inode);
        }
    }

    let network_directory = PathBuf::from(format!("/proc/{child_pid}/net"));
    let mut listeners = Vec::new();
    let tcp_path = network_directory.join("tcp");
    let tcp_table = fs::read_to_string(&tcp_path).map_err(|error| {
        format!(
            "cannot inspect FULL_JAVA child TCP table {}: {error}",
            tcp_path.display()
        )
    })?;
    listeners.extend(parse_proc_tcp_listeners(&tcp_table, false)?);
    let tcp6_path = network_directory.join("tcp6");
    match fs::read_to_string(&tcp6_path) {
        Ok(tcp6_table) => listeners.extend(parse_proc_tcp_listeners(&tcp6_table, true)?),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(error) => {
            return Err(format!(
                "cannot inspect FULL_JAVA child IPv6 TCP table {}: {error}",
                tcp6_path.display()
            ));
        }
    }

    let matching_listener = listeners.iter().any(|listener| {
        listener.inode == endpoint.socket_inode
            && owned_socket_inodes.contains(&listener.inode)
            && listener.port == endpoint.port
            && listener.address == endpoint_address
    });
    if !matching_listener {
        let child_listeners = listeners
            .iter()
            .filter(|listener| owned_socket_inodes.contains(&listener.inode))
            .collect::<Vec<_>>();
        return Err(format!(
            "FULL_JAVA child did not retain authenticated listening socket inode {} for endpoint {}:{}; child_listeners={child_listeners:?}; child_socket_inodes={owned_socket_inodes:?}",
            endpoint.socket_inode,
            endpoint_address,
            endpoint.port
        ));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn parse_proc_tcp_listeners(contents: &str, ipv6: bool) -> Result<Vec<ProcTcpListener>, String> {
    let mut listeners = Vec::new();
    for (line_number, line) in contents.lines().enumerate().skip(1) {
        let fields = line.split_ascii_whitespace().collect::<Vec<_>>();
        if fields.len() < 10 || fields[3] != "0A" {
            continue;
        }
        let (address, port) = fields[1]
            .split_once(':')
            .ok_or_else(|| format!("malformed Linux TCP socket row at line {}", line_number + 1))?;
        let address = decode_proc_tcp_address(address, ipv6).ok_or_else(|| {
            format!(
                "malformed Linux TCP socket address at line {}",
                line_number + 1
            )
        })?;
        let address = normalize_ip_address(address);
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
            address,
            port,
        });
    }
    Ok(listeners)
}

#[cfg(target_os = "linux")]
fn decode_proc_tcp_address(encoded: &str, ipv6: bool) -> Option<IpAddr> {
    if ipv6 {
        if encoded.len() != 32 {
            return None;
        }
        let mut octets = [0; 16];
        for (index, word) in encoded.as_bytes().chunks_exact(8).enumerate() {
            let word = std::str::from_utf8(word).ok()?;
            let native_word = u32::from_str_radix(word, 16).ok()?;
            octets[index * 4..index * 4 + 4].copy_from_slice(&native_word.to_ne_bytes());
        }
        Some(IpAddr::V6(Ipv6Addr::from(octets)))
    } else {
        if encoded.len() != 8 {
            return None;
        }
        let native_word = u32::from_str_radix(encoded, 16).ok()?;
        Some(IpAddr::V4(Ipv4Addr::from(native_word.to_ne_bytes())))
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
            atomic::{AtomicBool, AtomicU64, Ordering},
            mpsc,
        },
        thread,
        time::Duration,
    };

    #[cfg(unix)]
    use super::java17_executable;
    use super::{
        clear_java_launcher_injection_environment, encode_hex, fingerprint_modpack,
        increment_directory_entry_count, java_major_version, select_startup_mode,
        validate_generated_launch_config, validate_launch_config,
        validate_system_classpath_projection, FabricLaunchConfig, GeneratedLaunchAttestation,
        ModpackFingerprint, StartupMode, FABRIC_SERVER_MAIN, LOOM_SERVER_LAUNCHER,
        PHASE4_RUN_MARKER, PHASE4_RUN_MARKER_CONTENT,
    };

    use sha2::{Digest, Sha256};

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
        decode_proc_tcp_address, finish_full_java_child_output_lines,
        jvm_arguments_with_dli_snapshot, kill_and_reap_child_after_reader_setup_failure,
        normalize_ip_address, parse_proc_tcp_listeners, prepare_full_java_startup_inputs,
        relay_full_java_child_output, sha256_hex, verify_full_java_server_listener,
        verify_properties_before_server_ready, ChildOutputChunk, ChildOutputStream,
        DliLaunchConfigSnapshot, FullJavaBindEndpoint, FullJavaChildOutputFramer,
        FullJavaReadinessDetector, MISSING_SERVER_PROPERTIES_SHA256,
    };

    #[cfg(target_os = "linux")]
    use crate::java_properties::{parse_properties, JavaProperties};

    static NEXT_TEST_DIRECTORY: AtomicU64 = AtomicU64::new(0);

    #[cfg(target_os = "linux")]
    fn encoded_bind_record(address: std::net::IpAddr, port: u16) -> Vec<u8> {
        let mut record = Vec::with_capacity(28);
        record.push(b'B');
        let mut address_bytes = [0_u8; 16];
        match address {
            std::net::IpAddr::V4(address) => {
                record.push(4);
                address_bytes[..4].copy_from_slice(&address.octets());
            }
            std::net::IpAddr::V6(address) => {
                record.push(6);
                address_bytes.copy_from_slice(&address.octets());
            }
        }
        record.extend_from_slice(&port.to_be_bytes());
        record.extend_from_slice(&address_bytes);
        record.extend_from_slice(&1_u64.to_be_bytes());
        record
    }

    #[cfg(target_os = "linux")]
    fn listener_socket_inode(listener: &std::net::TcpListener) -> u64 {
        use std::os::fd::AsRawFd;
        use std::os::unix::fs::MetadataExt;

        fs::metadata(format!("/proc/self/fd/{}", listener.as_raw_fd()))
            .expect("TCP listener descriptor should resolve through procfs")
            .ino()
    }

    #[cfg(target_os = "linux")]
    fn observe_bind_endpoint(
        detector: &mut FullJavaReadinessDetector,
        endpoint: FullJavaBindEndpoint,
    ) {
        assert_eq!(
            detector
                .observe_authority_readiness(&encoded_bind_record(endpoint.address, endpoint.port)),
            vec!["BIND"]
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn bind_readiness_record_rejects_malformed_endpoint_frames() {
        let mut invalid_frames = Vec::new();

        let mut invalid_family = vec![b'B', 5];
        invalid_family.extend_from_slice(&25565_u16.to_be_bytes());
        invalid_family.extend_from_slice(&[0; 16]);
        invalid_family.extend_from_slice(&1_u64.to_be_bytes());
        invalid_frames.push(("unknown address family", invalid_family));

        let mut nonzero_ipv4_padding = vec![b'B', 4];
        nonzero_ipv4_padding.extend_from_slice(&25565_u16.to_be_bytes());
        nonzero_ipv4_padding.extend_from_slice(&[127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0]);
        nonzero_ipv4_padding.extend_from_slice(&1_u64.to_be_bytes());
        invalid_frames.push(("nonzero IPv4 padding", nonzero_ipv4_padding));

        let mut zero_port = vec![b'B', 4, 0, 0];
        zero_port.extend_from_slice(&[0; 16]);
        zero_port.extend_from_slice(&1_u64.to_be_bytes());
        invalid_frames.push(("zero bound port", zero_port));

        let mut zero_inode = vec![b'B', 4];
        zero_inode.extend_from_slice(&25565_u16.to_be_bytes());
        zero_inode.extend_from_slice(&[127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]);
        zero_inode.extend_from_slice(&0_u64.to_be_bytes());
        invalid_frames.push(("zero socket inode", zero_inode));

        for (description, frame) in invalid_frames {
            let mut detector = FullJavaReadinessDetector::new();
            detector.observe_authority_readiness(b"HR");
            let mut properties = vec![b'C'];
            properties.extend_from_slice(&[b'0'; 128]);
            detector.observe_authority_readiness(&properties);
            detector.observe_authority_readiness(&frame);
            assert!(
                !detector.authority_records_valid,
                "{description} was accepted"
            );
            assert!(
                detector.bind_endpoint.is_none(),
                "{description} produced an endpoint"
            );
            assert!(!detector.is_ready(), "{description} satisfied readiness");
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn bind_readiness_record_must_be_complete_unique_and_precede_server_ready() {
        let mut truncated = FullJavaReadinessDetector::new();
        truncated.observe_authority_readiness(b"HR");
        let mut properties = vec![b'C'];
        properties.extend_from_slice(&[b'0'; 128]);
        truncated.observe_authority_readiness(&properties);
        truncated.observe_authority_readiness(b"B\x04\x63\xdd\x7f\x00\x00\x01");
        assert!(truncated.reading_bind_payload);
        assert!(truncated.authority_records_valid);
        assert!(!truncated.is_ready());

        let mut missing = FullJavaReadinessDetector::new();
        missing.observe_authority_readiness(b"HR");
        missing.observe_authority_readiness(&properties);
        missing.observe_authority_readiness(b"D");
        assert!(!missing.authority_records_valid);
        assert!(missing.bind_endpoint.is_none());
        assert!(!missing.is_ready());

        let mut duplicate = FullJavaReadinessDetector::new();
        duplicate.observe_authority_readiness(b"HR");
        duplicate.observe_authority_readiness(&properties);
        observe_bind_endpoint(
            &mut duplicate,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        duplicate
            .observe_authority_readiness(&encoded_bind_record("127.0.0.1".parse().unwrap(), 25565));
        assert!(!duplicate.authority_records_valid);
        assert!(!duplicate.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn forged_log_markers_cannot_satisfy_readiness_without_native_transform_records() {
        let mut detector = FullJavaReadinessDetector::new();
        let mut framer = FullJavaChildOutputFramer::new();
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        for (stream, bytes) in [
            (
                ChildOutputStream::Stdout,
                b"RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=197 loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_identity=verified_knot\nRS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=197 loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_verified=true\n[Server thread/INFO] (Minecraft) Done (0.001s)! For help, type \"help\"\nRS_FABRIC_FULL_JAVA_SERVER_READY source=spoofed-mod-log\n".as_slice(),
            ),
            (
                ChildOutputStream::Stderr,
                b"[03:28:14] [main/INFO] (Minecraft) [STDERR]: RS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=197 loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_verified=true\n".as_slice(),
            ),
        ] {
            relay_full_java_child_output(
                ChildOutputChunk {
                    stream,
                    bytes: bytes.to_vec(),
                },
                &mut stdout,
                &mut stderr,
                &mut detector,
                &mut framer,
            );
        }
        assert!(!detector.is_ready());
        assert!(!detector.server_ready_record_seen);
        assert!(String::from_utf8(stdout).unwrap().contains(
            "[FULL_JAVA child stdout] RS_FABRIC_FULL_JAVA_SERVER_READY source=spoofed-mod-log"
        ));
        assert!(String::from_utf8(stderr)
            .unwrap()
            .contains("[FULL_JAVA child stderr] [03:28:14]"));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn child_output_framing_preserves_line_provenance_across_chunks_and_streams() {
        let mut detector = FullJavaReadinessDetector::new();
        let mut framer = FullJavaChildOutputFramer::new();
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        for (stream, bytes) in [
            (
                ChildOutputStream::Stdout,
                b"RS_FABRIC_FULL_JAVA_".as_slice(),
            ),
            (ChildOutputStream::Stderr, b"stderr starts\n".as_slice()),
            (
                ChildOutputStream::Stdout,
                b"SERVER_READY\nsecond".as_slice(),
            ),
            (ChildOutputStream::Stdout, b" line\n".as_slice()),
        ] {
            relay_full_java_child_output(
                ChildOutputChunk {
                    stream,
                    bytes: bytes.to_vec(),
                },
                &mut stdout,
                &mut stderr,
                &mut detector,
                &mut framer,
            );
        }
        let stdout = String::from_utf8(stdout).unwrap();
        let stderr = String::from_utf8(stderr).unwrap();
        assert_eq!(
            stdout,
            "[FULL_JAVA child stdout] RS_FABRIC_FULL_JAVA_SERVER_READY\n[FULL_JAVA child stdout] second line\n"
        );
        assert_eq!(stderr, "[FULL_JAVA child stderr] stderr starts\n");
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn child_output_carriage_returns_cannot_create_unprefixed_marker_lines() {
        let mut framer = FullJavaChildOutputFramer::new();
        let first = framer.frame(ChildOutputStream::Stdout, b"prefix\rRS_FABRIC_FULL_JAVA_");
        let second = framer.frame(ChildOutputStream::Stdout, b"SERVER_READY\r\nnext\rfinal");
        assert_eq!(
            [first, second].concat(),
            b"[FULL_JAVA child stdout] prefix\r[FULL_JAVA child stdout] RS_FABRIC_FULL_JAVA_SERVER_READY\r\n[FULL_JAVA child stdout] next\r[FULL_JAVA child stdout] final"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn supervisor_records_close_partial_child_lines_from_both_streams() {
        let mut framer = FullJavaChildOutputFramer::new();
        let mut detector = FullJavaReadinessDetector::new();
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        relay_full_java_child_output(
            ChildOutputChunk {
                stream: ChildOutputStream::Stderr,
                bytes: b"unfinished child stderr".to_vec(),
            },
            &mut stdout,
            &mut stderr,
            &mut detector,
            &mut framer,
        );
        finish_full_java_child_output_lines(&mut framer, &mut stdout, &mut stderr);
        stdout.extend_from_slice(
            b"RS_FABRIC_FULL_JAVA_SERVER_READY source=private-readiness properties=verified\n",
        );
        relay_full_java_child_output(
            ChildOutputChunk {
                stream: ChildOutputStream::Stderr,
                bytes: b"RS_FABRIC_FULL_JAVA_SERVER_READY source=private-readiness properties=verified\n"
                    .to_vec(),
            },
            &mut stdout,
            &mut stderr,
            &mut detector,
            &mut framer,
        );
        assert_eq!(
            String::from_utf8(stderr).unwrap(),
            "[FULL_JAVA child stderr] unfinished child stderr\n[FULL_JAVA child stderr] RS_FABRIC_FULL_JAVA_SERVER_READY source=private-readiness properties=verified\n"
        );
        assert_eq!(
            String::from_utf8(stdout).unwrap(),
            "RS_FABRIC_FULL_JAVA_SERVER_READY source=private-readiness properties=verified\n"
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn proc_tcp_listener_parser_decodes_ipv4_ipv6_and_listen_state() {
        fn encode_proc_ipv4(octets: [u8; 4]) -> String {
            format!("{:08X}", u32::from_ne_bytes(octets))
        }
        fn encode_proc_ipv6(octets: [u8; 16]) -> String {
            octets
                .chunks_exact(4)
                .map(|word| {
                    format!(
                        "{:08X}",
                        u32::from_ne_bytes(word.try_into().expect("IPv6 word has four bytes"))
                    )
                })
                .collect()
        }
        let ipv4_table = format!(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n\
             0: {}:63DD 00000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 4242 1\n\
             1: {}:63DE 00000000:0000 01 00000000:00000000 00:00000000 00000000 1000 0 4343 1\n",
            encode_proc_ipv4([127, 0, 0, 1]),
            encode_proc_ipv4([127, 0, 0, 1]),
        );
        assert_eq!(
            parse_proc_tcp_listeners(&ipv4_table, false).unwrap(),
            vec![super::ProcTcpListener {
                inode: 4242,
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
            }]
        );
        let ipv6_table = format!(
            "  sl  local_address                         remote_address                        st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n\
             0: {}:63DD 00000000000000000000000000000000:0000 0A 00000000:00000000 00:00000000 00000000 1000 0 5151 1\n",
            encode_proc_ipv6(std::net::Ipv6Addr::LOCALHOST.octets()),
        );
        assert_eq!(
            parse_proc_tcp_listeners(&ipv6_table, true).unwrap(),
            vec![super::ProcTcpListener {
                inode: 5151,
                address: "::1".parse().unwrap(),
                port: 25565,
            }]
        );
        assert_eq!(
            decode_proc_tcp_address("00000000", false),
            Some("0.0.0.0".parse().unwrap())
        );
        assert_eq!(
            decode_proc_tcp_address("00000000000000000000000000000000", true),
            Some("::".parse().unwrap())
        );
        assert_eq!(
            normalize_ip_address(
                decode_proc_tcp_address(
                    &encode_proc_ipv6(
                        "::ffff:127.0.0.1"
                            .parse::<std::net::Ipv6Addr>()
                            .unwrap()
                            .octets(),
                    ),
                    true,
                )
                .unwrap()
            ),
            "127.0.0.1".parse::<std::net::IpAddr>().unwrap()
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn full_java_listener_proof_matches_owned_socket_address_and_port() {
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let local_address = listener.local_addr().unwrap();
        let endpoint = FullJavaBindEndpoint {
            address: local_address.ip(),
            port: local_address.port(),
            socket_inode: listener_socket_inode(&listener),
        };
        let port = endpoint.port;
        let configured =
            parse_properties(format!("server-ip=127.0.0.1\nserver-port={port}\n").as_bytes())
                .unwrap();
        verify_full_java_server_listener(std::process::id(), &configured, endpoint).unwrap();

        let wrong_port_number = if port == u16::MAX { port - 1 } else { port + 1 };
        let wrong_port = parse_properties(
            format!("server-ip=127.0.0.1\nserver-port={wrong_port_number}\n").as_bytes(),
        )
        .unwrap();
        assert!(
            verify_full_java_server_listener(std::process::id(), &wrong_port, endpoint).is_err()
        );

        let wrong_inode = FullJavaBindEndpoint {
            socket_inode: endpoint.socket_inode.wrapping_add(1),
            ..endpoint
        };
        let error = verify_full_java_server_listener(std::process::id(), &configured, wrong_inode)
            .unwrap_err();
        assert!(error.contains("did not retain authenticated listening socket inode"));

        let ephemeral_port = parse_properties(b"server-ip=127.0.0.1\nserver-port=0\n").unwrap();
        verify_full_java_server_listener(std::process::id(), &ephemeral_port, endpoint).unwrap();

        let wildcard_listener = std::net::TcpListener::bind(("0.0.0.0", 0)).unwrap();
        let wildcard_address = wildcard_listener.local_addr().unwrap();
        let wildcard_endpoint = FullJavaBindEndpoint {
            address: wildcard_address.ip(),
            port: wildcard_address.port(),
            socket_inode: listener_socket_inode(&wildcard_listener),
        };
        let wildcard_port = wildcard_endpoint.port;
        let wildcard =
            parse_properties(format!("server-port={wildcard_port}\n").as_bytes()).unwrap();
        verify_full_java_server_listener(std::process::id(), &wildcard, wildcard_endpoint).unwrap();

        let mapped_listener = std::net::TcpListener::bind(("::ffff:127.0.0.1", 0)).unwrap();
        let mapped_address = mapped_listener.local_addr().unwrap();
        let mapped_endpoint = FullJavaBindEndpoint {
            address: mapped_address.ip(),
            port: mapped_address.port(),
            socket_inode: listener_socket_inode(&mapped_listener),
        };
        let mapped_port = mapped_endpoint.port;
        let ipv4_configuration = parse_properties(
            format!("server-ip=127.0.0.1\nserver-port={mapped_port}\n").as_bytes(),
        )
        .unwrap();
        verify_full_java_server_listener(std::process::id(), &ipv4_configuration, mapped_endpoint)
            .unwrap();
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn full_java_listener_proof_uses_authenticated_hostname_endpoint_without_parent_dns() {
        let listener = std::net::TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let local_address = listener.local_addr().unwrap();
        let endpoint = FullJavaBindEndpoint {
            address: local_address.ip(),
            port: local_address.port(),
            socket_inode: listener_socket_inode(&listener),
        };
        let configured = parse_properties(
            format!(
                "server-ip=phase8-unresolvable.invalid\nserver-port={}\n",
                endpoint.port
            )
            .as_bytes(),
        )
        .unwrap();
        verify_full_java_server_listener(std::process::id(), &configured, endpoint).unwrap();
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn full_java_listener_proof_rejects_child_without_owned_socket() {
        use std::process::{Command, Stdio};

        let mut child = Command::new("sleep")
            .arg("30")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .unwrap();
        let configured = parse_properties(b"server-ip=127.0.0.1\nserver-port=0\n").unwrap();
        let result = verify_full_java_server_listener(
            child.id(),
            &configured,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 1,
                socket_inode: 1,
            },
        );
        child.kill().unwrap();
        child.wait().unwrap();

        let error = result.unwrap_err();
        assert!(error.contains("did not retain authenticated listening socket inode"));
        assert!(error.contains("child_listeners=[]"));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn private_readiness_requires_ordered_properties_and_server_receipts() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let bytes = String::from_utf8(crate::java_properties::MINECRAFT_1_20_1_DEFAULTS.to_vec())
            .unwrap()
            .replace("online-mode=true", "online-mode=false")
            .into_bytes();
        fs::write(game_directory.join("server.properties"), bytes).unwrap();
        let original_properties =
            crate::java_properties::parse_properties(b"online-mode=false\nlevel-name=world\n")
                .unwrap();
        let loaded_digest = crate::java_properties::parse_properties(
            &fs::read(game_directory.join("server.properties")).unwrap(),
        )
        .unwrap()
        .canonical_digest();
        let bytes = fs::read(game_directory.join("server.properties")).unwrap();
        let raw_digest = sha256_hex(&bytes);
        let mut detector = FullJavaReadinessDetector::new_for_launch(loaded_digest.clone(), true);
        assert_eq!(detector.observe_authority_readiness(b"H"), vec!["HOOK"]);
        assert!(!detector.is_ready());
        assert_eq!(detector.observe_authority_readiness(b"R"), vec!["REDIRECT"]);
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(loaded_digest.as_bytes());
        properties_record.extend_from_slice(raw_digest.as_bytes());
        assert!(detector
            .observe_authority_readiness(&properties_record[..17])
            .is_empty());
        assert!(!detector.is_ready());
        assert_eq!(
            detector.observe_authority_readiness(&properties_record[17..]),
            vec!["PROPERTIES"]
        );
        assert!(!detector.is_ready());
        observe_bind_endpoint(
            &mut detector,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["SERVER_READY"]
        );
        assert!(
            detector.server_ready_record_seen,
            "only the authenticated private D receipt marks server readiness"
        );
        assert!(
            !detector.is_ready(),
            "the file snapshot must be checked before ready"
        );
        detector
            .verify_properties_snapshot(&game_directory, &original_properties)
            .unwrap();
        assert!(
            !detector.is_ready(),
            "a private D receipt is not enough without an OS listener"
        );
        detector.server_listener_verified = true;
        assert!(detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn startup_rejection_receipt_is_terminal_and_never_satisfies_readiness() {
        let mut detector = FullJavaReadinessDetector::new();
        assert_eq!(
            detector.observe_authority_readiness(b"HR"),
            vec!["HOOK", "REDIRECT"]
        );
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(&"0".repeat(64).into_bytes());
        properties_record.extend_from_slice(&"1".repeat(64).into_bytes());
        assert_eq!(
            detector.observe_authority_readiness(&properties_record),
            vec!["PROPERTIES"]
        );
        observe_bind_endpoint(
            &mut detector,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        assert_eq!(
            detector.observe_authority_readiness(b"S"),
            vec!["STARTUP_STOP_REQUESTED"]
        );
        assert!(detector.startup_shutdown_record_seen);
        assert!(!detector.server_ready_record_seen);
        assert!(!detector.is_ready());
        assert!(detector.observe_authority_readiness(b"D").is_empty());
        assert!(
            !detector.authority_records_valid,
            "S and D cannot both be accepted"
        );
        assert!(!detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn minecraft_default_materialization_is_allowed_when_effective_settings_match_preflight() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let preflight_properties =
            parse_properties(b"online-mode=false\nlevel-name=world\n").unwrap();
        let expected_digest = preflight_properties
            .minecraft_1_20_1_effective_map()
            .unwrap()
            .canonical_digest();
        let materialized_bytes =
            String::from_utf8(crate::java_properties::MINECRAFT_1_20_1_DEFAULTS.to_vec())
                .unwrap()
                .replace("online-mode=true", "online-mode=false")
                .into_bytes();
        let properties_path = game_directory.join("server.properties");
        fs::write(&properties_path, &materialized_bytes).unwrap();
        let raw_digest = sha256_hex(&materialized_bytes);
        let mut detector = FullJavaReadinessDetector::new_for_launch(expected_digest.clone(), true);
        assert_eq!(
            detector.observe_authority_readiness(b"HR"),
            vec!["HOOK", "REDIRECT"]
        );
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(expected_digest.as_bytes());
        properties_record.extend_from_slice(raw_digest.as_bytes());
        assert_eq!(
            detector.observe_authority_readiness(&properties_record),
            vec!["PROPERTIES"]
        );
        observe_bind_endpoint(
            &mut detector,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["SERVER_READY"]
        );

        detector
            .verify_properties_snapshot(&game_directory, &preflight_properties)
            .unwrap();
        assert!(!detector.is_ready());
        detector.server_listener_verified = true;
        assert!(detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn normal_server_properties_save_after_readiness_does_not_stop_full_java() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let bytes = crate::java_properties::MINECRAFT_1_20_1_DEFAULTS;
        let properties_path = game_directory.join("server.properties");
        fs::write(&properties_path, bytes).unwrap();
        let original_properties = JavaProperties::default();
        let expected_digest = parse_properties(bytes)
            .unwrap()
            .minecraft_1_20_1_effective_map()
            .unwrap()
            .canonical_digest();
        let raw_digest = sha256_hex(bytes);
        let mut detector = FullJavaReadinessDetector::new_for_launch(expected_digest.clone(), true);
        assert_eq!(
            detector.observe_authority_readiness(b"HR"),
            vec!["HOOK", "REDIRECT"]
        );
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(expected_digest.as_bytes());
        properties_record.extend_from_slice(raw_digest.as_bytes());
        assert_eq!(
            detector.observe_authority_readiness(&properties_record),
            vec!["PROPERTIES"]
        );
        observe_bind_endpoint(
            &mut detector,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["SERVER_READY"]
        );
        verify_properties_before_server_ready(
            &mut detector,
            false,
            &game_directory,
            &original_properties,
        )
        .unwrap();
        assert!(!detector.is_ready());
        detector.server_listener_verified = true;
        assert!(detector.is_ready());

        // Minecraft's setUseWhitelist path persists this change through
        // ServerPropertiesLoader.apply after the server is already running.
        let changed_properties = String::from_utf8(bytes.to_vec())
            .unwrap()
            .replace("white-list=false", "white-list=true");
        fs::write(&properties_path, changed_properties).unwrap();
        verify_properties_before_server_ready(
            &mut detector,
            true,
            &game_directory,
            &original_properties,
        )
        .unwrap();
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn properties_change_before_server_ready_never_publishes_supervisor_readiness() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let bytes = crate::java_properties::MINECRAFT_1_20_1_DEFAULTS;
        let properties_path = game_directory.join("server.properties");
        fs::write(&properties_path, bytes).unwrap();
        let original_properties = JavaProperties::default();
        let loaded_digest = parse_properties(bytes)
            .unwrap()
            .minecraft_1_20_1_effective_map()
            .unwrap()
            .canonical_digest();
        let raw_digest = sha256_hex(bytes);
        let mut detector = FullJavaReadinessDetector::new_for_launch(loaded_digest.clone(), true);
        assert_eq!(
            detector.observe_authority_readiness(b"HR"),
            vec!["HOOK", "REDIRECT"]
        );
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(loaded_digest.as_bytes());
        properties_record.extend_from_slice(raw_digest.as_bytes());
        assert_eq!(
            detector.observe_authority_readiness(&properties_record),
            vec!["PROPERTIES"]
        );
        observe_bind_endpoint(
            &mut detector,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        fs::write(
            &properties_path,
            String::from_utf8(bytes.to_vec())
                .unwrap()
                .replace("motd=A Minecraft Server", "motd=changed before D"),
        )
        .unwrap();
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        let mut framer = FullJavaChildOutputFramer::new();
        relay_full_java_child_output(
            ChildOutputChunk {
                stream: ChildOutputStream::AuthorityReadiness,
                bytes: b"D".to_vec(),
            },
            &mut stdout,
            &mut stderr,
            &mut detector,
            &mut framer,
        );
        assert!(detector.server_ready_record_seen);
        assert!(!detector.is_ready());
        let relayed = String::from_utf8(stdout).unwrap();
        assert!(relayed.contains("RS_FABRIC_FULL_JAVA_READINESS record=SERVER_READY"));
        assert!(!relayed.contains("RS_FABRIC_FULL_JAVA_SERVER_READY"));

        assert!(verify_properties_before_server_ready(
            &mut detector,
            false,
            &game_directory,
            &original_properties,
        )
        .is_err());
        assert!(!detector.is_ready());
        assert!(!relayed.contains("RS_FABRIC_FULL_JAVA_SERVER_READY"));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn missing_server_properties_uses_the_same_authenticated_sentinel_across_readiness_layers() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("fresh-game");
        fs::create_dir(&game_directory).unwrap();
        let original_properties = JavaProperties::default();
        let expected_digest = original_properties
            .minecraft_1_20_1_effective_map()
            .unwrap()
            .canonical_digest();
        let mut detector =
            FullJavaReadinessDetector::new_for_launch(expected_digest.clone(), false);
        assert_eq!(
            detector.observe_authority_readiness(b"HR"),
            vec!["HOOK", "REDIRECT"]
        );
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(expected_digest.as_bytes());
        properties_record.extend_from_slice(MISSING_SERVER_PROPERTIES_SHA256.as_bytes());
        assert_eq!(
            detector.observe_authority_readiness(&properties_record),
            vec!["PROPERTIES"]
        );
        observe_bind_endpoint(
            &mut detector,
            FullJavaBindEndpoint {
                address: "127.0.0.1".parse().unwrap(),
                port: 25565,
                socket_inode: 1,
            },
        );
        assert_eq!(
            detector.observe_authority_readiness(b"D"),
            vec!["SERVER_READY"]
        );
        assert!(!detector.is_ready());
        detector
            .verify_properties_snapshot(&game_directory, &original_properties)
            .unwrap();
        assert!(!detector.is_ready());
        detector.server_listener_verified = true;
        assert!(detector.is_ready());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn reader_thread_setup_failure_kills_and_reaps_the_already_started_child() {
        let mut child = std::process::Command::new("/bin/sleep")
            .arg("30")
            .spawn()
            .expect("the Linux sleep utility is available for the child cleanup test");
        let child_pid = child.id();
        let (sender, receiver) = mpsc::sync_channel(1);
        let readiness_reader_running = AtomicBool::new(true);
        let error = kill_and_reap_child_after_reader_setup_failure(
            &mut child,
            &readiness_reader_running,
            sender,
            receiver,
            Vec::new(),
            "stdout",
            std::io::Error::from(std::io::ErrorKind::WouldBlock),
        );
        assert!(error.contains("child was killed and reaped"), "{error}");
        assert!(!Path::new(&format!("/proc/{child_pid}")).exists());
        assert!(!readiness_reader_running.load(Ordering::Acquire));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn java_child_environment_removes_launcher_and_dynamic_loader_injection_variables() {
        let mut command = std::process::Command::new("java");
        command
            .env("JDK_JAVA_OPTIONS", "-Drsfabric.hostile.jdkJavaOptions=true")
            .env(
                "JAVA_TOOL_OPTIONS",
                "-Drsfabric.hostile.javaToolOptions=true",
            )
            .env("_JAVA_OPTIONS", "-Drsfabric.hostile.underscoreOptions=true")
            .env("LD_PRELOAD", "/tmp/hostile.so")
            .env("LD_AUDIT", "/tmp/hostile-audit.so")
            .env("LD_LIBRARY_PATH", "/tmp/hostile-libs");
        clear_java_launcher_injection_environment(&mut command);

        for name in [
            "JDK_JAVA_OPTIONS",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "LD_PRELOAD",
            "LD_AUDIT",
            "LD_LIBRARY_PATH",
        ] {
            assert!(command
                .get_envs()
                .any(|(key, value)| key == std::ffi::OsStr::new(name) && value.is_none()));
        }
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn properties_change_or_invalid_private_record_fails_closed() {
        let directory = TestDirectory::new();
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let original_bytes =
            String::from_utf8(crate::java_properties::MINECRAFT_1_20_1_DEFAULTS.to_vec())
                .unwrap()
                .replace("online-mode=true", "online-mode=false")
                .into_bytes();
        fs::write(game_directory.join("server.properties"), &original_bytes).unwrap();
        let original_properties =
            crate::java_properties::parse_properties(b"online-mode=false\nlevel-name=world\n")
                .unwrap();
        let loaded_digest = crate::java_properties::parse_properties(&original_bytes)
            .unwrap()
            .canonical_digest();
        let raw_digest = sha256_hex(&original_bytes);
        let mut detector = FullJavaReadinessDetector::new();
        let mut properties_record = Vec::with_capacity(129);
        properties_record.push(b'C');
        properties_record.extend_from_slice(loaded_digest.as_bytes());
        properties_record.extend_from_slice(raw_digest.as_bytes());
        assert_eq!(
            detector.observe_authority_readiness(b"HR"),
            vec!["HOOK", "REDIRECT"]
        );
        detector.observe_authority_readiness(&properties_record);
        fs::write(
            game_directory.join("server.properties"),
            String::from_utf8(original_bytes)
                .unwrap()
                .replace("online-mode=false", "online-mode=true"),
        )
        .unwrap();
        assert!(detector
            .verify_properties_snapshot(&game_directory, &original_properties)
            .is_err());
        assert!(detector.observe_authority_readiness(b"X").is_empty());
        assert!(!detector.authority_records_valid);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn invalid_or_out_of_order_native_readiness_records_fail_closed() {
        let mut detector = FullJavaReadinessDetector::new();
        assert!(detector.observe_authority_readiness(b"RH").is_empty());
        assert!(!detector.is_ready());
        assert!(!detector.authority_records_valid);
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
            classpath: std::env::join_paths([
                PathBuf::from("/fixture/dependency.jar"),
                PathBuf::from("/fixture/minecraft-merged-1.20.1.jar"),
                PathBuf::from("/fixture/fabric-loader.jar"),
            ])
            .unwrap()
            .into_string()
            .unwrap(),
            system_classpath: std::env::join_paths([
                PathBuf::from("/fixture/dependency.jar"),
                PathBuf::from("/fixture/fabric-loader.jar"),
            ])
            .unwrap()
            .into_string()
            .unwrap(),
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
            system_classpath_sha256: encode_hex(&Sha256::digest(
                config.system_classpath.as_bytes(),
            )),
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
    fn system_classpath_omits_only_the_attested_loom_minecraft_game_jar() {
        let (_directory, config, _) = launch_fixture();
        validate_system_classpath_projection(&config.classpath, &config.system_classpath).unwrap();

        let full_system_classpath = std::env::join_paths(std::env::split_paths(&config.classpath))
            .unwrap()
            .into_string()
            .unwrap();
        let error = validate_system_classpath_projection(&config.classpath, &full_system_classpath)
            .unwrap_err();
        assert!(error.contains("no Minecraft game jar"));

        let duplicate_game_classpath = std::env::join_paths([
            PathBuf::from("/fixture/dependency.jar"),
            PathBuf::from("/fixture/minecraft-merged-1.20.1.jar"),
            PathBuf::from("/fixture/minecraft-merged-extra.jar"),
            PathBuf::from("/fixture/fabric-loader.jar"),
        ])
        .unwrap()
        .into_string()
        .unwrap();
        let error = validate_system_classpath_projection(
            &duplicate_game_classpath,
            &config.system_classpath,
        )
        .unwrap_err();
        assert!(error.contains("Knot must contain exactly one"));

        let too_short_system_classpath =
            std::env::join_paths([Path::new("/fixture/dependency.jar")])
                .unwrap()
                .into_string()
                .unwrap();
        let error =
            validate_system_classpath_projection(&config.classpath, &too_short_system_classpath)
                .unwrap_err();
        assert!(error.contains("must preserve the generated Knot classpath"));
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
        assert!(arguments.iter().all(|argument| {
            !argument.starts_with("-Drsfabric.phase8.expectedServerProperties")
        }));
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
