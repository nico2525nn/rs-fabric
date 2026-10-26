use super::{
    classpath_content_sha256_for_entries, encode_hex, increment_classpath_entry_count,
    launch_agent_sha256, mod_file_metadata_snapshot, ModFileFingerprint,
    MAX_CLASSPATH_CONTENT_BYTES, MAX_CLASSPATH_DIRECTORY_DEPTH, MAX_CLASSPATH_ENTRIES,
    MAX_CLASSPATH_FILE_BYTES, MAX_CLASSPATH_TREE_ENTRIES, MAX_LAUNCH_AGENT_BYTES,
    MAX_MODPACK_BYTES, MAX_MOD_DIRECTORY_DEPTH, MAX_MOD_DIRECTORY_ENTRIES, MAX_MOD_FILES,
    MAX_MOD_FILE_BYTES,
};
use crate::bounded_io::open_regular_file;
use std::{
    ffi::OsStr,
    fs::{self, File, OpenOptions},
    io::{self, Read, Seek, SeekFrom, Write},
    os::unix::{
        fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt},
        io::AsRawFd,
    },
    path::{Path, PathBuf},
};
use uuid::Uuid;

const SNAPSHOT_DIRECTORY_PREFIX: &str = "rs-fabric-launch-";
const SNAPSHOT_LOCK_NAME: &str = ".lifetime-lock";
const MAX_CACHE_ROOT_ENTRIES: usize = 4096;
const MAX_SNAPSHOT_ENTRIES: usize = MAX_CLASSPATH_TREE_ENTRIES
    + 2 * MAX_CLASSPATH_ENTRIES
    + 8
    + MAX_MOD_DIRECTORY_ENTRIES
    + MAX_MOD_FILES;
const MAX_PINNED_SERVER_JAR_BYTES: u64 = 64 * 1024 * 1024;

pub(super) struct LaunchArtifactInputs<'a> {
    pub(super) classpath: &'a str,
    pub(super) observer_agent: &'a Path,
    pub(super) native_agent: &'a Path,
    pub(super) expected_classpath_sha256: &'a str,
    pub(super) expected_observer_sha256: &'a str,
    pub(super) expected_native_sha256: &'a str,
    pub(super) pinned_server_jar: Option<(&'a Path, &'a str)>,
    pub(super) modpack: Option<(&'a Path, &'a [ModFileFingerprint])>,
    pub(super) expected_fabric_api_version: Option<&'a str>,
}

pub(super) struct LaunchArtifactSnapshot {
    directory: PathBuf,
    classpath: String,
    observer_agent: PathBuf,
    native_agent: PathBuf,
    pinned_server_jar: Option<PathBuf>,
    mods_directory: Option<PathBuf>,
    lifetime_lock: Option<File>,
}

impl LaunchArtifactSnapshot {
    pub(super) fn create(inputs: LaunchArtifactInputs<'_>) -> Result<Self, String> {
        let cache_directory = persistent_user_cache_directory()?;
        Self::create_at(&cache_directory, inputs)
    }

    fn create_at(parent: &Path, inputs: LaunchArtifactInputs<'_>) -> Result<Self, String> {
        let (directory, lifetime_lock) = create_private_directory(parent)?;
        Self::create_at_in_directory(directory, lifetime_lock, inputs)
    }

    fn create_at_in_directory(
        directory: PathBuf,
        lifetime_lock: File,
        inputs: LaunchArtifactInputs<'_>,
    ) -> Result<Self, String> {
        let directory_for_cleanup = directory.clone();
        let result = Self::create_in_directory(directory.clone(), lifetime_lock, inputs);
        match result {
            Ok(snapshot) => match snapshot.seal_read_only() {
                Ok(()) => Ok(snapshot),
                Err(error) => {
                    drop(snapshot);
                    Err(error)
                }
            },
            Err(error) => {
                cleanup_snapshot_directory(&directory_for_cleanup);
                Err(error)
            }
        }
    }

    fn create_in_directory(
        directory: PathBuf,
        lifetime_lock: File,
        inputs: LaunchArtifactInputs<'_>,
    ) -> Result<Self, String> {
        let source_entries =
            std::env::split_paths(OsStr::new(inputs.classpath)).collect::<Vec<_>>();
        if source_entries.is_empty() || source_entries.len() > MAX_CLASSPATH_ENTRIES {
            return Err(format!(
                "classpath has {} entries; expected 1 to {MAX_CLASSPATH_ENTRIES}",
                source_entries.len()
            ));
        }

        let classpath_root = directory.join("classpath");
        fs::create_dir(&classpath_root).map_err(|error| {
            snapshot_io_error(
                format!(
                    "cannot create classpath snapshot directory {}",
                    classpath_root.display()
                ),
                error,
            )
        })?;
        let mut snapshot_entries = Vec::with_capacity(source_entries.len());
        let mut total_bytes = 0_u64;
        let mut tree_entries = 0_usize;

        for (index, source) in source_entries.iter().enumerate() {
            let source_name = source.to_str().ok_or_else(|| {
                format!(
                    "generated classpath entry is not valid UTF-8: {}",
                    source.display()
                )
            })?;
            if source_name.is_empty() || !source.is_absolute() {
                return Err(format!(
                    "generated classpath entries must be nonempty absolute paths: {source_name:?}"
                ));
            }
            let metadata = fs::symlink_metadata(source).map_err(|error| {
                format!(
                    "cannot inspect generated classpath entry {}: {error}",
                    source.display()
                )
            })?;
            if metadata.file_type().is_symlink() {
                return Err(format!(
                    "generated classpath entry must not be a symbolic link: {}",
                    source.display()
                ));
            }

            let entry_snapshot = classpath_root.join(format!("{index:04}"));
            if metadata.is_file() {
                fs::create_dir(&entry_snapshot).map_err(|error| {
                    snapshot_io_error(
                        format!(
                            "cannot create classpath entry snapshot {}",
                            entry_snapshot.display()
                        ),
                        error,
                    )
                })?;
                let name = source.file_name().ok_or_else(|| {
                    format!(
                        "generated classpath file has no filename: {}",
                        source.display()
                    )
                })?;
                let target = entry_snapshot.join(name);
                copy_regular_file(
                    source,
                    &target,
                    MAX_CLASSPATH_FILE_BYTES,
                    &mut total_bytes,
                    MAX_CLASSPATH_CONTENT_BYTES,
                    "generated classpath artifact",
                )?;
                tree_entries = increment_classpath_entry_count(tree_entries, source)?;
                snapshot_entries.push(target);
            } else if metadata.is_dir() {
                fs::create_dir(&entry_snapshot).map_err(|error| {
                    snapshot_io_error(
                        format!(
                            "cannot create classpath entry snapshot {}",
                            entry_snapshot.display()
                        ),
                        error,
                    )
                })?;
                copy_directory_tree(
                    source,
                    &entry_snapshot,
                    0,
                    &mut tree_entries,
                    &mut total_bytes,
                )?;
                snapshot_entries.push(entry_snapshot);
            } else {
                return Err(format!(
                    "generated classpath entry must be a regular file or directory: {}",
                    source.display()
                ));
            }
        }

        let snapshot_digest =
            classpath_content_sha256_for_entries(&source_entries, &snapshot_entries)?;
        if snapshot_digest != inputs.expected_classpath_sha256 {
            return Err(
                "generated Fabric classpath changed while its launch snapshot was created".into(),
            );
        }
        for entry in &snapshot_entries {
            let value = entry.to_str().ok_or_else(|| {
                format!(
                    "snapshot Fabric classpath entry is not valid UTF-8: {}",
                    entry.display()
                )
            })?;
            if value.contains(':') {
                return Err(format!(
                    "snapshot Fabric classpath entry contains the Linux path separator: {value:?}"
                ));
            }
        }
        let classpath = std::env::join_paths(&snapshot_entries)
            .map_err(|error| format!("cannot construct snapshot Fabric classpath: {error}"))?
            .into_string()
            .map_err(|_| "snapshot Fabric classpath is not valid UTF-8".to_string())?;

        let pinned_server_jar = if let Some((source, expected_sha256)) = inputs.pinned_server_jar {
            let game_directory = directory.join("game");
            fs::create_dir(&game_directory).map_err(|error| {
                snapshot_io_error(
                    format!(
                        "cannot create pinned server bundle snapshot {}",
                        game_directory.display()
                    ),
                    error,
                )
            })?;
            let snapshot = game_directory.join("server.jar");
            copy_regular_file(
                source,
                &snapshot,
                MAX_PINNED_SERVER_JAR_BYTES,
                &mut total_bytes,
                MAX_CLASSPATH_CONTENT_BYTES,
                "pinned Mojang Minecraft server bundle",
            )?;
            let digest = launch_agent_sha256(&snapshot, "pinned Mojang Minecraft server bundle")?;
            if digest != expected_sha256 {
                return Err(
                    "Mojang server.jar changed while its immutable launch snapshot was created"
                        .into(),
                );
            }
            Some(snapshot)
        } else {
            None
        };

        let mods_directory = if let Some((source, files)) = inputs.modpack {
            let destination = directory.join("mods");
            fs::create_dir(&destination).map_err(|error| {
                snapshot_io_error(
                    format!(
                        "cannot create verified Modpack snapshot directory {}",
                        destination.display()
                    ),
                    error,
                )
            })?;
            snapshot_modpack(source, &destination, files)?;
            if let Some(expected_version) = inputs.expected_fabric_api_version {
                let snapshot_version =
                    super::fabric_install::discover_fabric_api_version(&destination)?;
                if snapshot_version != expected_version {
                    return Err(format!(
                        "Fabric API metadata changed between installation inspection and the verified Modpack snapshot: inspected {expected_version:?}, snapshot contains {snapshot_version:?}"
                    ));
                }
            }
            Some(destination)
        } else {
            None
        };

        let agent_directory = directory.join("agents");
        fs::create_dir(&agent_directory).map_err(|error| {
            snapshot_io_error(
                format!(
                    "cannot create launch agent snapshot directory {}",
                    agent_directory.display()
                ),
                error,
            )
        })?;
        let observer_snapshot = agent_directory.join("rs-fabric-frontend-agent.jar");
        copy_regular_file(
            inputs.observer_agent,
            &observer_snapshot,
            MAX_LAUNCH_AGENT_BYTES,
            &mut total_bytes,
            u64::MAX,
            "post-Mixin observer agent",
        )?;
        let observer_digest = launch_agent_sha256(&observer_snapshot, "post-Mixin observer agent")?;
        if observer_digest != inputs.expected_observer_sha256 {
            return Err(
                "post-Mixin observer agent changed while its launch snapshot was created".into(),
            );
        }

        let native_snapshot = agent_directory.join("librs-fabric-world-authority.so");
        copy_regular_file(
            inputs.native_agent,
            &native_snapshot,
            MAX_LAUNCH_AGENT_BYTES,
            &mut total_bytes,
            u64::MAX,
            "world authority native agent",
        )?;
        let native_digest = launch_agent_sha256(&native_snapshot, "world authority native agent")?;
        if native_digest != inputs.expected_native_sha256 {
            return Err(
                "world authority native agent changed while its launch snapshot was created".into(),
            );
        }

        for path in [&observer_snapshot, &native_snapshot] {
            let value = path.to_str().ok_or_else(|| {
                format!(
                    "launch agent snapshot path is not valid UTF-8: {}",
                    path.display()
                )
            })?;
            if value.contains('=') || value.contains(':') {
                return Err(format!(
                    "launch agent snapshot path contains a Java option delimiter: {value:?}"
                ));
            }
        }

        Ok(Self {
            directory,
            classpath,
            observer_agent: observer_snapshot,
            native_agent: native_snapshot,
            pinned_server_jar,
            mods_directory,
            lifetime_lock: Some(lifetime_lock),
        })
    }

    fn seal_read_only(&self) -> Result<(), String> {
        let mut directories = collect_directories(&self.directory)?;
        directories.sort_by_key(|path| std::cmp::Reverse(path.components().count()));
        for directory in directories {
            fs::set_permissions(&directory, fs::Permissions::from_mode(0o500)).map_err(
                |error| {
                    format!(
                        "cannot seal launch snapshot directory {} read-only: {error}",
                        directory.display()
                    )
                },
            )?;
            let metadata = fs::symlink_metadata(&directory).map_err(|error| {
                format!(
                    "cannot verify launch snapshot directory permissions {}: {error}",
                    directory.display()
                )
            })?;
            if metadata.permissions().mode() & 0o222 != 0 {
                return Err(format!(
                    "launch snapshot filesystem does not enforce read-only directory permissions: {}",
                    directory.display()
                ));
            }
        }
        fs::set_permissions(&self.directory, fs::Permissions::from_mode(0o500)).map_err(
            |error| {
                format!(
                    "cannot seal launch snapshot root {} read-only: {error}",
                    self.directory.display()
                )
            },
        )?;
        let metadata = fs::symlink_metadata(&self.directory).map_err(|error| {
            format!(
                "cannot verify launch snapshot root permissions {}: {error}",
                self.directory.display()
            )
        })?;
        if metadata.permissions().mode() & 0o222 != 0 {
            return Err(format!(
                "launch snapshot filesystem does not enforce a read-only root: {}",
                self.directory.display()
            ));
        }
        Ok(())
    }

    pub(super) fn classpath(&self) -> &str {
        &self.classpath
    }

    pub(super) fn observer_agent(&self) -> &Path {
        &self.observer_agent
    }

    pub(super) fn native_agent(&self) -> &Path {
        &self.native_agent
    }

    pub(super) fn pinned_server_jar(&self) -> Option<&Path> {
        self.pinned_server_jar.as_deref()
    }

    pub(super) fn mods_directory(&self) -> Option<&Path> {
        self.mods_directory.as_deref()
    }

    pub(super) fn lifetime_lock_descriptor(&self) -> Result<i32, String> {
        self.lifetime_lock
            .as_ref()
            .map(AsRawFd::as_raw_fd)
            .ok_or_else(|| "launch snapshot lifetime lock is unavailable".to_string())
    }

    pub(super) fn directory(&self) -> &Path {
        &self.directory
    }
}

impl Drop for LaunchArtifactSnapshot {
    fn drop(&mut self) {
        self.lifetime_lock.take();
        cleanup_snapshot_directory(&self.directory);
    }
}

fn create_private_directory(parent: &Path) -> Result<(PathBuf, File), String> {
    fs::create_dir_all(parent).map_err(|error| {
        format!(
            "cannot prepare persistent launch snapshot directory {}: {error}",
            parent.display()
        )
    })?;
    let parent = parent.canonicalize().map_err(|error| {
        format!(
            "cannot resolve persistent launch snapshot directory {}: {error}",
            parent.display()
        )
    })?;
    if is_system_temporary_directory(&parent) {
        return Err("launch snapshots are not stored in /tmp or /var/tmp".into());
    }
    verify_private_cache_parent(&parent)?;
    reap_stale_snapshots(&parent)?;
    for _ in 0..8 {
        let directory = parent.join(format!("{SNAPSHOT_DIRECTORY_PREFIX}{}", Uuid::new_v4()));
        let mut builder = fs::DirBuilder::new();
        builder.mode(0o700);
        match builder.create(&directory) {
            Ok(()) => {
                let metadata = fs::symlink_metadata(&directory).map_err(|error| {
                    format!(
                        "cannot verify private launch snapshot directory {}: {error}",
                        directory.display()
                    )
                })?;
                if !metadata.is_dir()
                    || metadata.file_type().is_symlink()
                    || metadata.uid() != unsafe { libc::geteuid() }
                    || metadata.permissions().mode() & 0o077 != 0
                {
                    let _ = fs::remove_dir(&directory);
                    return Err(format!(
                        "launch snapshot filesystem does not enforce private directory permissions: {}",
                        directory.display()
                    ));
                }
                let lock_path = directory.join(SNAPSHOT_LOCK_NAME);
                let lock = OpenOptions::new()
                    .read(true)
                    .write(true)
                    .create_new(true)
                    .mode(0o600)
                    .open(&lock_path)
                    .map_err(|error| {
                        let _ = fs::remove_dir(&directory);
                        format!(
                            "cannot create launch snapshot lifetime lock {}: {error}",
                            lock_path.display()
                        )
                    })?;
                if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == -1 {
                    let error = io::Error::last_os_error();
                    let _ = fs::remove_file(&lock_path);
                    let _ = fs::remove_dir(&directory);
                    return Err(format!(
                        "cannot acquire new launch snapshot lifetime lock {}: {error}",
                        lock_path.display()
                    ));
                }
                if let Err(error) = lock.set_permissions(fs::Permissions::from_mode(0o400)) {
                    drop(lock);
                    let _ = fs::remove_file(&lock_path);
                    let _ = fs::remove_dir(&directory);
                    return Err(format!(
                        "cannot protect launch snapshot lifetime lock {}: {error}",
                        lock_path.display()
                    ));
                }
                let lock_metadata = lock.metadata().map_err(|error| {
                    format!(
                        "cannot verify launch snapshot lifetime lock {}: {error}",
                        lock_path.display()
                    )
                })?;
                if lock_metadata.uid() != unsafe { libc::geteuid() }
                    || lock_metadata.permissions().mode() & 0o222 != 0
                {
                    drop(lock);
                    let _ = fs::remove_file(&lock_path);
                    let _ = fs::remove_dir(&directory);
                    return Err(format!(
                        "launch snapshot filesystem does not enforce read-only lock permissions: {}",
                        lock_path.display()
                    ));
                }
                if let Err(error) = verify_permission_probe(&directory) {
                    drop(lock);
                    cleanup_snapshot_directory(&directory);
                    return Err(format!("{error}"));
                }
                return Ok((directory, lock));
            }
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(error) => {
                return Err(format!(
                    "cannot create private launch snapshot directory {}: {error}",
                    directory.display()
                ));
            }
        }
    }
    Err(format!(
        "cannot allocate a unique launch snapshot directory under {}",
        parent.display()
    ))
}

fn verify_private_cache_parent(parent: &Path) -> Result<(), String> {
    for ancestor in parent.ancestors() {
        let metadata = fs::symlink_metadata(ancestor).map_err(|error| {
            format!(
                "cannot inspect launch snapshot cache parent {}: {error}",
                ancestor.display()
            )
        })?;
        if metadata.file_type().is_symlink() || !metadata.is_dir() {
            return Err(format!(
                "launch snapshot cache parent is not a real directory: {}",
                ancestor.display()
            ));
        }
        if (metadata.uid() != 0 && metadata.uid() != unsafe { libc::geteuid() })
            || metadata.permissions().mode() & 0o022 != 0
        {
            return Err(format!(
                "launch snapshot cache parent is not protected from other users: {}",
                ancestor.display()
            ));
        }
    }
    Ok(())
}

fn verify_permission_probe(root: &Path) -> Result<(), String> {
    let file_path = root.join(".permission-probe-file");
    let directory_path = root.join(".permission-probe-directory");
    let file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&file_path)
        .map_err(|error| {
            format!(
                "cannot create launch snapshot permission probe {}: {error}",
                file_path.display()
            )
        })?;
    file.set_permissions(fs::Permissions::from_mode(0o400))
        .map_err(|error| {
            format!(
                "launch snapshot filesystem cannot set read-only file permissions {}: {error}",
                file_path.display()
            )
        })?;
    let file_metadata = file.metadata().map_err(|error| {
        format!(
            "cannot inspect launch snapshot permission probe {}: {error}",
            file_path.display()
        )
    })?;
    if file_metadata.uid() != unsafe { libc::geteuid() }
        || file_metadata.permissions().mode() & 0o222 != 0
    {
        return Err(format!(
            "launch snapshot filesystem does not enforce read-only file permissions: {}",
            file_path.display()
        ));
    }
    drop(file);
    fs::remove_file(&file_path).map_err(|error| {
        format!(
            "cannot remove launch snapshot permission probe {}: {error}",
            file_path.display()
        )
    })?;

    let mut builder = fs::DirBuilder::new();
    builder.mode(0o700);
    builder.create(&directory_path).map_err(|error| {
        format!(
            "cannot create launch snapshot directory permission probe {}: {error}",
            directory_path.display()
        )
    })?;
    fs::set_permissions(&directory_path, fs::Permissions::from_mode(0o500)).map_err(|error| {
        format!(
            "launch snapshot filesystem cannot set read-only directory permissions {}: {error}",
            directory_path.display()
        )
    })?;
    let directory_metadata = fs::symlink_metadata(&directory_path).map_err(|error| {
        format!(
            "cannot inspect launch snapshot directory permission probe {}: {error}",
            directory_path.display()
        )
    })?;
    if !directory_metadata.is_dir()
        || directory_metadata.file_type().is_symlink()
        || directory_metadata.uid() != unsafe { libc::geteuid() }
        || directory_metadata.permissions().mode() & 0o222 != 0
    {
        let _ = fs::set_permissions(&directory_path, fs::Permissions::from_mode(0o700));
        let _ = fs::remove_dir(&directory_path);
        return Err(format!(
            "launch snapshot filesystem does not enforce read-only directory permissions: {}",
            directory_path.display()
        ));
    }
    fs::set_permissions(&directory_path, fs::Permissions::from_mode(0o700)).map_err(|error| {
        format!(
            "cannot restore launch snapshot permission probe {}: {error}",
            directory_path.display()
        )
    })?;
    fs::remove_dir(&directory_path).map_err(|error| {
        format!(
            "cannot remove launch snapshot permission probe {}: {error}",
            directory_path.display()
        )
    })?;
    Ok(())
}

fn reap_stale_snapshots(parent: &Path) -> Result<(), String> {
    let entries = fs::read_dir(parent).map_err(|error| {
        format!(
            "cannot scan launch snapshot cache {}: {error}",
            parent.display()
        )
    })?;
    for (index, entry) in entries.enumerate() {
        if index >= MAX_CACHE_ROOT_ENTRIES {
            return Err(format!(
                "launch snapshot cache has more than {MAX_CACHE_ROOT_ENTRIES} entries: {}",
                parent.display()
            ));
        }
        let entry = entry.map_err(|error| {
            format!(
                "cannot scan launch snapshot cache {}: {error}",
                parent.display()
            )
        })?;
        if !entry
            .file_name()
            .to_string_lossy()
            .starts_with(SNAPSHOT_DIRECTORY_PREFIX)
        {
            continue;
        }
        reap_stale_snapshot(&entry.path())?;
    }
    Ok(())
}

fn reap_stale_snapshot(path: &Path) -> Result<(), String> {
    let root_metadata = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => {
            return Err(format!(
                "cannot inspect stale launch snapshot {}: {error}",
                path.display()
            ));
        }
    };
    if root_metadata.file_type().is_symlink() || !root_metadata.is_dir() {
        return Ok(());
    }
    if root_metadata.uid() != unsafe { libc::geteuid() }
        || root_metadata.permissions().mode() & 0o077 != 0
    {
        return Ok(());
    }

    let lock_path = path.join(SNAPSHOT_LOCK_NAME);
    let lock_metadata = match fs::symlink_metadata(&lock_path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => {
            return Err(format!(
                "cannot inspect stale launch snapshot lock {}: {error}",
                lock_path.display()
            ));
        }
    };
    if lock_metadata.file_type().is_symlink()
        || !lock_metadata.is_file()
        || lock_metadata.uid() != unsafe { libc::geteuid() }
        || lock_metadata.permissions().mode() & 0o222 != 0
        || lock_metadata.permissions().mode() & 0o077 != 0
    {
        return Ok(());
    }
    let lock = match OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(&lock_path)
    {
        Ok(lock) => lock,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => {
            return Err(format!(
                "cannot open stale launch snapshot lock {}: {error}",
                lock_path.display()
            ));
        }
    };
    let opened_lock_metadata = lock.metadata().map_err(|error| {
        format!(
            "cannot verify stale launch snapshot lock {}: {error}",
            lock_path.display()
        )
    })?;
    if opened_lock_metadata.dev() != lock_metadata.dev()
        || opened_lock_metadata.ino() != lock_metadata.ino()
    {
        return Ok(());
    }
    if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == -1 {
        let error = io::Error::last_os_error();
        if error.raw_os_error() == Some(libc::EWOULDBLOCK) {
            return Ok(());
        }
        return Err(format!(
            "cannot check stale launch snapshot lock {}: {error}",
            lock_path.display()
        ));
    }
    let root_after_lock = match fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(error) => {
            return Err(format!(
                "cannot re-inspect stale launch snapshot {}: {error}",
                path.display()
            ));
        }
    };
    if root_after_lock.file_type().is_symlink()
        || !root_after_lock.is_dir()
        || root_after_lock.dev() != root_metadata.dev()
        || root_after_lock.ino() != root_metadata.ino()
    {
        return Ok(());
    }
    remove_locked_snapshot(path)
}

fn cleanup_snapshot_directory(path: &Path) {
    let result = (|| {
        let root_metadata = match fs::symlink_metadata(path) {
            Ok(metadata) => metadata,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(()),
            Err(error) => return Err(format!("cannot inspect cleanup root: {error}")),
        };
        if root_metadata.file_type().is_symlink() || !root_metadata.is_dir() {
            return Err("cleanup root is not a real directory; refusing to follow it".into());
        }
        let lock_path = path.join(SNAPSHOT_LOCK_NAME);
        let lock = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
            .open(&lock_path)
            .map_err(|error| format!("cannot open cleanup lock: {error}"))?;
        if unsafe { libc::flock(lock.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == -1 {
            let error = io::Error::last_os_error();
            if error.raw_os_error() == Some(libc::EWOULDBLOCK) {
                return Err("child still holds the launch snapshot lifetime lock".into());
            }
            return Err(format!("cannot acquire cleanup lock: {error}"));
        }
        remove_locked_snapshot(path)
    })();
    if let Err(error) = result {
        if !error.contains("No such file or directory")
            && !error.contains("child still holds the launch snapshot lifetime lock")
        {
            eprintln!(
                "RS_FABRIC_LAUNCH_SNAPSHOT_CLEANUP_FAILED path={} error={error}",
                path.display()
            );
        }
    }
}

fn remove_locked_snapshot(path: &Path) -> Result<(), String> {
    let mut directories = collect_directories(path)?;
    directories.sort_by_key(|directory| std::cmp::Reverse(directory.components().count()));
    for directory in directories {
        fs::set_permissions(&directory, fs::Permissions::from_mode(0o700)).map_err(|error| {
            format!(
                "cannot make launch snapshot directory removable {}: {error}",
                directory.display()
            )
        })?;
    }
    fs::remove_dir_all(path)
        .map_err(|error| format!("cannot remove launch snapshot {}: {error}", path.display()))
}

fn is_system_temporary_directory(path: &Path) -> bool {
    [Path::new("/tmp"), Path::new("/var/tmp")]
        .iter()
        .any(|temporary| path.starts_with(temporary))
}

fn snapshot_io_error(context: String, error: io::Error) -> String {
    format!("{context}: {error}")
}

pub(super) fn persistent_user_cache_directory() -> Result<PathBuf, String> {
    let cache_home = match std::env::var_os("XDG_CACHE_HOME") {
        Some(path) if Path::new(&path).is_absolute() => PathBuf::from(path),
        Some(path) => {
            return Err(format!(
                "XDG_CACHE_HOME must be absolute for launch snapshots: {}",
                PathBuf::from(path).display()
            ));
        }
        None => {
            let home = std::env::var_os("HOME")
                .map(PathBuf::from)
                .filter(|path| path.is_absolute())
                .ok_or_else(|| {
                    "launch snapshot cache requires an absolute HOME or XDG_CACHE_HOME".to_string()
                })?;
            home.join(".cache")
        }
    };
    fs::create_dir_all(&cache_home).map_err(|error| {
        format!(
            "cannot prepare persistent user cache {}: {error}",
            cache_home.display()
        )
    })?;
    let cache_home = cache_home.canonicalize().map_err(|error| {
        format!(
            "cannot resolve persistent user cache {}: {error}",
            cache_home.display()
        )
    })?;
    verify_private_cache_parent(&cache_home)?;

    let directory = cache_home.join("rs-fabric-launch-snapshots");
    let mut builder = fs::DirBuilder::new();
    builder.mode(0o700);
    match builder.create(&directory) {
        Ok(()) => {}
        Err(error) if error.kind() == io::ErrorKind::AlreadyExists => {}
        Err(error) => {
            return Err(format!(
                "cannot prepare persistent user launch snapshot cache {}: {error}",
                directory.display()
            ));
        }
    }
    let metadata = fs::symlink_metadata(&directory).map_err(|error| {
        format!(
            "cannot inspect persistent user launch snapshot cache {}: {error}",
            directory.display()
        )
    })?;
    if metadata.file_type().is_symlink()
        || !metadata.is_dir()
        || metadata.uid() != unsafe { libc::geteuid() }
    {
        return Err(format!(
            "persistent user launch snapshot cache must be a real directory owned by this user: {}",
            directory.display()
        ));
    }
    fs::set_permissions(&directory, fs::Permissions::from_mode(0o700)).map_err(|error| {
        format!(
            "cannot protect persistent user launch snapshot cache {}: {error}",
            directory.display()
        )
    })?;
    let protected_metadata = fs::symlink_metadata(&directory).map_err(|error| {
        format!(
            "cannot verify persistent user launch snapshot cache {}: {error}",
            directory.display()
        )
    })?;
    if protected_metadata.file_type().is_symlink()
        || !protected_metadata.is_dir()
        || protected_metadata.uid() != unsafe { libc::geteuid() }
        || protected_metadata.permissions().mode() & 0o077 != 0
    {
        return Err(format!(
            "persistent user launch snapshot cache is not private: {}",
            directory.display()
        ));
    }
    Ok(directory)
}

fn copy_directory_tree(
    source: &Path,
    destination: &Path,
    depth: usize,
    entry_count: &mut usize,
    total_bytes: &mut u64,
) -> Result<(), String> {
    if depth > MAX_CLASSPATH_DIRECTORY_DEPTH {
        return Err(format!(
            "generated classpath directory nesting exceeds {MAX_CLASSPATH_DIRECTORY_DEPTH}: {}",
            source.display()
        ));
    }
    let before = fs::symlink_metadata(source).map_err(|error| {
        format!(
            "cannot inspect generated classpath directory {}: {error}",
            source.display()
        )
    })?;
    if before.file_type().is_symlink() || !before.is_dir() {
        return Err(format!(
            "generated classpath directory must be a real directory: {}",
            source.display()
        ));
    }

    let read_directory = fs::read_dir(source).map_err(|error| {
        format!(
            "cannot enumerate generated classpath directory {}: {error}",
            source.display()
        )
    })?;
    let mut entries = Vec::new();
    for entry in read_directory {
        let entry = entry.map_err(|error| {
            format!(
                "cannot enumerate generated classpath directory {}: {error}",
                source.display()
            )
        })?;
        *entry_count = increment_classpath_entry_count(*entry_count, source)?;
        entries.push(entry);
    }
    entries.sort_by_key(|entry| entry.file_name());

    for entry in entries {
        let source_entry = entry.path();
        let name = entry.file_name();
        if name.to_str().is_none() {
            return Err(format!(
                "generated classpath path is not valid UTF-8: {}",
                source_entry.display()
            ));
        }
        let destination_entry = destination.join(&name);
        let metadata = fs::symlink_metadata(&source_entry).map_err(|error| {
            format!(
                "cannot inspect generated classpath artifact {}: {error}",
                source_entry.display()
            )
        })?;
        if metadata.file_type().is_symlink() {
            return Err(format!(
                "generated classpath tree must not contain symbolic links: {}",
                source_entry.display()
            ));
        }
        if metadata.is_dir() {
            fs::create_dir(&destination_entry).map_err(|error| {
                snapshot_io_error(
                    format!(
                        "cannot create classpath snapshot directory {}",
                        destination_entry.display()
                    ),
                    error,
                )
            })?;
            copy_directory_tree(
                &source_entry,
                &destination_entry,
                depth + 1,
                entry_count,
                total_bytes,
            )?;
        } else if metadata.is_file() {
            copy_regular_file(
                &source_entry,
                &destination_entry,
                MAX_CLASSPATH_FILE_BYTES,
                total_bytes,
                MAX_CLASSPATH_CONTENT_BYTES,
                "generated classpath artifact",
            )?;
        } else {
            return Err(format!(
                "generated classpath tree contains a non-file entry: {}",
                source_entry.display()
            ));
        }
    }

    let after = fs::symlink_metadata(source).map_err(|error| {
        format!(
            "cannot re-inspect generated classpath directory {}: {error}",
            source.display()
        )
    })?;
    if after.file_type().is_symlink()
        || !after.is_dir()
        || mod_file_metadata_snapshot(&before) != mod_file_metadata_snapshot(&after)
    {
        return Err(format!(
            "generated classpath directory changed while snapshotting: {}",
            source.display()
        ));
    }
    Ok(())
}

fn snapshot_modpack(
    source: &Path,
    destination: &Path,
    files: &[ModFileFingerprint],
) -> Result<(), String> {
    if files.len() > MAX_MOD_FILES {
        return Err(format!(
            "verified Modpack exceeds the {MAX_MOD_FILES}-file snapshot limit"
        ));
    }
    let mut directories = std::collections::HashSet::new();
    let mut total_bytes = 0_u64;
    for file in files {
        let relative_path = Path::new(&file.relative_path);
        if relative_path.as_os_str().is_empty()
            || relative_path.is_absolute()
            || relative_path
                .components()
                .any(|component| !matches!(component, std::path::Component::Normal(_)))
        {
            return Err(format!(
                "verified Modpack contains an unsafe relative path: {:?}",
                file.relative_path
            ));
        }
        if relative_path
            .to_str()
            .is_none_or(|path| path.replace(std::path::MAIN_SEPARATOR, "/") != file.relative_path)
        {
            return Err(format!(
                "verified Modpack path is not canonical UTF-8: {:?}",
                file.relative_path
            ));
        }
        let component_count = relative_path.components().count();
        let mut directory = PathBuf::new();
        for component in relative_path
            .components()
            .take(component_count.saturating_sub(1))
        {
            directory.push(component.as_os_str());
            if directory.components().count() > MAX_MOD_DIRECTORY_DEPTH {
                return Err(format!(
                    "verified Modpack nesting exceeds {MAX_MOD_DIRECTORY_DEPTH}: {:?}",
                    file.relative_path
                ));
            }
            directories.insert(directory.clone());
            if directories.len() + files.len() > MAX_MOD_DIRECTORY_ENTRIES {
                return Err(format!(
                    "verified Modpack exceeds the {MAX_MOD_DIRECTORY_ENTRIES}-entry snapshot limit"
                ));
            }
        }
        let source_file = source.join(relative_path);
        let destination_file = destination.join(relative_path);
        let parent = destination_file.parent().ok_or_else(|| {
            format!(
                "verified Modpack snapshot path has no parent: {}",
                destination_file.display()
            )
        })?;
        fs::create_dir_all(parent).map_err(|error| {
            snapshot_io_error(
                format!(
                    "cannot create verified Modpack snapshot subdirectory {}",
                    parent.display()
                ),
                error,
            )
        })?;
        copy_regular_file(
            &source_file,
            &destination_file,
            MAX_MOD_FILE_BYTES,
            &mut total_bytes,
            MAX_MODPACK_BYTES,
            "verified Modpack input",
        )?;
        let (snapshot_size, snapshot_sha256) = hash_snapshot_file(&destination_file)?;
        if snapshot_size != file.byte_length || snapshot_sha256 != file.sha256 {
            return Err(format!(
                "Modpack input changed after selection; refusing to snapshot different bytes: {}",
                source_file.display()
            ));
        }
    }
    Ok(())
}

fn hash_snapshot_file(path: &Path) -> Result<(u64, String), String> {
    let mut file = open_regular_file(path, "verified Modpack snapshot").map_err(|error| {
        format!(
            "cannot open verified Modpack snapshot {}: {error}",
            path.display()
        )
    })?;
    let mut hasher = sha2::Sha256::new();
    let mut bytes_read = 0_u64;
    let mut buffer = [0_u8; 64 * 1024];
    loop {
        let count = file.read(&mut buffer).map_err(|error| {
            format!(
                "cannot hash verified Modpack snapshot {}: {error}",
                path.display()
            )
        })?;
        if count == 0 {
            break;
        }
        bytes_read = bytes_read.checked_add(count as u64).ok_or_else(|| {
            format!(
                "verified Modpack snapshot size overflow: {}",
                path.display()
            )
        })?;
        hasher.update(&buffer[..count]);
    }
    use sha2::Digest;
    Ok((bytes_read, encode_hex(&hasher.finalize())))
}

fn copy_regular_file(
    source: &Path,
    destination: &Path,
    per_file_limit: u64,
    total_bytes: &mut u64,
    total_limit: u64,
    description: &str,
) -> Result<(), String> {
    let source_path_metadata = fs::symlink_metadata(source)
        .map_err(|error| format!("cannot inspect {description} {}: {error}", source.display()))?;
    if source_path_metadata.file_type().is_symlink() || !source_path_metadata.is_file() {
        return Err(format!(
            "{description} must be a regular file: {}",
            source.display()
        ));
    }
    let mut source_file = open_regular_file(source, description)?;
    let source_metadata = source_file.metadata().map_err(|error| {
        format!(
            "cannot inspect opened {description} {}: {error}",
            source.display()
        )
    })?;
    if mod_file_metadata_snapshot(&source_metadata)
        != mod_file_metadata_snapshot(&source_path_metadata)
    {
        return Err(format!(
            "{description} changed while opening: {}",
            source.display()
        ));
    }
    if source_metadata.len() > per_file_limit {
        return Err(format!(
            "{description} exceeds the {per_file_limit}-byte file limit: {}",
            source.display()
        ));
    }
    let next_total = total_bytes
        .checked_add(source_metadata.len())
        .ok_or_else(|| format!("{description} size overflow: {}", source.display()))?;
    if next_total > total_limit {
        return Err(format!(
            "launch artifacts exceed the {total_limit}-byte snapshot limit"
        ));
    }

    let mut destination_file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(destination)
        .map_err(|error| {
            snapshot_io_error(
                format!(
                    "cannot create {description} snapshot {}",
                    destination.display()
                ),
                error,
            )
        })?;

    let cloned = try_reflink(&source_file, &destination_file)?;
    if !cloned {
        source_file.seek(SeekFrom::Start(0)).map_err(|error| {
            format!("cannot rewind {description} {}: {error}", source.display())
        })?;
        destination_file
            .set_len(0)
            .map_err(|error| format!("cannot reset snapshot {}: {error}", destination.display()))?;
        destination_file.seek(SeekFrom::Start(0)).map_err(|error| {
            format!("cannot rewind snapshot {}: {error}", destination.display())
        })?;
        let copied = copy_with_growth_bound(
            &mut source_file,
            &mut destination_file,
            source_metadata.len(),
        )
        .map_err(|error| {
            snapshot_io_error(
                format!("cannot snapshot {description} {}", source.display()),
                error,
            )
        })?;
        if copied != source_metadata.len() {
            return Err(format!(
                "{description} changed size while snapshotting: {}",
                source.display()
            ));
        }
    }
    let destination_metadata = destination_file.metadata().map_err(|error| {
        format!(
            "cannot inspect {description} snapshot {}: {error}",
            destination.display()
        )
    })?;
    if !destination_metadata.is_file() || destination_metadata.len() != source_metadata.len() {
        return Err(format!(
            "invalid {description} snapshot: {}",
            destination.display()
        ));
    }
    let source_after = source_file.metadata().map_err(|error| {
        format!(
            "cannot re-inspect {description} {}: {error}",
            source.display()
        )
    })?;
    let source_path_after = fs::symlink_metadata(source).map_err(|error| {
        format!(
            "cannot re-inspect {description} path {}: {error}",
            source.display()
        )
    })?;
    if mod_file_metadata_snapshot(&source_after) != mod_file_metadata_snapshot(&source_metadata)
        || source_path_after.file_type().is_symlink()
        || !source_path_after.is_file()
        || mod_file_metadata_snapshot(&source_path_after)
            != mod_file_metadata_snapshot(&source_metadata)
    {
        return Err(format!(
            "{description} changed while snapshotting: {}",
            source.display()
        ));
    }
    let source_mode = source_metadata.permissions().mode();
    let snapshot_mode = 0o444 | (source_mode & 0o111);
    destination_file
        .set_permissions(fs::Permissions::from_mode(snapshot_mode))
        .map_err(|error| {
            format!(
                "cannot make {description} snapshot read-only {}: {error}",
                destination.display()
            )
        })?;
    let snapshot_permissions = destination_file
        .metadata()
        .map_err(|error| {
            format!(
                "cannot verify {description} snapshot permissions {}: {error}",
                destination.display()
            )
        })?
        .permissions()
        .mode();
    if snapshot_permissions & 0o222 != 0 {
        return Err(format!(
            "launch snapshot filesystem does not enforce read-only file permissions: {}",
            destination.display()
        ));
    }
    *total_bytes = next_total;
    Ok(())
}

fn copy_with_growth_bound<R: Read, W: Write>(
    source: &mut R,
    destination: &mut W,
    expected_length: u64,
) -> io::Result<u64> {
    let mut bounded_source = source.take(expected_length.saturating_add(1));
    io::copy(&mut bounded_source, destination)
}

fn try_reflink(source: &File, destination: &File) -> Result<bool, String> {
    // SAFETY: both descriptors are open regular files. FICLONE does not retain
    // either descriptor and only clones source file data into the destination.
    if unsafe { libc::ioctl(destination.as_raw_fd(), libc::FICLONE, source.as_raw_fd()) } == 0 {
        return Ok(true);
    }
    let error = io::Error::last_os_error();
    if matches!(
        error.raw_os_error(),
        Some(libc::EOPNOTSUPP)
            | Some(libc::EXDEV)
            | Some(libc::EINVAL)
            | Some(libc::ENOTTY)
            | Some(libc::ENOSYS)
    ) {
        return Ok(false);
    }
    Err(format!("cannot clone launch artifact snapshot: {error}"))
}

fn collect_directories(root: &Path) -> Result<Vec<PathBuf>, String> {
    let root_metadata = fs::symlink_metadata(root).map_err(|error| {
        format!(
            "cannot inspect launch snapshot cleanup root {}: {error}",
            root.display()
        )
    })?;
    if root_metadata.file_type().is_symlink() || !root_metadata.is_dir() {
        return Err(format!(
            "launch snapshot cleanup root is not a real directory: {}",
            root.display()
        ));
    }
    let mut directories = vec![root.to_path_buf()];
    let mut pending = vec![root.to_path_buf()];
    let mut entry_count = 0_usize;
    while let Some(directory) = pending.pop() {
        let directory_metadata = fs::symlink_metadata(&directory).map_err(|error| {
            format!(
                "cannot re-inspect launch snapshot directory {}: {error}",
                directory.display()
            )
        })?;
        if directory_metadata.file_type().is_symlink() || !directory_metadata.is_dir() {
            return Err(format!(
                "launch snapshot cleanup encountered a non-directory path: {}",
                directory.display()
            ));
        }
        let entries = fs::read_dir(&directory).map_err(|error| {
            format!(
                "cannot inspect launch snapshot directory {}: {error}",
                directory.display()
            )
        })?;
        for entry in entries {
            let entry = entry.map_err(|error| {
                format!(
                    "cannot enumerate launch snapshot directory {}: {error}",
                    directory.display()
                )
            })?;
            entry_count = entry_count.saturating_add(1);
            if entry_count > MAX_SNAPSHOT_ENTRIES {
                return Err(format!(
                    "launch snapshot cleanup exceeds the {}-entry limit",
                    MAX_SNAPSHOT_ENTRIES
                ));
            }
            let path = entry.path();
            let metadata = fs::symlink_metadata(&path).map_err(|error| {
                format!(
                    "cannot inspect launch snapshot entry {}: {error}",
                    path.display()
                )
            })?;
            if metadata.file_type().is_symlink() {
                return Err(format!(
                    "launch snapshot unexpectedly contains a symbolic link: {}",
                    path.display()
                ));
            }
            if metadata.is_dir() {
                directories.push(path.clone());
                pending.push(path);
            } else if !metadata.is_file() {
                return Err(format!(
                    "launch snapshot cleanup encountered a non-regular file: {}",
                    path.display()
                ));
            }
        }
    }
    Ok(directories)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{os::unix::process::CommandExt, process::Command};

    use crate::test_support::TestDirectory;

    struct RepeatingReader;

    impl Read for RepeatingReader {
        fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
            buffer.fill(b'x');
            Ok(buffer.len())
        }
    }

    fn unique_temp_directory() -> TestDirectory {
        let directory = TestDirectory::new("snapshot-test");
        fs::set_permissions(directory.path(), fs::Permissions::from_mode(0o700)).unwrap();
        directory
    }

    #[test]
    fn temporary_test_directory_is_removed_when_its_guard_drops() {
        let path;
        {
            let directory = unique_temp_directory();
            path = directory.to_path_buf();
            assert!(path.is_dir());
        }
        assert!(!path.exists());
    }

    fn create_test_snapshot(source_root: &Path) -> LaunchArtifactSnapshot {
        let classpath = source_root.join("classpath.jar");
        let observer = source_root.join("observer.jar");
        let native = source_root.join("native-agent.so");
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let cache_directory = persistent_user_cache_directory().unwrap();
        LaunchArtifactSnapshot::create_at(
            &cache_directory,
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: None,
                modpack: None,
                expected_fabric_api_version: None,
            },
        )
        .unwrap()
    }

    #[test]
    fn pinned_minecraft_server_bundle_uses_a_read_only_immutable_snapshot() {
        let source_root = unique_temp_directory();
        let classpath = source_root.join("classpath.jar");
        let observer = source_root.join("observer.jar");
        let native = source_root.join("native-agent.so");
        let server_jar = source_root.join("server.jar");
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        fs::write(&server_jar, b"pinned-server-bundle").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let server_digest = launch_agent_sha256(&server_jar, "test server bundle").unwrap();
        let cache_directory = persistent_user_cache_directory().unwrap();
        let snapshot = LaunchArtifactSnapshot::create_at(
            &cache_directory,
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: Some((&server_jar, &server_digest)),
                modpack: None,
                expected_fabric_api_version: None,
            },
        )
        .unwrap();
        let snapshot_server_jar = snapshot.pinned_server_jar().unwrap().to_path_buf();

        assert_eq!(
            fs::read(&snapshot_server_jar).unwrap(),
            b"pinned-server-bundle"
        );
        assert_eq!(
            fs::metadata(&snapshot_server_jar)
                .unwrap()
                .permissions()
                .mode()
                & 0o222,
            0,
            "pinned server bundle snapshot must be read-only"
        );
        fs::write(&server_jar, b"replacement-server-bundle").unwrap();
        assert_eq!(
            fs::read(&snapshot_server_jar).unwrap(),
            b"pinned-server-bundle"
        );

        drop(snapshot);
    }

    #[test]
    fn verified_modpack_snapshot_is_immutable_and_excludes_later_source_additions() {
        use sha2::{Digest, Sha256};

        let source_root = unique_temp_directory();
        let classpath = source_root.join("classpath.jar");
        let observer = source_root.join("observer.jar");
        let native = source_root.join("native-agent.so");
        let mods = source_root.join("mods");
        fs::create_dir_all(mods.join("nested")).unwrap();
        let mod_bytes = b"verified mod bytes";
        fs::write(mods.join("nested/example.jar"), mod_bytes).unwrap();
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let files = [ModFileFingerprint {
            relative_path: "nested/example.jar".into(),
            byte_length: mod_bytes.len() as u64,
            sha256: super::super::encode_hex(&Sha256::digest(mod_bytes)),
        }];
        let cache_directory = persistent_user_cache_directory().unwrap();
        let snapshot = LaunchArtifactSnapshot::create_at(
            &cache_directory,
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: None,
                modpack: Some((&mods, &files)),
                expected_fabric_api_version: None,
            },
        )
        .unwrap();
        let snapshot_mods = snapshot.mods_directory().unwrap().to_path_buf();
        assert_eq!(
            fs::read(snapshot_mods.join("nested/example.jar")).unwrap(),
            mod_bytes
        );
        assert_eq!(
            fs::metadata(snapshot_mods.join("nested/example.jar"))
                .unwrap()
                .permissions()
                .mode()
                & 0o222,
            0
        );

        fs::write(
            mods.join("nested/example.jar"),
            b"concurrent Modpack rewrite",
        )
        .unwrap();
        fs::write(mods.join("unselected.jar"), b"not in the attested profile").unwrap();
        assert_eq!(
            fs::read(snapshot_mods.join("nested/example.jar")).unwrap(),
            mod_bytes
        );
        assert!(!snapshot_mods.join("unselected.jar").exists());

        drop(snapshot);
    }

    #[cfg(feature = "jvm-callback")]
    #[test]
    fn m3_frontend_snapshot_rejects_stale_jar_replaced_after_initial_validation() {
        use std::io::Write;

        fn write_frontend(path: &Path, include_snapshot_mixin: bool, snapshot_mixin_class: &[u8]) {
            let mut jar = zip::ZipWriter::new(fs::File::create(path).unwrap());
            jar.start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
                .unwrap();
            jar.write_all(
                br#"{"id":"rs_fabric_frontend_probe","version":"0.1.0","entrypoints":{"main":["dev.rsfabric.frontend.Phase4EventProbeMod"]},"mixins":["rs-fabric-frontend.mixins.json"]}"#,
            )
            .unwrap();
            jar.start_file(
                "rs-fabric-frontend.mixins.json",
                zip::write::SimpleFileOptions::default(),
            )
            .unwrap();
            let mut mixins = vec![
                "MinecraftServerTickGateMixin",
                "PlayerManagerSaveGuardMixin",
                "ServerWorldTickGateMixin",
                "M3PlayerActionWorldWriteIntentMixin",
            ];
            if include_snapshot_mixin {
                mixins.push("M3ServerPropertiesSnapshotMixin");
            }
            jar.write_all(
                serde_json::json!({
                    "required": true,
                    "minVersion": "0.8",
                    "package": "dev.rsfabric.frontend.mixin",
                    "plugin": "dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin",
                    "compatibilityLevel": "JAVA_17",
                    "mixins": mixins,
                    "injectors": { "defaultRequire": 1 }
                })
                .to_string()
                .as_bytes(),
            )
            .unwrap();
            if include_snapshot_mixin {
                jar.start_file(
                    "dev/rsfabric/frontend/mixin/M3ServerPropertiesSnapshotMixin.class",
                    zip::write::SimpleFileOptions::default(),
                )
                .unwrap();
                jar.write_all(snapshot_mixin_class).unwrap();
                jar.start_file(
                    "dev/rsfabric/frontend/mixin/M3ServerPropertiesBridge.class",
                    zip::write::SimpleFileOptions::default(),
                )
                .unwrap();
                jar.write_all(&[0xca, 0xfe, 0xba, 0xbe]).unwrap();
            }
            jar.finish().unwrap();
        }

        let source_root = unique_temp_directory();
        let mods = source_root.path().join("mods");
        fs::create_dir(&mods).unwrap();
        let frontend = mods.join("rs-fabric-frontend-0.1.0.jar");
        write_frontend(&frontend, true, &[0xca, 0xfe, 0xba, 0xbe]);
        let initial_frontend_sha256 =
            super::super::fabric_install::m3_runtime_artifact_sha256(&frontend, "test frontend")
                .unwrap();
        super::super::fabric_install::require_m3_frontend_mod_with_sha256(
            &mods,
            &initial_frontend_sha256,
        )
        .unwrap();

        let stale_frontend = source_root.path().join("stale-frontend.jar");
        write_frontend(
            &stale_frontend,
            true,
            include_bytes!("testdata/M3ServerPropertiesSnapshotMixin.class"),
        );
        fs::rename(&stale_frontend, &frontend).unwrap();

        let fingerprint =
            super::super::fingerprint_modpack(&mods, "1.20.1", "0.19.5", "not-installed").unwrap();
        let classpath = source_root.path().join("classpath.jar");
        let observer = source_root.path().join("observer.jar");
        let native = source_root.path().join("native-agent.so");
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let cache_directory = persistent_user_cache_directory().unwrap();
        let snapshot = LaunchArtifactSnapshot::create_at(
            &cache_directory,
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: None,
                modpack: Some((&mods, &fingerprint.files)),
                expected_fabric_api_version: Some(fingerprint.fabric_api_version.as_str()),
            },
        )
        .unwrap();

        let snapshot_mods = snapshot.mods_directory().unwrap();
        assert_eq!(
            fs::read(snapshot_mods.join(frontend.file_name().unwrap())).unwrap(),
            fs::read(&frontend).unwrap(),
            "the regression must validate the exact stale bytes captured after replacement"
        );
        let error = super::super::validate_m3_frontend_launch_snapshot(&snapshot).unwrap_err();
        assert!(
            error.contains("not the pinned M3 pre-bind artifact"),
            "{error}"
        );
    }

    #[test]
    fn verified_modpack_snapshot_rejects_fabric_api_metadata_mismatch() {
        use sha2::{Digest, Sha256};
        use std::io::Write;

        let source_root = unique_temp_directory();
        let classpath = source_root.join("classpath.jar");
        let observer = source_root.join("observer.jar");
        let native = source_root.join("native-agent.so");
        let mods = source_root.join("mods");
        fs::create_dir(&mods).unwrap();
        let api_path = mods.join("renamed-api.jar");
        let mut api_jar = zip::ZipWriter::new(fs::File::create(&api_path).unwrap());
        api_jar
            .start_file("fabric.mod.json", zip::write::SimpleFileOptions::default())
            .unwrap();
        api_jar
            .write_all(br#"{"id":"fabric","version":"0.92.12+1.20.1"}"#)
            .unwrap();
        api_jar.finish().unwrap();
        let api_bytes = fs::read(&api_path).unwrap();
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let files = [ModFileFingerprint {
            relative_path: "renamed-api.jar".into(),
            byte_length: api_bytes.len() as u64,
            sha256: super::super::encode_hex(&Sha256::digest(&api_bytes)),
        }];

        let error = LaunchArtifactSnapshot::create_at(
            &persistent_user_cache_directory().unwrap(),
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: None,
                modpack: Some((&mods, &files)),
                expected_fabric_api_version: Some("not-installed"),
            },
        )
        .err()
        .expect("an API version mismatch must reject the snapshot");

        assert!(
            error.contains("inspected \"not-installed\", snapshot contains \"0.92.12+1.20.1\""),
            "{error}"
        );
    }

    #[test]
    fn verified_modpack_snapshot_rejects_source_bytes_changed_after_fingerprinting() {
        use sha2::{Digest, Sha256};

        let source_root = unique_temp_directory();
        let classpath = source_root.join("classpath.jar");
        let observer = source_root.join("observer.jar");
        let native = source_root.join("native-agent.so");
        let mods = source_root.join("mods");
        fs::create_dir(&mods).unwrap();
        let expected_bytes = b"fingerprinted mod bytes";
        fs::write(mods.join("example.jar"), expected_bytes).unwrap();
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let files = [ModFileFingerprint {
            relative_path: "example.jar".into(),
            byte_length: expected_bytes.len() as u64,
            sha256: super::super::encode_hex(&Sha256::digest(expected_bytes)),
        }];
        fs::write(mods.join("example.jar"), b"replacement after fingerprint").unwrap();

        let error = LaunchArtifactSnapshot::create_at(
            &persistent_user_cache_directory().unwrap(),
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: None,
                modpack: Some((&mods, &files)),
                expected_fabric_api_version: None,
            },
        )
        .err()
        .expect("changed Modpack bytes must not enter a launch snapshot");

        assert!(error.contains("changed after selection"), "{error}");
        assert_eq!(
            fs::read(mods.join("example.jar")).unwrap(),
            b"replacement after fingerprint"
        );
    }

    #[test]
    fn fallback_copy_stops_after_one_byte_beyond_the_attested_length() {
        let mut source = RepeatingReader;
        let mut destination = Vec::new();
        let copied = copy_with_growth_bound(&mut source, &mut destination, 12).unwrap();

        assert_eq!(copied, 13);
        assert_eq!(destination.len(), 13);
    }

    #[test]
    fn inherited_lifetime_lock_preserves_then_reaps_a_snapshot() {
        let source_root = unique_temp_directory();
        let snapshot = create_test_snapshot(&source_root);
        let snapshot_root = snapshot.directory().to_path_buf();
        let lock_fd = snapshot.lifetime_lock_descriptor().unwrap();
        let mut child_command = Command::new("sleep");
        child_command.arg("1");
        // SAFETY: fcntl is async-signal-safe and the descriptor is kept alive by
        // snapshot until the child has spawned.
        unsafe {
            child_command.pre_exec(move || {
                let flags = libc::fcntl(lock_fd, libc::F_GETFD);
                if flags == -1
                    || libc::fcntl(lock_fd, libc::F_SETFD, flags & !libc::FD_CLOEXEC) == -1
                {
                    return Err(io::Error::last_os_error());
                }
                Ok(())
            });
        }
        let mut child = child_command.spawn().unwrap();
        drop(snapshot);

        assert!(snapshot_root.is_dir(), "live child must keep the snapshot");
        reap_stale_snapshot(&snapshot_root).unwrap();
        assert!(snapshot_root.is_dir(), "reaper must respect the child lock");

        let status = child.wait().unwrap();
        assert!(status.success());
        reap_stale_snapshot(&snapshot_root).unwrap();
        assert!(
            !snapshot_root.exists(),
            "reaper must remove an unlocked stale snapshot"
        );
    }

    #[test]
    fn persistent_snapshot_cache_is_independent_of_temporary_directory() {
        let snapshot_cache = persistent_user_cache_directory().unwrap();
        assert!(snapshot_cache.ends_with("rs-fabric-launch-snapshots"));
        assert!(
            !is_system_temporary_directory(&snapshot_cache),
            "launch snapshots must use the persistent cache even when TMPDIR differs"
        );
    }

    #[test]
    fn insecure_snapshot_parent_fails_closed_without_creating_a_snapshot() {
        let source_root = unique_temp_directory();
        let preferred_parent = std::env::var_os("HOME")
            .map(PathBuf::from)
            .expect("test requires HOME")
            .join(".cache");
        let preferred_root = TestDirectory::new_in(&preferred_parent, "insecure-cache-test");
        fs::set_permissions(preferred_root.path(), fs::Permissions::from_mode(0o770)).unwrap();

        let classpath = source_root.join("classpath.jar");
        let observer = source_root.join("observer.jar");
        let native = source_root.join("native-agent.so");
        fs::write(&classpath, b"classpath-content").unwrap();
        fs::write(&observer, b"observer-content").unwrap();
        fs::write(&native, b"native-content").unwrap();
        let classpath_text = classpath.to_str().unwrap();
        let classpath_digest = super::super::classpath_content_sha256(classpath_text).unwrap();
        let observer_digest = launch_agent_sha256(&observer, "test observer").unwrap();
        let native_digest = launch_agent_sha256(&native, "test native").unwrap();
        let error = LaunchArtifactSnapshot::create_at(
            &preferred_root,
            LaunchArtifactInputs {
                classpath: classpath_text,
                observer_agent: &observer,
                native_agent: &native,
                expected_classpath_sha256: &classpath_digest,
                expected_observer_sha256: &observer_digest,
                expected_native_sha256: &native_digest,
                pinned_server_jar: None,
                modpack: None,
                expected_fabric_api_version: None,
            },
        )
        .err()
        .expect("insecure snapshot parent must be rejected");
        assert!(error.contains("not protected from other users"));
        assert_eq!(fs::read_dir(&preferred_root).unwrap().count(), 0);
    }

    #[test]
    fn cleanup_directory_bound_covers_supported_classpath_entry_count() {
        let snapshot_root = unique_temp_directory();
        let file_count = MAX_CLASSPATH_ENTRIES + 9;
        for index in 0..file_count {
            fs::write(snapshot_root.join(format!("entry-{index:04}")), b"").unwrap();
        }

        let directories = collect_directories(&snapshot_root).unwrap();
        assert_eq!(directories, vec![snapshot_root.to_path_buf()]);
    }

    #[test]
    fn stale_cleanup_does_not_follow_a_symlink_root() {
        let source_root = unique_temp_directory();
        let target = source_root.join("target");
        fs::create_dir(&target).unwrap();
        let protected_child = target.join("keep");
        fs::write(&protected_child, b"unchanged").unwrap();
        let symlink = source_root.join("rs-fabric-launch-symlink");
        std::os::unix::fs::symlink(&target, &symlink).unwrap();

        reap_stale_snapshot(&symlink).unwrap();
        assert_eq!(fs::read(&protected_child).unwrap(), b"unchanged");
        assert!(fs::symlink_metadata(&symlink)
            .unwrap()
            .file_type()
            .is_symlink());
    }
}
