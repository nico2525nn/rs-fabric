use super::*;

#[cfg(target_os = "linux")]
use super::child_supervisor::{
    force_stop_and_reap_child, ActiveChildReaders, ChildAuthorityGuard, SupervisorSignalGuard,
    CHILD_GRACEFUL_STOP_TIMEOUT, SUPERVISOR_SHUTDOWN_SIGNALS,
};

#[cfg(target_os = "linux")]
use crate::{
    phase8_lifecycle_evidence::decode_worker_save as decode_phase8_worker_save,
    world_authority::ChildAuthorityHandoff,
};

#[cfg(target_os = "linux")]
use std::{
    fs::File,
    io::{Read, Write},
    os::fd::{AsRawFd, FromRawFd, OwnedFd},
    os::unix::fs::PermissionsExt,
    process::{Child, ExitStatus, Stdio},
    sync::mpsc,
    thread,
    time::{Duration, Instant},
};

#[cfg(target_os = "linux")]
use std::os::unix::net::UnixStream;

#[cfg(target_os = "linux")]
pub(super) struct Phase8HybridWorkerCompletion {
    exit_code: i32,
    requirement_sequence: u64,
}

#[cfg(any(target_os = "linux", test))]
pub(super) const PHASE8_PROMOTION_TEST_MOD_PATH: &str = "rs-fabric-noop-mod.jar";

#[cfg(any(target_os = "linux", test))]
pub(super) const PHASE8_PROMOTION_TEST_MOD_LENGTH: u64 = 38_203;

// This is the reviewed Phase 8 probe artifact, not a general Hybrid admission
// list. Update the pin only when the probe Mod itself changes and is reviewed.
#[cfg(any(target_os = "linux", test))]
pub(super) const PHASE8_PROMOTION_TEST_MOD_SHA256: &str =
    "51dd27adef776dff46c4f599d395c8fea3e4223c8922d5ad1f5fdc4682c417c1";

#[cfg(any(target_os = "linux", test))]
pub(super) const PHASE8_PROMOTION_TEST_PROFILE_SHA256: &str =
    "43631706a81398853ebd7a7e12e640467c6764247979c9e430d09664bffc7861";

#[cfg(any(target_os = "linux", test))]
pub(super) const PHASE8_PROMOTION_TEST_LOADER: &str = "0.19.5";

#[cfg(any(target_os = "linux", test))]
pub(super) const PHASE8_PROMOTION_TEST_FABRIC_API: &str = "0.92.12+1.20.1";

#[cfg(target_os = "linux")]
pub(super) fn child_lifecycle_evidence_pipe() -> Result<(File, OwnedFd), String> {
    let mut descriptors = [-1; 2];
    // SAFETY: pipe2 initializes exactly two descriptors in this array.
    if unsafe { libc::pipe2(descriptors.as_mut_ptr(), libc::O_CLOEXEC) } == -1 {
        return Err(format!(
            "cannot create Phase 8 lifecycle evidence pipe: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: both descriptors are fresh and each is transferred exactly once.
    let reader = unsafe { File::from_raw_fd(descriptors[0]) };
    let writer = unsafe { OwnedFd::from_raw_fd(descriptors[1]) };
    // SAFETY: F_GETFL/F_SETFL only update the reader's status flags.
    let flags = unsafe { libc::fcntl(reader.as_raw_fd(), libc::F_GETFL) };
    if flags == -1
        || unsafe { libc::fcntl(reader.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) } == -1
    {
        return Err(format!(
            "cannot make Phase 8 lifecycle reader non-blocking: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok((reader, writer))
}

/// Revalidates the exact launch profile before an internal Phase 8 worker
/// starts the embedded JVM. The worker is a separate CLI entry point, so it
/// must not rely on the supervisor's earlier profile check or trust inherited
/// digest strings by themselves.
pub(super) fn validate_phase8_promotion_worker_environment() -> Result<(), String> {
    let mut injected = ["JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"]
        .into_iter()
        .filter(|name| std::env::var_os(name).is_some())
        .map(str::to_owned)
        .collect::<Vec<_>>();
    #[cfg(target_os = "linux")]
    injected.extend(
        std::env::vars_os()
            .filter_map(|(name, _)| {
                let name = name.to_string_lossy();
                name.starts_with("LD_").then(|| name.into_owned())
            })
            .collect::<Vec<_>>(),
    );
    if injected.is_empty() {
        Ok(())
    } else {
        injected.sort();
        injected.dedup();
        Err(format!(
            "Phase 8 worker refuses Java or dynamic-loader injection variables: {}",
            injected.join(", ")
        ))
    }
}

/// Authenticates the internal worker's parent using an inherited Unix socket
/// created by the promotion supervisor. Linux records the peer credentials
/// when the socket pair is created, so the worker checks both the kernel PID
/// and the parent's executable/CLI entry point before touching the JVM.
#[cfg(target_os = "linux")]
pub(super) fn authenticate_phase8_promotion_supervisor() -> Result<UnixStream, String> {
    use std::os::fd::{FromRawFd, RawFd};

    let descriptor = std::env::var("RS_FABRIC_PHASE8_SUPERVISOR_CHANNEL_FD")
        .map_err(|_| {
            "Phase 8 worker requires an authenticated supervisor control channel".to_string()
        })?
        .parse::<RawFd>()
        .map_err(|_| "Phase 8 supervisor control channel descriptor is invalid".to_string())?;
    if descriptor < 3 {
        return Err("Phase 8 supervisor control channel descriptor must be above stderr".into());
    }
    // SAFETY: F_DUPFD_CLOEXEC validates the inherited socket and creates a
    // fresh descriptor owned by the UnixStream below.
    let duplicate = unsafe { libc::fcntl(descriptor, libc::F_DUPFD_CLOEXEC, 3) };
    if duplicate == -1 {
        return Err(format!(
            "cannot duplicate Phase 8 supervisor control channel: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: `duplicate` is a fresh descriptor returned by fcntl and is
    // transferred into exactly one UnixStream owner.
    let channel = unsafe { UnixStream::from_raw_fd(duplicate) };
    let mut credentials: libc::ucred = unsafe { std::mem::zeroed() };
    let mut credentials_size = std::mem::size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: credentials points to a correctly sized writable ucred, and
    // getsockopt only reads the live inherited Unix socket's peer credentials.
    if unsafe {
        libc::getsockopt(
            channel.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut credentials as *mut libc::ucred).cast(),
            &mut credentials_size,
        )
    } == -1
    {
        return Err(format!(
            "cannot authenticate Phase 8 supervisor control channel: {}",
            std::io::Error::last_os_error()
        ));
    }
    if credentials_size as usize != std::mem::size_of::<libc::ucred>()
        || credentials.pid <= 1
        || credentials.pid != unsafe { libc::getppid() }
        || credentials.uid != unsafe { libc::getuid() }
        || credentials.gid != unsafe { libc::getgid() }
    {
        return Err(format!(
            "Phase 8 supervisor control channel peer credentials do not match the worker parent (peer_pid={}, parent_pid={})",
            credentials.pid,
            unsafe { libc::getppid() }
        ));
    }

    let executable = std::env::current_exe()
        .and_then(|path| path.canonicalize())
        .map_err(|error| format!("cannot resolve Phase 8 worker executable: {error}"))?;
    let parent_executable = PathBuf::from(format!("/proc/{}/exe", credentials.pid))
        .canonicalize()
        .map_err(|error| format!("cannot resolve Phase 8 supervisor executable: {error}"))?;
    if parent_executable != executable {
        return Err(
            "Phase 8 supervisor control channel peer is not this runtime executable".into(),
        );
    }
    let parent_command_line = fs::read(format!("/proc/{}/cmdline", credentials.pid))
        .map_err(|error| format!("cannot inspect Phase 8 supervisor command line: {error}"))?;
    let parent_arguments = parent_command_line
        .split(|byte| *byte == 0)
        .filter(|argument| !argument.is_empty())
        .collect::<Vec<_>>();
    if parent_arguments.len() != 3 || parent_arguments[1] != b"--phase8-promotion-smoke" {
        return Err(
            "Phase 8 worker parent is not running the promotion supervisor entry point".into(),
        );
    }

    Ok(channel)
}

#[cfg(not(target_os = "linux"))]
pub(super) fn authenticate_phase8_promotion_supervisor() -> Result<(), String> {
    Err("Phase 8 promotion workers require Linux supervisor authentication".into())
}

#[cfg(target_os = "linux")]
pub(super) fn validate_phase8_promotion_worker_entry() -> Result<WorldAuthorityLease, String> {
    let descriptor = std::env::var("RS_FABRIC_LAUNCH_CONFIG_FD")
        .map_err(|_| "Phase 8 worker requires its sealed launch config descriptor".to_string())?
        .parse::<libc::c_int>()
        .map_err(|_| "Phase 8 worker launch config descriptor is invalid".to_string())?;
    if descriptor < 3 {
        return Err("Phase 8 worker launch config descriptor must be above stderr".into());
    }
    let config_path = std::env::var("RS_FABRIC_EMBEDDED_RUNTIME_CONFIG")
        .map_err(|_| "Phase 8 worker requires an inherited sealed launch config".to_string())?;
    let expected_descriptor_path = format!("/proc/self/fd/{descriptor}");
    if config_path != expected_descriptor_path {
        return Err(
            "Phase 8 worker launch config path does not name its inherited descriptor".into(),
        );
    }
    let config_bytes = read_sealed_regular_descriptor(
        descriptor,
        MAX_LAUNCH_CONFIG_BYTES,
        "Phase 8 worker launch config",
    )?;
    let descriptor_config: FabricLaunchConfig = serde_json::from_slice(&config_bytes)
        .map_err(|error| format!("invalid Phase 8 worker launch config: {error}"))?;
    validate_launch_config(&descriptor_config)?;
    if !descriptor_config.working_directory.is_dir() {
        return Err("Phase 8 worker requires an existing generated Fabric build directory".into());
    }
    let generated_config_path = expected_build_directory(&descriptor_config.working_directory)?
        .join("phase4/embedded-runtime.json")
        .canonicalize()
        .map_err(|error| {
            format!("cannot resolve generated Phase 8 worker launch config: {error}")
        })?;
    let generated_config_bytes = read_regular_file(
        &generated_config_path,
        MAX_LAUNCH_CONFIG_BYTES,
        "generated Phase 8 worker launch config",
    )?;
    if generated_config_bytes != config_bytes {
        return Err(
            "Phase 8 worker launch config descriptor differs from the generated launch config"
                .into(),
        );
    }

    let resolved = resolve_launch(&generated_config_path)?;
    let fingerprint = resolved
        .fingerprint
        .as_ref()
        .ok_or_else(|| "Phase 8 worker requires a complete Modpack fingerprint".to_string())?;
    validate_phase8_promotion_test_profile(&resolved.config, fingerprint)?;
    let inherited_profile = std::env::var("RS_FABRIC_PHASE8_PROMOTION_PROFILE_SHA256")
        .map_err(|_| "Phase 8 worker requires its pinned profile digest".to_string())?;
    if inherited_profile != fingerprint.digest {
        return Err(
            "Phase 8 worker profile digest does not match the exact generated test profile".into(),
        );
    }
    let expected_launch_identity = resolved_launch_identity_sha256(&resolved)?;
    let inherited_launch_identity = std::env::var("RS_FABRIC_PHASE8_LAUNCH_IDENTITY_SHA256")
        .map_err(|_| "Phase 8 worker requires its pinned launch identity".to_string())?;
    if inherited_launch_identity != expected_launch_identity {
        return Err(
            "Phase 8 worker launch identity does not match the resolved runtime inputs".into(),
        );
    }
    verify_phase8_promotion_profile_snapshot(&resolved, &fingerprint.digest)?;

    let dli_descriptor = inherited_snapshot_descriptor("RS_FABRIC_DLI_CONFIG_FD")?;
    if read_sealed_regular_descriptor(
        dli_descriptor,
        MAX_LAUNCH_CONFIG_BYTES,
        "Phase 8 worker Loom config",
    )? != resolved.dli_launch_config_bytes
    {
        return Err(
            "Phase 8 worker Loom config descriptor differs from its generated attestation".into(),
        );
    }
    let properties_descriptor = inherited_snapshot_descriptor("RS_FABRIC_SERVER_PROPERTIES_FD")?;
    if read_sealed_regular_descriptor(
        properties_descriptor,
        MAX_PROPERTIES_BYTES,
        "Phase 8 worker server.properties",
    )? != resolved.authorized_server_properties_input
    {
        return Err(
            "Phase 8 worker server.properties descriptor differs from its resolved launch input"
                .into(),
        );
    }
    let expected_properties_digest = encode_hex(&Sha256::digest(
        &resolved.authorized_server_properties_input,
    ));
    if std::env::var("RS_FABRIC_READINESS_RAW_PROPERTIES_SHA256").as_deref()
        != Ok(expected_properties_digest.as_str())
    {
        return Err(
            "Phase 8 worker server.properties digest does not match its resolved launch input"
                .into(),
        );
    }

    let classpath_descriptor = inherited_snapshot_descriptor("RS_FABRIC_LAUNCH_CLASSPATH_FD")?;
    let snapshot_lock_descriptor =
        inherited_snapshot_descriptor("RS_FABRIC_LAUNCH_SNAPSHOT_LOCK_FD")?;
    let classpath_bytes = read_sealed_regular_descriptor(
        classpath_descriptor,
        MAX_LAUNCH_CONFIG_BYTES,
        "Phase 8 worker launch classpath",
    )?;
    let snapshot_classpath = String::from_utf8(classpath_bytes)
        .map_err(|_| "Phase 8 worker launch classpath is not valid UTF-8".to_string())?;
    let source_entries =
        std::env::split_paths(std::ffi::OsStr::new(&resolved.config.classpath)).collect::<Vec<_>>();
    let snapshot_entries =
        std::env::split_paths(std::ffi::OsStr::new(&snapshot_classpath)).collect::<Vec<_>>();
    let expected_classpath_digest = std::env::var("RS_FABRIC_LAUNCH_CLASSPATH_SHA256")
        .map_err(|_| "Phase 8 worker requires its pinned launch classpath digest".to_string())?;
    if expected_classpath_digest != resolved.classpath_content_sha256
        || classpath_content_sha256_for_entries(&source_entries, &snapshot_entries)?
            != expected_classpath_digest
    {
        return Err(
            "Phase 8 worker launch classpath snapshot differs from its resolved content attestation"
                .into(),
        );
    }
    let snapshot_root = std::env::var_os("RS_FABRIC_LAUNCH_SNAPSHOT_ROOT")
        .map(PathBuf::from)
        .ok_or_else(|| "Phase 8 worker requires its persistent launch snapshot root".to_string())?
        .canonicalize()
        .map_err(|error| format!("cannot resolve Phase 8 worker launch snapshot root: {error}"))?;
    if snapshot_root.starts_with("/tmp") || snapshot_root.starts_with("/var/tmp") {
        return Err(
            "Phase 8 worker launch artifacts cannot be stored in system temporary storage".into(),
        );
    }
    let lock_path = PathBuf::from(format!("/proc/self/fd/{snapshot_lock_descriptor}"))
        .canonicalize()
        .map_err(|error| format!("cannot resolve Phase 8 worker launch snapshot lock: {error}"))?;
    if lock_path != snapshot_root.join(".lifetime-lock") {
        return Err(
            "Phase 8 worker launch snapshot lifetime descriptor belongs to another snapshot".into(),
        );
    }
    let root_metadata = fs::symlink_metadata(&snapshot_root)
        .map_err(|error| format!("cannot inspect Phase 8 worker launch snapshot root: {error}"))?;
    if !root_metadata.is_dir() || root_metadata.permissions().mode() & 0o222 != 0 {
        return Err("Phase 8 worker launch snapshot root is not a read-only directory".into());
    }
    if snapshot_entries.is_empty()
        || snapshot_entries.iter().any(|entry| {
            !entry.is_absolute()
                || entry.canonicalize().ok().as_ref() != Some(entry)
                || !entry.starts_with(&snapshot_root)
        })
    {
        return Err(
            "Phase 8 worker classpath contains an entry outside its pinned launch snapshot".into(),
        );
    }

    let inherited_native_agent = std::env::var_os("RS_FABRIC_WORLD_AUTHORITY_AGENT")
        .map(PathBuf::from)
        .ok_or_else(|| "Phase 8 worker requires its attested world authority agent".to_string())?
        .canonicalize()
        .map_err(|error| format!("cannot resolve Phase 8 worker world authority agent: {error}"))?;
    let expected_native_snapshot = snapshot_root.join("agents/librs-fabric-world-authority.so");
    if inherited_native_agent != expected_native_snapshot {
        return Err(
            "Phase 8 worker world authority agent is outside its pinned launch snapshot".into(),
        );
    }
    let inherited_native_agent_digest = launch_agent_sha256(
        &inherited_native_agent,
        "Phase 8 worker world authority agent",
    )?;
    if Some(inherited_native_agent_digest) != resolved.world_authority_native_agent_sha256 {
        return Err(
            "Phase 8 worker world authority agent content differs from its generated attestation"
                .into(),
        );
    }
    let expected_observer_digest = resolved.observer_agent_sha256.as_str();
    let inherited_observer_agent = std::env::var_os("RS_FABRIC_LAUNCH_OBSERVER_AGENT")
        .map(PathBuf::from)
        .ok_or_else(|| "Phase 8 worker requires its pinned observer agent".to_string())?
        .canonicalize()
        .map_err(|error| format!("cannot resolve Phase 8 worker observer agent: {error}"))?;
    if inherited_observer_agent != snapshot_root.join("agents/rs-fabric-frontend-agent.jar")
        || launch_agent_sha256(&inherited_observer_agent, "Phase 8 worker observer agent")?
            != expected_observer_digest
    {
        return Err("Phase 8 worker observer agent differs from its pinned launch snapshot".into());
    }

    let inherited_world_name = std::env::var("RS_FABRIC_RESOLVED_WORLD_NAME")
        .map_err(|_| "Phase 8 worker requires its resolved world name".to_string())?;
    if inherited_world_name != resolved.world_name {
        return Err("Phase 8 worker world name differs from resolved server.properties".into());
    }
    let expected_world_root =
        world_directory_for_level_name(&resolved.game_directory, &resolved.world_name)?;
    let inherited_world_root = std::env::var_os("RS_FABRIC_WORLD_ROOT")
        .map(PathBuf::from)
        .ok_or_else(|| "Phase 8 worker requires its inherited world root".to_string())?;
    if inherited_world_root != expected_world_root {
        return Err("Phase 8 worker world root differs from resolved server.properties".into());
    }
    let world_id_text = std::env::var("RS_FABRIC_WORLD_ID")
        .map_err(|_| "Phase 8 worker requires its inherited world identity".to_string())?;
    let world_id = world_id_text
        .parse::<uuid::Uuid>()
        .map_err(|error| format!("Phase 8 worker world identity is invalid: {error}"))?;
    if world_id.is_nil() || world_id.to_string() != world_id_text {
        return Err("Phase 8 worker world identity must be canonical and non-nil".into());
    }
    let authority_descriptor = inherited_snapshot_descriptor("RS_FABRIC_WORLD_AUTHORITY_FD")?;
    let inherited_authority = WorldAuthorityLease::inherit_from_descriptor(
        authority_descriptor,
        expected_world_root,
        world_id,
    )?;
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_WORKER_PROFILE_VERIFIED fingerprint={} launch_identity={}",
        fingerprint.digest, expected_launch_identity
    );
    Ok(inherited_authority)
}

#[cfg(target_os = "linux")]
pub(super) fn inherited_snapshot_descriptor(name: &str) -> Result<libc::c_int, String> {
    let descriptor = std::env::var(name)
        .map_err(|_| format!("Phase 8 worker requires inherited descriptor {name}"))?
        .parse::<libc::c_int>()
        .map_err(|_| format!("Phase 8 worker descriptor {name} is invalid"))?;
    if descriptor < 3 {
        return Err(format!(
            "Phase 8 worker descriptor {name} must be above stderr"
        ));
    }
    Ok(descriptor)
}

#[cfg(not(target_os = "linux"))]
pub(super) fn validate_phase8_promotion_worker_entry() -> Result<WorldAuthorityLease, String> {
    Err("Phase 8 Hybrid promotion worker requires Linux sealed descriptors".into())
}

#[cfg(target_os = "linux")]
pub(super) fn read_sealed_regular_descriptor(
    descriptor: libc::c_int,
    maximum_bytes: u64,
    description: &str,
) -> Result<Vec<u8>, String> {
    const REQUIRED_SEALS: libc::c_int =
        libc::F_SEAL_WRITE | libc::F_SEAL_GROW | libc::F_SEAL_SHRINK | libc::F_SEAL_SEAL;
    let mut metadata = std::mem::MaybeUninit::<libc::stat>::uninit();
    // SAFETY: fstat writes the metadata for the validated live descriptor.
    if unsafe { libc::fstat(descriptor, metadata.as_mut_ptr()) } == -1 {
        return Err(format!(
            "cannot inspect {description} descriptor: {}",
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: successful fstat initialized the complete metadata structure.
    let metadata = unsafe { metadata.assume_init() };
    if metadata.st_mode & libc::S_IFMT != libc::S_IFREG {
        return Err(format!("{description} descriptor is not a regular file"));
    }
    if metadata.st_size < 0 || metadata.st_size as u64 > maximum_bytes {
        return Err(format!(
            "{description} descriptor exceeds the {maximum_bytes}-byte limit"
        ));
    }
    // SAFETY: F_GET_SEALS inspects immutable memfd seals on this descriptor.
    let seals = unsafe { libc::fcntl(descriptor, libc::F_GET_SEALS) };
    if seals == -1 || seals & REQUIRED_SEALS != REQUIRED_SEALS {
        return Err(format!("{description} descriptor is not immutably sealed"));
    }

    let expected_bytes = metadata.st_size as usize;
    let mut contents = vec![0; expected_bytes];
    let mut read = 0_usize;
    while read < expected_bytes {
        // SAFETY: the destination is writable for the remaining length and
        // pread reads from the descriptor without mutating its shared offset.
        let result = unsafe {
            libc::pread(
                descriptor,
                contents[read..].as_mut_ptr().cast(),
                contents.len() - read,
                read as libc::off_t,
            )
        };
        if result == -1 {
            let error = std::io::Error::last_os_error();
            if error.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(format!("cannot read {description} descriptor: {error}"));
        }
        if result == 0 {
            return Err(format!(
                "{description} descriptor ended before its stated size"
            ));
        }
        read += result as usize;
    }
    Ok(contents)
}

#[cfg(target_os = "linux")]
pub(super) fn verify_unauthenticated_phase8_worker_rejected_under_lease(
    executable: &Path,
    world_authority: &WorldAuthorityLease,
    handoff: &ChildAuthorityHandoff,
    launch_config_fd: i32,
) -> Result<(), String> {
    let mut command = Command::new(executable);
    command
        .arg("--phase8-hybrid-worker")
        .env("RS_FABRIC_PHASE8_PROMOTION_WORKER", "1")
        .env("RS_FABRIC_PHASE4_MODE", "phase8-guard")
        .env(
            "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG",
            format!("/proc/self/fd/{launch_config_fd}"),
        )
        .env("RS_FABRIC_LAUNCH_CONFIG_FD", launch_config_fd.to_string())
        .env(
            "RS_FABRIC_WORLD_AUTHORITY_FD",
            handoff.descriptor_number().to_string(),
        )
        .env("RS_FABRIC_WORLD_ROOT", world_authority.world_root())
        .env("RS_FABRIC_WORLD_ID", world_authority.world_id().to_string())
        .env_remove("RS_FABRIC_PHASE8_SUPERVISOR_CHANNEL_FD")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    clear_java_launcher_injection_environment(&mut command);
    let mut child = world_authority.spawn_child_with_inherited_fds(
        &mut command,
        handoff,
        &[launch_config_fd],
    )?;
    let output = wait_for_child_bounded(&mut child, Duration::from_secs(15))?;
    let diagnostics = format!(
        "{}{}",
        describe_captured_child_output(output.stdout),
        describe_captured_child_output(output.stderr)
    );
    if let Some(reason) = output.forced_stop {
        return Err(format!(
            "{reason}; unauthenticated worker was stopped and reaped with status {} while the world authority remained held: {diagnostics}",
            output.status.map_or_else(|| "unknown".to_string(), |status| status.to_string())
        ));
    }
    let status = output
        .status
        .ok_or_else(|| "unauthenticated worker wait ended without an exit status".to_string())?;
    let forbidden = [
        "RS_FABRIC_PHASE8_PROMOTION_WORKER_PROFILE_VERIFIED",
        "RS_FABRIC_PHASE4_JVM_STARTED",
        "RS_FABRIC_WORLD_AUTHORITY_CLAIMED",
        "Starting minecraft server version 1.20.1",
    ];
    if status.success()
        || !diagnostics.contains("requires an authenticated supervisor control channel")
        || forbidden.iter().any(|marker| diagnostics.contains(marker))
    {
        return Err(format!(
            "unauthenticated second Phase 8 worker was not rejected before JVM/world startup while supervisor lease was held: status={} diagnostics={diagnostics}",
            status
        ));
    }
    println!(
        "RS_FABRIC_PHASE8_UNAUTHENTICATED_SECOND_WORKER_REJECTED world_id={} active_supervisor_lease=true",
        world_authority.world_id()
    );
    Ok(())
}

#[cfg(target_os = "linux")]
struct CapturedChildOutput {
    bytes: Vec<u8>,
    truncated: bool,
}

#[cfg(target_os = "linux")]
struct BoundedChildOutput {
    status: Option<std::process::ExitStatus>,
    forced_stop: Option<String>,
    stdout: CapturedChildOutput,
    stderr: CapturedChildOutput,
}

#[cfg(target_os = "linux")]
fn set_nonblocking_pipe<T: std::os::fd::AsRawFd>(pipe: &T) -> Result<(), String> {
    // SAFETY: fcntl only reads and updates status flags on this open pipe.
    let flags = unsafe { libc::fcntl(pipe.as_raw_fd(), libc::F_GETFL) };
    if flags == -1
        || unsafe { libc::fcntl(pipe.as_raw_fd(), libc::F_SETFL, flags | libc::O_NONBLOCK) } == -1
    {
        return Err(format!(
            "cannot make bounded child output pipe non-blocking: {}",
            std::io::Error::last_os_error()
        ));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
fn drain_bounded_pipe(
    pipe: &mut Option<impl Read>,
    output: &mut CapturedChildOutput,
) -> Result<bool, String> {
    const CAPTURE_BYTES: usize = 65_536;
    let Some(pipe) = pipe.as_mut() else {
        return Ok(true);
    };
    let mut buffer = [0_u8; 8192];
    for _ in 0..8 {
        match pipe.read(&mut buffer) {
            Ok(0) => return Ok(true),
            Ok(length) => {
                let remaining = CAPTURE_BYTES.saturating_sub(output.bytes.len());
                let captured = length.min(remaining);
                output.bytes.extend_from_slice(&buffer[..captured]);
                output.truncated |= captured < length;
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => return Ok(false),
            Err(error) => return Err(format!("cannot drain bounded child output: {error}")),
        }
    }
    Ok(false)
}

#[cfg(target_os = "linux")]
fn wait_for_child_bounded(
    child: &mut Child,
    timeout: Duration,
) -> Result<BoundedChildOutput, String> {
    let mut stdout = child.stdout.take();
    let mut stderr = child.stderr.take();
    if let Some(pipe) = stdout.as_ref() {
        set_nonblocking_pipe(pipe)?;
    }
    if let Some(pipe) = stderr.as_ref() {
        set_nonblocking_pipe(pipe)?;
    }
    let mut captured_stdout = CapturedChildOutput {
        bytes: Vec::new(),
        truncated: false,
    };
    let mut captured_stderr = CapturedChildOutput {
        bytes: Vec::new(),
        truncated: false,
    };
    let deadline = Instant::now() + timeout;
    let mut forced_stop = None;
    let status = loop {
        let _ = drain_bounded_pipe(&mut stdout, &mut captured_stdout)?;
        let _ = drain_bounded_pipe(&mut stderr, &mut captured_stderr)?;
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(10)),
            Ok(None) => {
                forced_stop = Some(
                    "unauthenticated Phase 8 worker exceeded its 15-second rejection deadline"
                        .to_string(),
                );
                break Some(force_stop_and_reap_child(child));
            }
            Err(error) => {
                forced_stop = Some(format!(
                    "cannot inspect unauthenticated worker status: {error}"
                ));
                break Some(force_stop_and_reap_child(child));
            }
        }
    };
    let tail_deadline = Instant::now() + Duration::from_millis(100);
    while Instant::now() < tail_deadline {
        let stdout_done = drain_bounded_pipe(&mut stdout, &mut captured_stdout)?;
        let stderr_done = drain_bounded_pipe(&mut stderr, &mut captured_stderr)?;
        if stdout_done && stderr_done {
            break;
        }
        thread::sleep(Duration::from_millis(5));
    }
    Ok(BoundedChildOutput {
        status,
        forced_stop,
        stdout: captured_stdout,
        stderr: captured_stderr,
    })
}

#[cfg(target_os = "linux")]
fn describe_captured_child_output(output: CapturedChildOutput) -> String {
    let mut text = String::from_utf8_lossy(&output.bytes).into_owned();
    if output.truncated {
        text.push_str("\n[child output truncated at 65536 bytes]");
    }
    text
}

#[cfg(target_os = "linux")]
pub(super) fn run_phase8_promotion_smoke_linux(
    config_path: &Path,
) -> Result<LaunchOutcome, String> {
    let _shutdown_signals = SupervisorSignalGuard::install()?;
    let resolved = resolve_launch(config_path)?;
    if resolved.config.readiness_protocol.version != ReadinessProtocolVersion::AuthenticatedV2 {
        return Err("Phase 8 promotion proof requires authenticated-v2 readiness".into());
    }
    let fingerprint = resolved.fingerprint.as_ref().ok_or_else(|| {
        "Phase 8 promotion proof requires an exact Modpack fingerprint".to_string()
    })?;
    validate_phase8_promotion_test_profile(&resolved.config, fingerprint)?;
    let launch_identity_sha256 = resolved_launch_identity_sha256(&resolved)?;
    let profile_digest = fingerprint.digest.clone();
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
    let player_uuid_value =
        std::env::var("RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID").map_err(|_| {
            "RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID is required for Phase 8 F".to_string()
        })?;
    let player_uuid = player_uuid_value
        .parse::<uuid::Uuid>()
        .map_err(|error| format!("Phase 8 promotion player UUID is invalid: {error}"))?;
    if player_uuid.is_nil() || player_uuid.to_string() != player_uuid_value {
        return Err("Phase 8 promotion player UUID must be canonical and non-nil".into());
    }
    let gate = std::env::var_os("RS_FABRIC_PHASE4_PROTOCOL_GATE")
        .map(PathBuf::from)
        .ok_or_else(|| "Phase 8 promotion requires the live-smoke player setup gate".to_string())?;
    if !gate.is_absolute() || gate.exists() {
        return Err(format!(
            "Phase 8 promotion player setup gate must be an unused absolute path: {}",
            gate.display()
        ));
    }

    let java_executable = java17_executable()?;
    let native_agent = expected_world_authority_native_agent(&resolved.config.working_directory)?;
    let native_agent_sha256 = resolved
        .world_authority_native_agent_sha256
        .as_deref()
        .ok_or_else(|| {
            "generated world authority native agent has no launch attestation".to_string()
        })?;
    let expected_observer_agent = expected_observer_agent(&resolved.config.working_directory)?;
    let artifact_snapshot = LaunchArtifactSnapshot::create(LaunchArtifactInputs {
        classpath: &resolved.config.classpath,
        observer_agent: &expected_observer_agent,
        native_agent: &native_agent,
        expected_classpath_sha256: &resolved.classpath_content_sha256,
        expected_observer_sha256: &resolved.observer_agent_sha256,
        expected_native_sha256: native_agent_sha256,
        pinned_server_jar: None,
        modpack: None,
        expected_fabric_api_version: None,
    })?;
    let startup_inputs = prepare_full_java_startup_inputs(
        &resolved.game_directory,
        artifact_snapshot.native_agent(),
        std::env::var_os("TMPDIR").map(PathBuf::from),
    )?;
    let classpath_snapshot = SealedBytesSnapshot::create(
        artifact_snapshot.classpath().as_bytes(),
        "rs-fabric-launch-classpath",
    )?;
    let prepared_world = prepare_world_root(&resolved.game_directory, &resolved.world_name)?;
    let world_authority = WorldAuthorityLease::acquire_prepared(prepared_world)?;
    let world_id = world_authority.world_id();
    let world_root = world_authority.world_root().to_path_buf();
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_AUTHORITY_HELD world_id={world_id} root={}",
        world_root.display()
    );
    let launch_config_snapshot =
        SealedBytesSnapshot::create(&resolved.launch_config_bytes, "rs-fabric-launch-config")?;
    let dli_config_snapshot =
        SealedBytesSnapshot::create(&resolved.dli_launch_config_bytes, "rs-fabric-dli-config")?;
    let server_properties_snapshot = SealedBytesSnapshot::create(
        &resolved.authorized_server_properties_input,
        "rs-fabric-server-properties",
    )?;
    let classpath_fd = classpath_snapshot.descriptor_number();
    let snapshot_lock_fd = artifact_snapshot.lifetime_lock_descriptor()?;
    let snapshot_root = artifact_snapshot.directory().to_path_buf();
    let handoff = world_authority.prepare_child_handoff()?;
    let authority_fd = handoff.descriptor_number();
    let (readiness_reader, readiness_writer) = child_authority_readiness_pipe()?;
    let (lifecycle_reader, lifecycle_writer) = child_lifecycle_evidence_pipe()?;
    let readiness_fd = readiness_writer.as_raw_fd();
    let lifecycle_fd = lifecycle_writer.as_raw_fd();
    let launch_config_fd = launch_config_snapshot.descriptor_number();
    let dli_config_fd = dli_config_snapshot.descriptor_number();
    let server_properties_fd = server_properties_snapshot.descriptor_number();
    let executable = std::env::current_exe().map_err(|error| {
        format!("cannot resolve the Rust promotion supervisor executable: {error}")
    })?;
    let (supervisor_control, worker_control) = UnixStream::pair()
        .map_err(|error| format!("cannot create Phase 8 supervisor control channel: {error}"))?;
    let supervisor_control_fd = worker_control.as_raw_fd();
    verify_unauthenticated_phase8_worker_rejected_under_lease(
        &executable,
        &world_authority,
        &handoff,
        launch_config_fd,
    )?;
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_PROFILE_FIXED minecraft={} loader={} fabric_api={} fingerprint={} launch_identity={} world_name={} world_id={world_id}",
        resolved.config.minecraft_version,
        resolved.config.fabric_loader_version,
        resolved.config.fabric_api_version,
        profile_digest,
        launch_identity_sha256,
        resolved.world_name,
    );
    let mut command = Command::new(executable);
    command
        .arg("--phase8-hybrid-worker")
        .current_dir(&resolved.game_directory)
        .env(
            "RS_FABRIC_EMBEDDED_RUNTIME_CONFIG",
            format!("/proc/self/fd/{launch_config_fd}"),
        )
        .env("RS_FABRIC_GAME_DIRECTORY", &resolved.game_directory)
        .env("RS_FABRIC_PHASE4_MODE", "phase8-guard")
        .env("RS_FABRIC_PHASE8_PROMOTION_WORKER", "1")
        .env(
            "RS_FABRIC_PHASE8_SUPERVISOR_CHANNEL_FD",
            supervisor_control_fd.to_string(),
        )
        .env("RS_FABRIC_WORLD_AUTHORITY_FD", authority_fd.to_string())
        .env(
            "RS_FABRIC_WORLD_AUTHORITY_READINESS_FD",
            readiness_fd.to_string(),
        )
        .env(
            "RS_FABRIC_PHASE8_LIFECYCLE_EVIDENCE_FD",
            lifecycle_fd.to_string(),
        )
        .env("RS_FABRIC_LAUNCH_CONFIG_FD", launch_config_fd.to_string())
        .env("RS_FABRIC_DLI_CONFIG_FD", dli_config_fd.to_string())
        .env("RS_FABRIC_LAUNCH_CLASSPATH_FD", classpath_fd.to_string())
        .env(
            "RS_FABRIC_LAUNCH_SNAPSHOT_LOCK_FD",
            snapshot_lock_fd.to_string(),
        )
        .env("RS_FABRIC_LAUNCH_SNAPSHOT_ROOT", &snapshot_root)
        .env(
            "RS_FABRIC_LAUNCH_CLASSPATH_SHA256",
            &resolved.classpath_content_sha256,
        )
        .env(
            "RS_FABRIC_LAUNCH_OBSERVER_AGENT",
            artifact_snapshot.observer_agent(),
        )
        .env(
            "RS_FABRIC_LAUNCH_NATIVE_AGENT",
            artifact_snapshot.native_agent(),
        )
        .env(
            "RS_FABRIC_SERVER_PROPERTIES_FD",
            server_properties_fd.to_string(),
        )
        .env(
            "RS_FABRIC_WORLD_AUTHORITY_AGENT",
            &startup_inputs.native_agent,
        )
        .env("RS_FABRIC_WORLD_ROOT", &world_root)
        .env("RS_FABRIC_WORLD_ID", world_id.to_string())
        .env("RS_FABRIC_RESOLVED_WORLD_NAME", &resolved.world_name)
        .env("RS_FABRIC_PHASE8_PROMOTION_TOKEN", &token)
        .env(
            "RS_FABRIC_PHASE8_PROMOTION_PLAYER_UUID",
            player_uuid.to_string(),
        )
        .env("RS_FABRIC_PHASE8_PROMOTION_PROFILE_SHA256", &profile_digest)
        .env(
            "RS_FABRIC_PHASE8_LAUNCH_IDENTITY_SHA256",
            &launch_identity_sha256,
        )
        .env(
            "RS_FABRIC_READINESS_RAW_PROPERTIES_SHA256",
            encode_hex(&resolved.authorized_raw_properties_digest),
        )
        .stdin(Stdio::inherit())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    clear_java_launcher_injection_environment(&mut command);
    command.env("RS_FABRIC_PHASE8_PROMOTION_WORKER", "1");
    command.env("RS_FABRIC_PHASE4_MODE", "phase8-guard");
    verify_phase8_promotion_profile_snapshot(&resolved, &profile_digest)?;
    let worker_world_authority =
        WorldAuthorityLease::inherit_from_descriptor(authority_fd, world_root.clone(), world_id)?;
    let (child, readers) = spawn_child_with_readers(
        readiness_reader,
        worker_world_authority,
        |worker_world_authority| {
            worker_world_authority.spawn_child_with_inherited_fds(
                &mut command,
                &handoff,
                &[
                    readiness_fd,
                    lifecycle_fd,
                    supervisor_control_fd,
                    launch_config_fd,
                    dli_config_fd,
                    server_properties_fd,
                    classpath_fd,
                    snapshot_lock_fd,
                ],
            )
        },
    )?;
    drop(worker_control);
    let _supervisor_control = supervisor_control;
    let worker_pid = child.id();
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_STARTED pid={worker_pid} world_id={world_id} authority_fd={authority_fd}"
    );
    drop(readiness_writer);
    drop(lifecycle_writer);
    drop(handoff);

    let worker_completion = supervise_phase8_hybrid_worker(
        child,
        readers,
        &resolved,
        &world_authority,
        world_id,
        &profile_digest,
        Duration::from_secs(15 * 60),
        CHILD_GRACEFUL_STOP_TIMEOUT,
        Child::try_wait,
    )?;
    let worker_evidence_bytes = read_bounded_lifecycle_pipe(lifecycle_reader)?;
    let worker_evidence = decode_phase8_worker_save(&worker_evidence_bytes)?;
    if worker_evidence.world_id != world_id
        || worker_evidence.profile_sha256 != profile_digest
        || worker_evidence.player_uuid != player_uuid
        || worker_evidence.mod_state != format!("phase8-promotion:{token}")
        || worker_evidence.rust_event_sequence != worker_completion.requirement_sequence
    {
        return Err(format!(
            "Phase 8 worker save evidence did not match the pinned runtime requirement/world/profile: {worker_evidence:?}"
        ));
    }
    verify_phase8_promotion_profile_snapshot(&resolved, &profile_digest)?;
    world_authority.verify_visible_path()?;
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_HYBRID_WORKER_EXITED pid={worker_pid} exit_code={} world_id={world_id} saved_sequence={}",
        worker_completion.exit_code,
        worker_evidence.rust_event_sequence
    );

    let promotion_probe = Phase8PromotionStartupProbe {
        token,
        launch_identity_sha256,
        profile_sha256: profile_digest,
        world_id,
        expected_sequence: worker_evidence.rust_event_sequence,
        player_uuid,
        expected_diamonds: worker_evidence.diamond_count,
    };
    println!(
        "RS_FABRIC_PHASE8_PROMOTION_FULL_JAVA_STARTING world_id={world_id} saved_sequence={}",
        promotion_probe.expected_sequence
    );
    let full_java_handoff = world_authority.prepare_child_handoff()?;
    let full_java_authority = WorldAuthorityLease::inherit_from_descriptor(
        full_java_handoff.descriptor_number(),
        world_root.clone(),
        world_id,
    )?;
    drop(full_java_handoff);
    let outcome = run_full_java_linux_with_authority(
        resolved,
        &java_executable,
        &startup_inputs,
        &artifact_snapshot,
        full_java_authority,
        Some(&promotion_probe),
    )?;
    match outcome {
        LaunchOutcome::FullJava {
            exit_code: 0,
            effective_properties_receipt: _,
        } => {
            world_authority.verify_visible_path()?;
            println!(
                "PHASE8_PROMOTION_OK world_id={world_id} player_uuid={} diamonds={} authority_held_across_worker_and_full_java=true",
                promotion_probe.player_uuid,
                promotion_probe.expected_diamonds
            );
            Ok(outcome)
        }
        LaunchOutcome::FullJava { exit_code, .. } => Err(format!(
            "Phase 8 FullJava restart did not complete the saved-state and player reconnect proof: exit_code={exit_code}"
        )),
    }
}

#[cfg(any(target_os = "linux", test))]
pub(super) fn validate_phase8_promotion_test_profile(
    config: &FabricLaunchConfig,
    fingerprint: &ModpackFingerprint,
) -> Result<(), String> {
    let exact_probe_mod = fingerprint.files.as_slice();
    if config.minecraft_version != TARGET_MINECRAFT_VERSION
        || config.minecraft_version != fingerprint.minecraft_version
        || config.fabric_loader_version != PHASE8_PROMOTION_TEST_LOADER
        || config.fabric_loader_version != fingerprint.fabric_loader_version
        || config.fabric_api_version != PHASE8_PROMOTION_TEST_FABRIC_API
        || config.fabric_api_version != fingerprint.fabric_api_version
        || exact_probe_mod.len() != 1
        || exact_probe_mod[0].relative_path != PHASE8_PROMOTION_TEST_MOD_PATH
        || exact_probe_mod[0].byte_length != PHASE8_PROMOTION_TEST_MOD_LENGTH
        || exact_probe_mod[0].sha256 != PHASE8_PROMOTION_TEST_MOD_SHA256
        || fingerprint.digest != PHASE8_PROMOTION_TEST_PROFILE_SHA256
    {
        return Err(format!(
            "Phase 8 promotion smoke admits only the pinned Phase 8 test profile; unverified Modpacks must use FULL_JAVA (expected mod={} length={} sha256={} profile_sha256={}, got minecraft={} loader={} fabric_api={} files={:?} profile_sha256={})",
            PHASE8_PROMOTION_TEST_MOD_PATH,
            PHASE8_PROMOTION_TEST_MOD_LENGTH,
            PHASE8_PROMOTION_TEST_MOD_SHA256,
            PHASE8_PROMOTION_TEST_PROFILE_SHA256,
            config.minecraft_version,
            config.fabric_loader_version,
            config.fabric_api_version,
            fingerprint.files,
            fingerprint.digest,
        ));
    }
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn verify_phase8_promotion_profile_snapshot(
    resolved: &ResolvedLaunch,
    expected_digest: &str,
) -> Result<(), String> {
    verify_launch_classpath_snapshot(resolved)?;
    verify_launch_agent_snapshots(resolved)?;
    let current = fingerprint_modpack(
        &resolved.game_directory.join("mods"),
        &resolved.config.minecraft_version,
        &resolved.config.fabric_loader_version,
        &resolved.config.fabric_api_version,
    )?;
    if current.digest != expected_digest {
        return Err(
            "Modpack fingerprint changed before Phase 8 FullJava restart; refusing to resume a different profile".into(),
        );
    }
    validate_phase8_promotion_test_profile(&resolved.config, &current)?;
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn verify_launch_classpath_snapshot(resolved: &ResolvedLaunch) -> Result<(), String> {
    let current = classpath_content_sha256(&resolved.config.classpath)?;
    if current != resolved.classpath_content_sha256 {
        return Err(
            "generated Fabric classpath artifact content changed during Phase 8 promotion; refusing to resume a different runtime".into(),
        );
    }
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn verify_launch_agent_snapshots(resolved: &ResolvedLaunch) -> Result<(), String> {
    let observer_agent = expected_observer_agent(&resolved.config.working_directory)?;
    if launch_agent_sha256(&observer_agent, "post-Mixin observer agent")?
        != resolved.observer_agent_sha256
    {
        return Err("generated post-Mixin observer agent changed during Phase 8 promotion".into());
    }
    let native_agent = expected_world_authority_native_agent(&resolved.config.working_directory)?;
    if Some(launch_agent_sha256(
        &native_agent,
        "world authority native agent",
    )?) != resolved.world_authority_native_agent_sha256
    {
        return Err(
            "generated world authority native agent changed during Phase 8 promotion".into(),
        );
    }
    Ok(())
}

#[cfg(target_os = "linux")]
pub(super) fn resolved_launch_identity_sha256(resolved: &ResolvedLaunch) -> Result<String, String> {
    let fingerprint = resolved
        .fingerprint
        .as_ref()
        .ok_or_else(|| "Phase 8 promotion needs a complete Modpack fingerprint".to_string())?;
    let game_directory = resolved.game_directory.to_str().ok_or_else(|| {
        format!(
            "Phase 8 game directory is not valid UTF-8: {}",
            resolved.game_directory.display()
        )
    })?;
    let mut digest = Sha256::new();
    digest.update(b"RS_FABRIC_PHASE8_LAUNCH_IDENTITY_V1\0");
    hash_field(&mut digest, &resolved.launch_config_bytes);
    hash_field(&mut digest, &resolved.dli_launch_config_bytes);
    hash_field(&mut digest, resolved.classpath_content_sha256.as_bytes());
    hash_field(&mut digest, resolved.observer_agent_sha256.as_bytes());
    hash_field(
        &mut digest,
        resolved
            .world_authority_native_agent_sha256
            .as_deref()
            .unwrap_or("unavailable")
            .as_bytes(),
    );
    hash_field(&mut digest, &resolved.authorized_server_properties_input);
    hash_field(&mut digest, fingerprint.digest.as_bytes());
    hash_field(&mut digest, game_directory.as_bytes());
    hash_field(&mut digest, resolved.world_name.as_bytes());
    Ok(encode_hex(&digest.finalize()))
}

#[cfg(target_os = "linux")]
pub(super) fn read_bounded_lifecycle_pipe(mut reader: File) -> Result<Vec<u8>, String> {
    const MAX_LIFECYCLE_BYTES: usize = 1024;
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut evidence = Vec::new();
    let mut buffer = [0_u8; 256];
    loop {
        match reader.read(&mut buffer) {
            Ok(0) => {
                if evidence.is_empty() {
                    return Err("Phase 8 lifecycle evidence pipe closed without a record".into());
                }
                return Ok(evidence);
            }
            Ok(length) => {
                let next_length = evidence
                    .len()
                    .checked_add(length)
                    .ok_or_else(|| "Phase 8 lifecycle evidence length overflow".to_string())?;
                if next_length > MAX_LIFECYCLE_BYTES {
                    return Err(format!(
                        "Phase 8 lifecycle evidence exceeds {MAX_LIFECYCLE_BYTES} bytes"
                    ));
                }
                evidence.extend_from_slice(&buffer[..length]);
            }
            Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                if Instant::now() >= deadline {
                    return Err(
                        "Phase 8 lifecycle evidence pipe did not reach EOF within five seconds"
                            .into(),
                    );
                }
                thread::sleep(Duration::from_millis(10));
            }
            Err(error) => return Err(format!("cannot read Phase 8 lifecycle evidence: {error}")),
        }
    }
}

#[cfg(target_os = "linux")]
pub(super) struct Phase8FullJavaLifecycleMonitor {
    reader: File,
    expected_world_id: uuid::Uuid,
    expected_profile_sha256: String,
    expected_sequence: u64,
    expected_mod_state: String,
    expected_player_uuid: uuid::Uuid,
    expected_diamonds: i32,
    bytes: Vec<u8>,
    complete: bool,
    completed_length: Option<usize>,
    eof: bool,
    proof_deadline: Instant,
}

#[cfg(target_os = "linux")]
impl Phase8FullJavaLifecycleMonitor {
    pub(super) fn new(reader: File, probe: &Phase8PromotionStartupProbe) -> Self {
        Self {
            reader,
            expected_world_id: probe.world_id,
            expected_profile_sha256: probe.profile_sha256.clone(),
            expected_sequence: probe.expected_sequence,
            expected_mod_state: format!("phase8-promotion:{}", probe.token),
            expected_player_uuid: probe.player_uuid,
            expected_diamonds: probe.expected_diamonds,
            bytes: Vec::new(),
            complete: false,
            completed_length: None,
            eof: false,
            proof_deadline: Instant::now() + Duration::from_secs(15 * 60 + 30),
        }
    }

    pub(super) fn is_complete(&self) -> bool {
        self.complete
    }

    pub(super) fn poll(&mut self) -> Result<bool, String> {
        const MAX_LIFECYCLE_BYTES: usize = 1024;
        let mut buffer = [0_u8; 256];
        loop {
            match self.reader.read(&mut buffer) {
                Ok(0) => {
                    self.eof = true;
                    break;
                }
                Ok(length) => {
                    let next_length = self.bytes.len().checked_add(length).ok_or_else(|| {
                        "Phase 8 FullJava lifecycle evidence length overflow".to_string()
                    })?;
                    if next_length > MAX_LIFECYCLE_BYTES {
                        return Err(format!(
                            "Phase 8 FullJava lifecycle evidence exceeds {MAX_LIFECYCLE_BYTES} bytes"
                        ));
                    }
                    self.bytes.extend_from_slice(&buffer[..length]);
                }
                Err(error) if error.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => break,
                Err(error) => {
                    return Err(format!(
                        "cannot read Phase 8 FullJava lifecycle evidence: {error}"
                    ));
                }
            }
        }

        if self
            .completed_length
            .is_some_and(|completed_length| self.bytes.len() > completed_length)
        {
            return Err("Phase 8 FullJava lifecycle evidence has trailing bytes".into());
        }
        if !self.complete && self.bytes.iter().filter(|byte| **byte == b'\n').count() >= 2 {
            self.validate_records(&self.bytes)?;
            self.complete = true;
            self.completed_length = Some(self.bytes.len());
        }
        if self.eof && !self.complete {
            return Err(
                "Phase 8 FullJava lifecycle evidence pipe closed before both restore records arrived"
                    .into(),
            );
        }
        if !self.complete && Instant::now() >= self.proof_deadline {
            return Err(
                "Phase 8 FullJava world/player restore proof did not complete within 15 minutes"
                    .into(),
            );
        }
        Ok(self.complete)
    }

    pub(super) fn finish_after_child_exit(&mut self) -> Result<Vec<u8>, String> {
        let eof_deadline = Instant::now() + Duration::from_secs(5);
        while !self.eof {
            self.poll()?;
            if !self.eof {
                if Instant::now() >= eof_deadline {
                    return Err(
                        "Phase 8 FullJava lifecycle evidence pipe did not reach EOF after Java exited"
                            .into(),
                    );
                }
                thread::sleep(Duration::from_millis(10));
            }
        }
        self.validate_records(&self.bytes)?;
        Ok(std::mem::take(&mut self.bytes))
    }

    fn validate_records(&self, bytes: &[u8]) -> Result<(), String> {
        let evidence = crate::phase8_lifecycle_evidence::decode_full_java(bytes)?;
        if evidence.world.world_id != self.expected_world_id
            || evidence.player.world_id != self.expected_world_id
            || evidence.world.profile_sha256 != self.expected_profile_sha256
            || evidence.player.profile_sha256 != self.expected_profile_sha256
            || evidence.world.rust_event_sequence != self.expected_sequence
            || evidence.world.mod_state != self.expected_mod_state
            || evidence.player.player_uuid != self.expected_player_uuid
            || evidence.player.diamond_count != self.expected_diamonds
        {
            return Err(format!(
                "Phase 8 FullJava lifecycle evidence did not match the saved Hybrid state: {evidence:?}"
            ));
        }
        Ok(())
    }
}

#[cfg(target_os = "linux")]
#[derive(Default)]
pub(super) struct Phase8WorkerMarkers {
    pub(super) pending_stdout: Vec<u8>,
    pub(super) requirement_sequence: Option<u64>,
    pub(super) completion_sequence: Option<u64>,
}

#[cfg(target_os = "linux")]
impl Phase8WorkerMarkers {
    pub(super) fn observe_stdout(&mut self, bytes: &[u8]) -> Result<(), String> {
        const MAX_PARTIAL_LINE_BYTES: usize = 8 * 1024;
        self.pending_stdout.extend_from_slice(bytes);
        while let Some(newline) = self.pending_stdout.iter().position(|byte| *byte == b'\n') {
            let line = self.pending_stdout.drain(..=newline).collect::<Vec<_>>();
            let line = String::from_utf8_lossy(&line);
            if line.starts_with("RS_FABRIC_PHASE8_RUNTIME_REQUIREMENT_LATCHED ") {
                Self::record_sequence(
                    &mut self.requirement_sequence,
                    &line,
                    "runtime requirement latch",
                )?;
            } else if line.starts_with("PHASE8_RUNTIME_GUARD_OK ") {
                Self::record_sequence(
                    &mut self.completion_sequence,
                    &line,
                    "runtime guard completion",
                )?;
            }
        }
        if self.pending_stdout.len() > MAX_PARTIAL_LINE_BYTES {
            return Err("Phase 8 worker emitted an oversized partial stdout line".into());
        }
        Ok(())
    }

    pub(super) fn record_sequence(
        destination: &mut Option<u64>,
        line: &str,
        description: &str,
    ) -> Result<(), String> {
        if destination.is_some() {
            return Err(format!("Phase 8 worker repeated the {description} marker"));
        }
        let mut matches = line
            .split_ascii_whitespace()
            .filter_map(|field| field.strip_prefix("rust_event_dispatches="));
        let value = matches
            .next()
            .ok_or_else(|| format!("Phase 8 worker {description} marker omitted its sequence"))?
            .parse::<u64>()
            .map_err(|_| format!("Phase 8 worker {description} sequence is invalid"))?;
        if value == 0 || matches.next().is_some() {
            return Err(format!("Phase 8 worker {description} sequence is invalid"));
        }
        *destination = Some(value);
        Ok(())
    }
}

#[cfg(target_os = "linux")]
pub(super) fn supervise_phase8_hybrid_worker(
    mut child: ChildAuthorityGuard,
    readers: ActiveChildReaders,
    resolved: &ResolvedLaunch,
    world_authority: &WorldAuthorityLease,
    expected_world_id: uuid::Uuid,
    profile_sha256: &str,
    startup_timeout: Duration,
    graceful_shutdown_timeout: Duration,
    mut try_wait: impl FnMut(&mut Child) -> std::io::Result<Option<ExitStatus>>,
) -> Result<Phase8HybridWorkerCompletion, String> {
    let ActiveChildReaders {
        stdout: stdout_reader,
        stderr: stderr_reader,
        readiness: readiness_reader,
        readiness_running: readiness_reader_running,
    } = readers;

    let mut readiness =
        FullJavaReadinessDetector::authenticated_v2(resolved.authorized_raw_properties_digest);
    let mut server_ready = false;
    let mut markers = Phase8WorkerMarkers::default();
    let mut stdout = std::io::stdout().lock();
    let mut stderr = std::io::stderr().lock();
    let startup_deadline = Instant::now() + startup_timeout;
    let mut shutdown_requested = false;
    let mut shutdown_started = None;
    let mut shutdown_error = None;
    let mut failure = None;
    let status = loop {
        let shutdown_signals = SUPERVISOR_SHUTDOWN_SIGNALS.load(Ordering::SeqCst);
        if shutdown_signals > 0 {
            failure
                .get_or_insert_with(|| "Phase 8 supervisor received a shutdown signal".to_string());
            shutdown_started.get_or_insert_with(Instant::now);
        }
        if shutdown_signals > 1 {
            let repeated_signal = "repeated shutdown signal received; forcing Hybrid worker exit";
            if let Some(failure) = failure.as_mut() {
                failure.push_str("; ");
                failure.push_str(repeated_signal);
            } else {
                failure = Some(format!("Phase 8 supervisor {repeated_signal}"));
            }
            let status = child.force_stop_reap_and_quarantine_authority();
            if let Some(failure) = failure.as_mut() {
                failure.push_str(
                    "; Hybrid worker was force-stopped and its world authority quarantined",
                );
            }
            eprintln!(
                "RS_FABRIC_PHASE8_HYBRID_WORLD_AUTHORITY_QUARANTINED reason=forced_child_termination release=parent_exit"
            );
            break status;
        }
        match child
            .output_receiver()
            .recv_timeout(Duration::from_millis(50))
        {
            Ok(chunk) => {
                if matches!(chunk.stream, ChildOutputStream::Stdout) {
                    if let Err(error) = markers.observe_stdout(&chunk.bytes) {
                        failure.get_or_insert(error);
                    }
                }
                relay_phase8_hybrid_child_output(
                    chunk,
                    &mut stdout,
                    &mut stderr,
                    &mut readiness,
                    &mut server_ready,
                );
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {}
            Err(mpsc::RecvTimeoutError::Disconnected) => thread::sleep(Duration::from_millis(50)),
        }

        if let Some(error) = readiness.authenticated_v2_failure() {
            failure.get_or_insert_with(|| format!("Hybrid worker readiness failed: {error}"));
        }
        if readiness.authenticated_v2_startup_stop_requested() {
            failure.get_or_insert_with(|| {
                "Hybrid worker authenticated-v2 startup requested a stop".into()
            });
        }
        if readiness.authenticated_v2_terminal_ready() && !readiness.bind_verified() {
            let verification = match readiness.bind_receipt() {
                Some(receipt) => resolved
                    .expected_server_bind
                    .as_ref()
                    .ok_or_else(|| {
                        "Hybrid worker has no authorized bind endpoint snapshot".to_string()
                    })
                    .and_then(|expected| {
                        verify_full_java_server_listener(child.id(), expected, receipt)
                    }),
                None => {
                    Err("Hybrid worker readiness omitted its authenticated bind receipt".into())
                }
            };
            match verification {
                Ok(()) => {
                    readiness.mark_bind_verified();
                    mark_phase8_hybrid_server_ready(&readiness, &mut server_ready, &mut stdout);
                }
                Err(error) => {
                    failure.get_or_insert_with(|| {
                        format!("Hybrid worker authenticated bind proof failed: {error}")
                    });
                }
            }
        }
        if Instant::now() >= startup_deadline {
            failure.get_or_insert_with(|| {
                "Phase 8 Hybrid worker exceeded its 15-minute supervisor deadline".into()
            });
        }
        if failure.is_some() && !shutdown_requested {
            shutdown_started.get_or_insert_with(Instant::now);
            match request_phase8_worker_graceful_shutdown(child.child()) {
                Ok(()) => shutdown_requested = true,
                Err(error) => {
                    if shutdown_error.as_deref() != Some(error.as_str()) {
                        eprintln!("RS_FABRIC_PHASE8_HYBRID_GRACEFUL_SHUTDOWN_RETRY error={error}");
                    }
                    shutdown_error = Some(error);
                }
            }
        }

        if shutdown_started
            .is_some_and(|started: Instant| started.elapsed() >= graceful_shutdown_timeout)
        {
            eprintln!(
                "RS_FABRIC_PHASE8_HYBRID_GRACEFUL_SHUTDOWN_TIMEOUT action=force-stop world_authority=held"
            );
            let status = child.force_stop_reap_and_quarantine_authority();
            if let Some(failure) = failure.as_mut() {
                failure.push_str(
                    "; Hybrid worker was force-stopped and its world authority quarantined",
                );
            }
            eprintln!(
                "RS_FABRIC_PHASE8_HYBRID_WORLD_AUTHORITY_QUARANTINED reason=forced_child_termination release=parent_exit"
            );
            break status;
        }

        match try_wait(child.child_mut()) {
            Ok(Some(status)) => {
                child.mark_reaped();
                break status;
            }
            Ok(None) => {}
            Err(error) => {
                failure.get_or_insert_with(|| {
                    format!("cannot inspect Phase 8 Hybrid worker status: {error}")
                });
                shutdown_started.get_or_insert_with(Instant::now);
                if !shutdown_requested {
                    if let Err(shutdown) = request_phase8_worker_graceful_shutdown(child.child()) {
                        if shutdown_error.as_deref() != Some(shutdown.as_str()) {
                            eprintln!(
                                "RS_FABRIC_PHASE8_HYBRID_GRACEFUL_SHUTDOWN_RETRY error={shutdown}"
                            );
                        }
                        shutdown_error = Some(shutdown);
                    } else {
                        shutdown_requested = true;
                    }
                }
            }
        }
    };

    let output_drain_deadline = Instant::now() + Duration::from_millis(250);
    while Instant::now() < output_drain_deadline {
        let remaining = output_drain_deadline.saturating_duration_since(Instant::now());
        match child.output_receiver().recv_timeout(remaining) {
            Ok(chunk) => {
                if matches!(chunk.stream, ChildOutputStream::Stdout) {
                    if let Err(error) = markers.observe_stdout(&chunk.bytes) {
                        failure.get_or_insert(error);
                    }
                }
                relay_phase8_hybrid_child_output(
                    chunk,
                    &mut stdout,
                    &mut stderr,
                    &mut readiness,
                    &mut server_ready,
                );
            }
            Err(mpsc::RecvTimeoutError::Timeout | mpsc::RecvTimeoutError::Disconnected) => break,
        }
    }
    readiness_reader_running.store(false, Ordering::Release);
    drop(stdout);
    drop(stderr);
    drop(stdout_reader);
    drop(stderr_reader);
    drop(readiness_reader);

    if let Some(error) = failure {
        return Err(match shutdown_error {
            Some(shutdown) => format!("{error}; graceful Hybrid worker stop reported: {shutdown}"),
            None => error,
        });
    }
    if !status.success() {
        return Err(format!(
            "Phase 8 Hybrid worker exited unsuccessfully: {status}"
        ));
    }
    if !server_ready || !readiness.is_ready() {
        return Err(format!(
            "Phase 8 Hybrid worker exited without complete authenticated-v2 readiness: {}",
            readiness.diagnostics()
        ));
    }
    world_authority.verify_visible_path()?;
    let requirement_sequence = markers.requirement_sequence.ok_or_else(|| {
        "Phase 8 Hybrid worker did not report the runtime requirement latch".to_string()
    })?;
    if markers.completion_sequence != Some(requirement_sequence) {
        return Err(format!(
            "Phase 8 Hybrid worker guard completion did not match the latched requirement: latched={requirement_sequence}, completed={:?}",
            markers.completion_sequence
        ));
    }
    if requirement_sequence < 41 {
        return Err(format!(
            "Phase 8 runtime requirement sequence was outside the exact probe scope: {requirement_sequence}"
        ));
    }
    if profile_sha256.len() != 64 {
        return Err("Phase 8 worker received an invalid profile fingerprint".into());
    }
    if world_authority.world_id() != expected_world_id {
        return Err("Phase 8 worker supervisor lost its pinned world authority identity".into());
    }
    child.release_authority_after_reap()?;
    Ok(Phase8HybridWorkerCompletion {
        exit_code: status.code().unwrap_or(1),
        requirement_sequence,
    })
}

#[cfg(target_os = "linux")]
fn relay_phase8_hybrid_child_output(
    chunk: ChildOutputChunk,
    stdout: &mut impl Write,
    stderr: &mut impl Write,
    readiness: &mut FullJavaReadinessDetector,
    server_ready: &mut bool,
) {
    match chunk.stream {
        ChildOutputStream::Stdout | ChildOutputStream::Stderr => {
            let _ = stderr.write_all(&chunk.bytes);
            let _ = stderr.flush();
            readiness.observe(chunk.stream, &chunk.bytes);
        }
        ChildOutputStream::AuthorityReadiness => {
            for record in readiness.observe_authority_readiness(&chunk.bytes) {
                let _ = writeln!(
                    stdout,
                    "RS_FABRIC_PHASE8_PROMOTION_HYBRID_AUTHORITY record={record}"
                );
                let _ = stdout.flush();
            }
        }
        ChildOutputStream::AuthorityReadinessEof => readiness.finish_authority_readiness(),
    }
    if readiness.is_ready() && !*server_ready {
        *server_ready = true;
        let _ = writeln!(stdout, "RS_FABRIC_PHASE8_PROMOTION_HYBRID_SERVER_READY");
        let _ = stdout.flush();
    }
}

#[cfg(target_os = "linux")]
fn mark_phase8_hybrid_server_ready(
    readiness: &FullJavaReadinessDetector,
    server_ready: &mut bool,
    stdout: &mut impl Write,
) {
    if readiness.is_ready() && !*server_ready {
        *server_ready = true;
        let _ = writeln!(stdout, "RS_FABRIC_PHASE8_PROMOTION_HYBRID_SERVER_READY");
        let _ = stdout.flush();
    }
}

#[cfg(target_os = "linux")]
pub(super) fn request_phase8_worker_graceful_shutdown(child: &Child) -> Result<(), String> {
    let pid = libc::pid_t::try_from(child.id())
        .map_err(|error| format!("Phase 8 Hybrid worker PID cannot be represented: {error}"))?;
    // SIGINT enters HotSpot's normal shutdown path and saves the embedded server.
    if unsafe { libc::kill(pid, libc::SIGINT) } == -1 {
        let error = std::io::Error::last_os_error();
        if error.raw_os_error() != Some(libc::ESRCH) {
            return Err(format!(
                "cannot request graceful Phase 8 Hybrid worker stop: {error}"
            ));
        }
    }
    Ok(())
}
