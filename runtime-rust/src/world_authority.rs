use std::{
    collections::HashSet,
    fs::{self, File, OpenOptions},
    io::{self, Write},
    path::{Component, Path, PathBuf},
};

#[cfg(target_os = "linux")]
use std::{
    ffi::CString,
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd},
        unix::ffi::OsStrExt,
    },
    process::{Child, Command},
};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::bounded_io::read_regular_file;

const IDENTITY_FILE: &str = ".rs-fabric-world-identity.json";
const AUTHORITY_LOCK_FILE: &str = ".rs-fabric-authority.lock";
const IDENTITY_SCHEMA_VERSION: u32 = 1;
const MAX_IDENTITY_BYTES: u64 = 4096;
// Identity-less roots must be inspected before adoption, with bounded work.
const MAX_UNCLAIMED_WORLD_ENTRIES: usize = 4096;
const IDENTITY_STAGING_PREFIX: &str = ".rs-fabric-world-identity.";
const IDENTITY_STAGING_SUFFIX: &str = ".tmp";

fn identity_staging_file_name(world_id: Uuid) -> String {
    format!("{IDENTITY_STAGING_PREFIX}{world_id}{IDENTITY_STAGING_SUFFIX}")
}

fn identity_staging_world_id(file_name: &str) -> Option<Uuid> {
    let value = file_name
        .strip_prefix(IDENTITY_STAGING_PREFIX)?
        .strip_suffix(IDENTITY_STAGING_SUFFIX)?;
    let world_id = Uuid::parse_str(value).ok()?;
    (world_id != Uuid::nil() && world_id.to_string() == value).then_some(world_id)
}

fn identity_staging_path(directory: &Path, world_id: Uuid) -> PathBuf {
    directory.join(identity_staging_file_name(world_id))
}

/// A prepared world directory. Linux keeps a descriptor pinned to the world;
/// other desktop targets retain their canonical-path backend until native
/// relative-open adapters are available.
pub struct PreparedWorldDirectory {
    world_root: PathBuf,
    directory: Option<File>,
}

impl PreparedWorldDirectory {
    pub fn world_root(&self) -> &Path {
        &self.world_root
    }
}

/// An exclusive lease on one canonical world root.
pub struct WorldAuthorityLease {
    world_root: PathBuf,
    world_id: Uuid,
    world_directory: Option<File>,
    _authority_lock_file: Option<File>,
}

/// A close-on-exec duplicate of the held Linux world-directory descriptor.
/// `spawn_child` makes this exact descriptor visible to the child before exec.
#[cfg(target_os = "linux")]
pub struct ChildAuthorityHandoff {
    directory: OwnedFd,
}

#[cfg(target_os = "linux")]
impl ChildAuthorityHandoff {
    /// Returns the descriptor number to pass to the child JVM's authority hook.
    pub fn descriptor_number(&self) -> i32 {
        self.directory.as_raw_fd()
    }

    /// Returns the child-local path that resolves through the inherited descriptor.
    pub fn descriptor_path(&self) -> PathBuf {
        PathBuf::from(format!("/proc/self/fd/{}", self.descriptor_number()))
    }
}

#[derive(Debug, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct PersistedWorldIdentity {
    schema_version: u32,
    world_id: Uuid,
}

impl WorldAuthorityLease {
    /// Claims `world_root` for the lifetime of the returned lease.
    ///
    /// A world identity is created only for a directory without existing world
    /// data. Regular files in the reserved identity staging namespace are
    /// preserved as interrupted transaction metadata; every other existing
    /// entry without an identity is rejected so a path typo or legacy world is
    /// never silently adopted as a different authority domain.
    pub fn acquire(world_root: &Path) -> Result<Self, String> {
        Self::acquire_path_with_hook(world_root, || {})
    }

    /// Claims an already-opened world directory without re-resolving its path.
    pub fn acquire_prepared(prepared: PreparedWorldDirectory) -> Result<Self, String> {
        acquire_prepared_with_hook(prepared, || {})
    }

    /// Reopens the exact world-directory descriptor inherited from a supervisor.
    ///
    /// The parent keeps the exclusive lease for the full Hybrid-to-FullJava
    /// transition. This process verifies that the supplied descriptor shares
    /// that active lease, then reasserts the nonblocking exclusive lock on the
    /// descriptor before retaining its duplicate while Minecraft uses it.
    #[cfg(target_os = "linux")]
    pub fn inherit_from_descriptor(
        descriptor: i32,
        world_root: PathBuf,
        expected_world_id: Uuid,
    ) -> Result<Self, String> {
        if descriptor < 3 {
            return Err("inherited world authority descriptor must be above stderr".into());
        }
        // SAFETY: F_DUPFD_CLOEXEC validates the supplied descriptor and creates
        // a new descriptor owned only by this process. The duplicate shares
        // the supervisor's open-file description and therefore its directory
        // identity and flock ownership without issuing a second lock request.
        let duplicate = unsafe { libc::fcntl(descriptor, libc::F_DUPFD_CLOEXEC, 3) };
        if duplicate == -1 {
            return Err(format!(
                "cannot duplicate inherited world authority descriptor: {}",
                io::Error::last_os_error()
            ));
        }
        // SAFETY: `duplicate` is a fresh descriptor returned by fcntl and is
        // transferred into exactly one File owner.
        let directory = unsafe { File::from_raw_fd(duplicate) };
        let metadata = directory.metadata().map_err(|error| {
            format!("cannot inspect inherited world authority descriptor: {error}")
        })?;
        if !metadata.is_dir() {
            return Err("inherited world authority descriptor is not a directory".into());
        }
        verify_and_retain_directory_authority_lock(directory.as_raw_fd())?;
        verify_directory_path_matches_file(&world_root, &directory)?;
        let descriptor_path = directory_fd_path(&directory).map_err(|error| {
            format!("cannot resolve inherited world authority descriptor: {error}")
        })?;
        let actual_world_id = read_identity(&descriptor_path, &world_root)?;
        if actual_world_id != expected_world_id {
            return Err(format!(
                "inherited world identity changed: expected {expected_world_id}, found {actual_world_id}"
            ));
        }
        Ok(Self {
            world_root,
            world_id: actual_world_id,
            world_directory: Some(directory),
            _authority_lock_file: None,
        })
    }

    pub fn world_root(&self) -> &Path {
        &self.world_root
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }

    /// On Linux, confirms the canonical child-visible path still names the
    /// held world directory immediately before the Java runtime is started.
    /// On the path-based compatibility backend, confirms only that the path
    /// still resolves to a real directory.
    pub fn verify_visible_path(&self) -> Result<(), String> {
        if let Some(directory) = &self.world_directory {
            verify_directory_path_matches_file(&self.world_root, directory)
        } else {
            verify_real_world_directory(&self.world_root)
        }
    }

    /// Duplicates the pinned Linux world directory for transfer to a server child.
    #[cfg(target_os = "linux")]
    pub fn prepare_child_handoff(&self) -> Result<ChildAuthorityHandoff, String> {
        self.verify_visible_path()?;
        let directory = self.world_directory.as_ref().ok_or_else(|| {
            "child world authority handoff requires the Linux directory descriptor".to_string()
        })?;
        // SAFETY: F_DUPFD_CLOEXEC duplicates this live descriptor and returns an
        // independently owned descriptor or -1.
        let duplicated = unsafe { libc::fcntl(directory.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 3) };
        if duplicated == -1 {
            return Err(format!(
                "cannot duplicate world authority descriptor: {}",
                io::Error::last_os_error()
            ));
        }
        // SAFETY: `duplicated` is a new descriptor returned by fcntl and is
        // transferred into this OwnedFd exactly once.
        let handoff = ChildAuthorityHandoff {
            directory: unsafe { OwnedFd::from_raw_fd(duplicated) },
        };
        if !same_open_directory(directory.as_raw_fd(), handoff.directory.as_raw_fd()).map_err(
            |error| format!("cannot verify duplicated world authority descriptor: {error}"),
        )? {
            return Err("duplicated world authority descriptor changed inode".into());
        }
        Ok(handoff)
    }

    /// Starts a Linux child with the duplicated directory descriptor inherited
    /// and a parent-death signal armed before exec. The caller should retain the
    /// lease until the child has completed its normal save and exited.
    #[cfg(target_os = "linux")]
    pub fn spawn_child(
        &self,
        command: &mut Command,
        handoff: &ChildAuthorityHandoff,
    ) -> Result<Child, String> {
        self.spawn_child_with_inherited_fds(command, handoff, &[])
    }

    /// Starts a Linux child with the world descriptor and additional explicit
    /// descriptors inherited, plus a parent-death signal armed before exec.
    #[cfg(target_os = "linux")]
    pub fn spawn_child_with_inherited_fds(
        &self,
        command: &mut Command,
        handoff: &ChildAuthorityHandoff,
        additional_inherited_fds: &[i32],
    ) -> Result<Child, String> {
        self.spawn_child_with_inherited_fds_and_parent_death_signal(
            command,
            handoff,
            additional_inherited_fds,
            libc::SIGTERM,
        )
    }

    /// Starts an isolated supervisor worker whose writer process must never
    /// outlive the process that owns its world-authority lease. The child gets
    /// SIGKILL if that parent disappears before it can coordinate shutdown.
    #[cfg(target_os = "linux")]
    pub fn spawn_child_with_inherited_fds_and_sigkill_on_parent_death(
        &self,
        command: &mut Command,
        handoff: &ChildAuthorityHandoff,
        additional_inherited_fds: &[i32],
    ) -> Result<Child, String> {
        self.spawn_child_with_inherited_fds_and_parent_death_signal(
            command,
            handoff,
            additional_inherited_fds,
            libc::SIGKILL,
        )
    }

    #[cfg(target_os = "linux")]
    fn spawn_child_with_inherited_fds_and_parent_death_signal(
        &self,
        command: &mut Command,
        handoff: &ChildAuthorityHandoff,
        additional_inherited_fds: &[i32],
        parent_death_signal: libc::c_int,
    ) -> Result<Child, String> {
        self.verify_visible_path()?;
        let directory = self.world_directory.as_ref().ok_or_else(|| {
            "child world authority handoff requires the Linux directory descriptor".to_string()
        })?;
        if !same_open_directory(directory.as_raw_fd(), handoff.directory.as_raw_fd())
            .map_err(|error| format!("cannot verify child world authority descriptor: {error}"))?
        {
            return Err("child world authority descriptor belongs to a different directory".into());
        }

        let inherited_fd = handoff.directory.as_raw_fd();
        let mut sorted_additional_fds = additional_inherited_fds.to_vec();
        sorted_additional_fds.sort_unstable();
        if sorted_additional_fds
            .iter()
            .any(|fd| *fd < 3 || *fd == inherited_fd)
            || sorted_additional_fds
                .windows(2)
                .any(|pair| pair[0] == pair[1])
        {
            return Err(
                "additional child descriptors must be distinct open descriptors above stderr"
                    .into(),
            );
        }

        use std::os::unix::process::CommandExt;
        let parent_pid = std::process::id() as libc::pid_t;
        let additional_inherited_fds = additional_inherited_fds.to_vec();
        // SAFETY: the closure only uses async-signal-safe libc operations and
        // captures live descriptors held through Command::spawn. The small
        // vector is allocated before fork and only iterated in the child.
        unsafe {
            command.pre_exec(move || {
                for descriptor in
                    std::iter::once(&inherited_fd).chain(additional_inherited_fds.iter())
                {
                    let flags = libc::fcntl(*descriptor, libc::F_GETFD);
                    if flags == -1 {
                        return Err(io::Error::last_os_error());
                    }
                    if libc::fcntl(*descriptor, libc::F_SETFD, flags & !libc::FD_CLOEXEC) == -1 {
                        return Err(io::Error::last_os_error());
                    }
                }
                if libc::prctl(libc::PR_SET_PDEATHSIG, parent_death_signal) == -1 {
                    return Err(io::Error::last_os_error());
                }
                if libc::getppid() != parent_pid {
                    libc::kill(libc::getpid(), parent_death_signal);
                }
                Ok(())
            });
        }
        command
            .spawn()
            .map_err(|error| format!("cannot start child under world authority: {error}"))
    }

    fn acquire_path_with_hook<F>(world_root: &Path, before_open: F) -> Result<Self, String>
    where
        F: FnOnce(),
    {
        let absolute_world_root = absolute_lexical_path(world_root)?;
        before_open();
        #[cfg(target_os = "linux")]
        let directory = Some(
            open_absolute_directory_without_symlinks(&absolute_world_root).map_err(|error| {
                format!(
                    "world root must be a prepared real directory without symlink components {}: {error}",
                    absolute_world_root.display()
                )
            })?,
        );
        #[cfg(not(target_os = "linux"))]
        let absolute_world_root = {
            verify_real_world_directory(&absolute_world_root)?;
            absolute_world_root.canonicalize().map_err(|error| {
                format!(
                    "cannot resolve world directory {}: {error}",
                    absolute_world_root.display()
                )
            })?
        };
        #[cfg(not(target_os = "linux"))]
        let directory = None;
        let prepared = PreparedWorldDirectory {
            world_root: absolute_world_root,
            directory,
        };
        Self::acquire_prepared(prepared)
    }
}

fn acquire_prepared_with_hook<F>(
    prepared: PreparedWorldDirectory,
    before_lock: F,
) -> Result<WorldAuthorityLease, String>
where
    F: FnOnce(),
{
    let PreparedWorldDirectory {
        world_root,
        directory,
    } = prepared;
    if let Some(directory) = &directory {
        verify_directory_path_matches_file(&world_root, directory)?;
    } else {
        verify_real_world_directory(&world_root)?;
    }
    before_lock();
    let (world_id, authority_lock_file) = if let Some(directory) = &directory {
        directory
            .try_lock()
            .map_err(|error| lock_error_message(&world_root, error))?;
        let directory_anchor = directory_fd_path(directory)?;
        (
            load_or_create_identity(&directory_anchor, &world_root, None)?,
            None,
        )
    } else {
        let lock_path = world_root.join(AUTHORITY_LOCK_FILE);
        reject_symlink(&lock_path, "world authority lock")?;
        let lock_file = open_legacy_lock_file(&lock_path)?;
        lock_file
            .try_lock()
            .map_err(|error| lock_error_message(&world_root, error))?;
        let lock_identity = file_identity(&lock_file).ok_or_else(|| {
            format!(
                "cannot authenticate opened world authority lock {}",
                lock_path.display()
            )
        })?;
        (
            load_or_create_identity(&world_root, &world_root, Some(lock_identity))?,
            Some(lock_file),
        )
    };

    Ok(WorldAuthorityLease {
        world_root,
        world_id,
        world_directory: directory,
        _authority_lock_file: authority_lock_file,
    })
}

/// Resolves Minecraft's relative `level-name` under its canonical game
/// directory. Root changes and path traversal are rejected before authority is
/// acquired.
pub fn world_directory_for_level_name(
    game_directory: &Path,
    world_name: &str,
) -> Result<PathBuf, String> {
    let relative_world_path = Path::new(world_name);
    if world_name.is_empty()
        || relative_world_path.is_absolute()
        || relative_world_path
            .components()
            .any(|component| !matches!(component, Component::Normal(_)))
    {
        return Err(format!(
            "Minecraft level-name must be a non-empty relative world path without dot or parent components, got {world_name:?}"
        ));
    }
    Ok(game_directory.join(relative_world_path))
}

/// On Linux, opens Minecraft's relative world path one component at a time
/// without following symbolic links and returns a descriptor pinning the
/// actual world directory. Other targets use canonical-path checks and return
/// a prepared path without a pinned directory descriptor.
pub fn prepare_world_root(
    game_directory: &Path,
    world_name: &str,
) -> Result<PreparedWorldDirectory, String> {
    #[cfg(target_os = "linux")]
    {
        prepare_world_root_with_hooks(
            game_directory,
            world_name,
            || {},
            |_, _| {},
            |parent| parent.sync_all(),
        )
    }
    #[cfg(not(target_os = "linux"))]
    {
        #[cfg(target_os = "windows")]
        let sync_parent = |_: &Path| Ok::<(), io::Error>(());
        #[cfg(not(target_os = "windows"))]
        let sync_parent = sync_world_directory;

        prepare_world_root_with_hooks(game_directory, world_name, || {}, |_, _| {}, sync_parent)
    }
}

/// Path-only compatibility helper. Runtime startup should retain the prepared
/// descriptor by calling [`prepare_world_root`] and then
/// [`WorldAuthorityLease::acquire_prepared`].
pub fn prepare_world_directory(game_directory: &Path, world_name: &str) -> Result<PathBuf, String> {
    Ok(prepare_world_root(game_directory, world_name)?.world_root)
}

#[cfg(target_os = "linux")]
fn prepare_world_root_with_hooks<F, G, S>(
    game_directory: &Path,
    world_name: &str,
    after_game_path_resolution: F,
    mut before_world_component: G,
    mut sync_parent_directory: S,
) -> Result<PreparedWorldDirectory, String>
where
    F: FnOnce(),
    G: FnMut(usize, &Path),
    S: FnMut(&File) -> io::Result<()>,
{
    let relative_world_path = Path::new(world_name);
    world_directory_for_level_name(game_directory, world_name)?;
    let absolute_game_directory = absolute_lexical_path(game_directory)?;
    after_game_path_resolution();

    let mut current_directory = open_absolute_directory_without_symlinks(&absolute_game_directory)
        .map_err(|error| {
            format!(
                "cannot securely open game directory {}: {error}",
                absolute_game_directory.display()
            )
        })?;
    verify_directory_path_matches_file(&absolute_game_directory, &current_directory)?;

    let mut component_path = absolute_game_directory;
    for (index, component) in relative_world_path.components().enumerate() {
        let Component::Normal(component) = component else {
            return Err(format!(
                "invalid world path component in {}",
                relative_world_path.display()
            ));
        };
        verify_directory_path_matches_file(&component_path, &current_directory)?;
        before_world_component(index, &component_path);
        let component_c = c_string(component)?;
        let next_directory = open_or_create_directory_at(
            &current_directory,
            &component_c,
            &component_path.join(component),
        )?;
        sync_parent_directory(&current_directory).map_err(|error| {
            format!(
                "cannot sync parent directory for world path component {}: {error}",
                component_path.join(component).display()
            )
        })?;
        current_directory = next_directory;
        component_path.push(component);
    }

    verify_directory_path_matches_file(&component_path, &current_directory)?;
    Ok(PreparedWorldDirectory {
        world_root: component_path,
        directory: Some(current_directory),
    })
}

#[cfg(not(target_os = "linux"))]
fn prepare_world_root_with_hooks<F, G, S>(
    game_directory: &Path,
    world_name: &str,
    after_game_path_resolution: F,
    mut before_world_component: G,
    mut sync_parent_directory: S,
) -> Result<PreparedWorldDirectory, String>
where
    F: FnOnce(),
    G: FnMut(usize, &Path),
    S: FnMut(&Path) -> io::Result<()>,
{
    let relative_world_path = Path::new(world_name);
    world_directory_for_level_name(game_directory, world_name)?;
    let absolute_game_directory = absolute_lexical_path(game_directory)?;
    let game_directory = absolute_game_directory.canonicalize().map_err(|error| {
        format!(
            "cannot resolve game directory {}: {error}",
            absolute_game_directory.display()
        )
    })?;
    verify_real_world_directory(&game_directory)?;
    after_game_path_resolution();

    let mut world_root = game_directory;
    for (index, component) in relative_world_path.components().enumerate() {
        let Component::Normal(component) = component else {
            return Err(format!(
                "invalid world path component in {}",
                relative_world_path.display()
            ));
        };
        before_world_component(index, &world_root);
        let next_path = world_root.join(component);
        match fs::symlink_metadata(&next_path) {
            Ok(metadata) if metadata.file_type().is_symlink() || !metadata.is_dir() => {
                return Err(format!(
                    "world path component must be a real directory without symlinks: {}",
                    next_path.display()
                ));
            }
            Ok(_) => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                create_world_directory_component(&world_root, &next_path).map_err(|error| {
                    format!(
                        "cannot create world path component {}: {error}",
                        next_path.display()
                    )
                })?;
            }
            Err(error) => {
                return Err(format!(
                    "cannot inspect world path component {}: {error}",
                    next_path.display()
                ));
            }
        }
        sync_parent_directory(&world_root).map_err(|error| {
            format!(
                "cannot sync parent directory for world path component {}: {error}",
                next_path.display()
            )
        })?;
        world_root = next_path.canonicalize().map_err(|error| {
            format!(
                "cannot resolve world path component {}: {error}",
                next_path.display()
            )
        })?;
    }

    verify_real_world_directory(&world_root)?;
    Ok(PreparedWorldDirectory {
        world_root,
        directory: None,
    })
}

#[cfg(target_os = "windows")]
fn create_world_directory_component(parent: &Path, destination: &Path) -> io::Result<()> {
    let staging_path = parent.join(format!(".rs-fabric-world-directory.{}.tmp", Uuid::new_v4()));
    fs::create_dir(&staging_path)?;
    if let Err(error) = move_directory_into_place_with_write_through(&staging_path, destination) {
        let cleanup_error = fs::remove_dir(&staging_path).err();
        return Err(cleanup_error.unwrap_or(error));
    }
    Ok(())
}

#[cfg(all(not(target_os = "windows"), not(target_os = "linux")))]
fn create_world_directory_component(_parent: &Path, destination: &Path) -> io::Result<()> {
    fs::create_dir(destination)
}

#[cfg(target_os = "windows")]
fn move_directory_into_place_with_write_through(
    staging_path: &Path,
    destination: &Path,
) -> io::Result<()> {
    use std::os::windows::ffi::OsStrExt;

    let staging_path = staging_path
        .as_os_str()
        .encode_wide()
        .chain(Some(0))
        .collect::<Vec<_>>();
    let destination = destination
        .as_os_str()
        .encode_wide()
        .chain(Some(0))
        .collect::<Vec<_>>();
    let moved = unsafe {
        windows_sys::Win32::Storage::FileSystem::MoveFileExW(
            staging_path.as_ptr(),
            destination.as_ptr(),
            windows_sys::Win32::Storage::FileSystem::MOVEFILE_WRITE_THROUGH,
        )
    };
    if moved == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn verify_real_world_directory(path: &Path) -> Result<(), String> {
    let metadata = fs::symlink_metadata(path)
        .map_err(|error| format!("cannot inspect world directory {}: {error}", path.display()))?;
    if metadata.file_type().is_symlink() || !metadata.is_dir() {
        return Err(format!(
            "world root must be a real directory: {}",
            path.display()
        ));
    }
    Ok(())
}

fn reject_symlink(path: &Path, description: &str) -> Result<(), String> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.file_type().is_symlink() => Err(format!(
            "{description} must not be a symlink: {}",
            path.display()
        )),
        Ok(metadata) if !metadata.is_file() => Err(format!(
            "{description} must be a regular file: {}",
            path.display()
        )),
        Ok(_) => Ok(()),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(error) => Err(format!(
            "cannot inspect {description} {}: {error}",
            path.display()
        )),
    }
}

fn open_legacy_lock_file(path: &Path) -> Result<File, String> {
    let mut options = OpenOptions::new();
    options.create(true).truncate(false).read(true).write(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC | libc::O_NONBLOCK);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        options.custom_flags(windows_sys::Win32::Storage::FileSystem::FILE_FLAG_OPEN_REPARSE_POINT);
    }
    let file = options.open(path).map_err(|error| {
        format!(
            "cannot open world authority lock {}: {error}",
            path.display()
        )
    })?;
    if !file
        .metadata()
        .map_err(|error| {
            format!(
                "cannot inspect world authority lock {}: {error}",
                path.display()
            )
        })?
        .is_file()
    {
        return Err(format!(
            "world authority lock must be a regular file: {}",
            path.display()
        ));
    }
    Ok(file)
}

fn absolute_lexical_path(path: &Path) -> Result<PathBuf, String> {
    let absolute_path = if path.is_absolute() {
        path.to_path_buf()
    } else {
        std::env::current_dir()
            .map_err(|error| format!("cannot resolve current directory: {error}"))?
            .join(path)
    };
    let mut normalized = PathBuf::new();
    for component in absolute_path.components() {
        match component {
            Component::RootDir => normalized.push(component.as_os_str()),
            Component::Prefix(prefix) => normalized.push(prefix.as_os_str()),
            Component::Normal(name) => normalized.push(name),
            Component::CurDir => {}
            Component::ParentDir => {
                if normalized.file_name().is_some() {
                    normalized.pop();
                }
            }
        }
    }
    if !normalized.is_absolute() {
        return Err(format!(
            "directory path is not absolute: {}",
            path.display()
        ));
    }
    Ok(normalized)
}

#[cfg(target_os = "linux")]
fn open_absolute_directory_without_symlinks(path: &Path) -> Result<File, String> {
    if !path.is_absolute() {
        return Err("directory path must be absolute".into());
    }

    let mut current_directory =
        File::open("/").map_err(|error| format!("cannot open filesystem root: {error}"))?;
    let mut component_path = PathBuf::from("/");
    for component in path.components() {
        match component {
            Component::RootDir => {}
            Component::Normal(component) => {
                let component_c = c_string(component)?;
                component_path.push(component);
                current_directory =
                    open_directory_at(&current_directory, &component_c, &component_path)?;
            }
            Component::CurDir => {}
            Component::ParentDir | Component::Prefix(_) => {
                return Err(format!(
                    "directory path contains an unsafe component: {}",
                    path.display()
                ));
            }
        }
    }
    Ok(current_directory)
}

#[cfg(target_os = "linux")]
fn same_open_directory(left_fd: i32, right_fd: i32) -> io::Result<bool> {
    let mut left = std::mem::MaybeUninit::<libc::stat>::uninit();
    let mut right = std::mem::MaybeUninit::<libc::stat>::uninit();
    // SAFETY: fstat initializes each stat structure on success and reads only
    // the supplied live descriptor numbers.
    if unsafe { libc::fstat(left_fd, left.as_mut_ptr()) } == -1 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: same as the preceding fstat for the second live descriptor.
    if unsafe { libc::fstat(right_fd, right.as_mut_ptr()) } == -1 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: both successful fstat calls initialized their structures.
    let (left, right) = unsafe { (left.assume_init(), right.assume_init()) };
    let directory_type = libc::S_IFDIR as libc::mode_t;
    let type_mask = libc::S_IFMT as libc::mode_t;
    Ok(left.st_mode & type_mask == directory_type
        && right.st_mode & type_mask == directory_type
        && left.st_dev == right.st_dev
        && left.st_ino == right.st_ino)
}

#[cfg(target_os = "linux")]
fn open_or_create_directory_at(
    parent: &File,
    name: &CString,
    display_path: &Path,
) -> Result<File, String> {
    use std::os::fd::FromRawFd;

    let flags = libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC;
    // SAFETY: `name` is NUL-terminated, `parent` is a live directory descriptor,
    // and openat returns a fresh descriptor or -1.
    let mut child_fd = unsafe { libc::openat(parent.as_raw_fd(), name.as_ptr(), flags) };
    if child_fd == -1 {
        let open_error = std::io::Error::last_os_error();
        if open_error.kind() != std::io::ErrorKind::NotFound {
            return Err(format!(
                "world path component must be a real directory without symlinks {}: {open_error}",
                display_path.display()
            ));
        }
        // SAFETY: mkdirat consumes the NUL-terminated name synchronously and
        // does not retain the pointer.
        let create_result =
            unsafe { libc::mkdirat(parent.as_raw_fd(), name.as_ptr(), 0o755 as libc::mode_t) };
        if create_result == -1 {
            let create_error = std::io::Error::last_os_error();
            if create_error.kind() != std::io::ErrorKind::AlreadyExists {
                return Err(format!(
                    "cannot create world path component {}: {create_error}",
                    display_path.display()
                ));
            }
        }
        // SAFETY: same guarantees as the first openat; O_NOFOLLOW rejects a
        // symlink that raced with directory creation.
        child_fd = unsafe { libc::openat(parent.as_raw_fd(), name.as_ptr(), flags) };
        if child_fd == -1 {
            let error = std::io::Error::last_os_error();
            return Err(format!(
                "world path component must be a real directory without symlinks {}: {error}",
                display_path.display()
            ));
        }
    }
    // SAFETY: child_fd is a fresh openat descriptor transferred exactly once.
    Ok(unsafe { File::from_raw_fd(child_fd) })
}

#[cfg(target_os = "linux")]
fn open_directory_at(parent: &File, name: &CString, display_path: &Path) -> Result<File, String> {
    use std::os::fd::FromRawFd;

    // SAFETY: `name` is NUL-terminated, `parent` is a live directory descriptor,
    // and openat returns a fresh descriptor or -1.
    let child_fd = unsafe {
        libc::openat(
            parent.as_raw_fd(),
            name.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_NOFOLLOW | libc::O_CLOEXEC,
        )
    };
    if child_fd == -1 {
        return Err(format!(
            "cannot open directory component without following symlinks {}: {}",
            display_path.display(),
            std::io::Error::last_os_error()
        ));
    }
    // SAFETY: child_fd is a fresh openat descriptor transferred exactly once.
    Ok(unsafe { File::from_raw_fd(child_fd) })
}

#[cfg(target_os = "linux")]
fn c_string(value: &std::ffi::OsStr) -> Result<CString, String> {
    CString::new(value.as_bytes())
        .map_err(|error| format!("path contains an invalid component: {error}"))
}

#[cfg(target_os = "linux")]
fn verify_and_retain_directory_authority_lock(descriptor: i32) -> Result<(), String> {
    let current_directory = CString::new(".").expect("constant has no interior NUL");
    // SAFETY: openat starts from a validated directory descriptor and opens
    // `.` as a fresh open-file description, so flock tests the parent's lock
    // without mutating the lock associated with the inherited descriptor.
    let probe_descriptor = unsafe {
        libc::openat(
            descriptor,
            current_directory.as_ptr(),
            libc::O_RDONLY | libc::O_DIRECTORY | libc::O_CLOEXEC,
        )
    };
    if probe_descriptor == -1 {
        return Err(format!(
            "cannot verify inherited world authority lease: {}",
            io::Error::last_os_error()
        ));
    }
    // SAFETY: `probe_descriptor` is a fresh openat descriptor transferred to
    // this File owner exactly once.
    let probe = unsafe { File::from_raw_fd(probe_descriptor) };
    // SAFETY: flock operates on the live directory descriptor and requests a
    // nonblocking exclusive lock for this independent open-file description.
    if unsafe { libc::flock(probe.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } == 0 {
        // SAFETY: this unlock releases only the temporary probe lock, never the
        // lock associated with the inherited open-file description.
        if unsafe { libc::flock(probe.as_raw_fd(), libc::LOCK_UN) } == -1 {
            return Err(format!(
                "cannot release temporary world authority lock probe: {}",
                io::Error::last_os_error()
            ));
        }
        return Err(
            "inherited world authority descriptor has no active exclusive directory lease".into(),
        );
    }
    let error = io::Error::last_os_error();
    if error.kind() != io::ErrorKind::WouldBlock {
        return Err(format!(
            "cannot verify inherited world authority lease: {error}"
        ));
    }

    // A contending lock proves only that some open-file description owns the
    // directory lease. Re-request the lock on the descriptor being inherited:
    // flock succeeds on the same open-file description and returns WouldBlock
    // for an independent descriptor while the real owner still holds the
    // lease. If the original owner releases concurrently after the probe, a
    // successful request transfers the lease to this descriptor before this
    // function returns, so the returned lease still retains exclusive
    // authority.
    // SAFETY: `descriptor` is the fresh duplicate owned by the caller and
    // remains open for this call. LOCK_NB prevents waiting on an unrelated
    // owner.
    if unsafe { libc::flock(descriptor, libc::LOCK_EX | libc::LOCK_NB) } == -1 {
        let error = io::Error::last_os_error();
        if error.kind() == io::ErrorKind::WouldBlock {
            return Err(
                "inherited world authority descriptor does not share the active exclusive directory lease"
                    .into(),
            );
        }
        return Err(format!(
            "cannot retain inherited world authority lease: {error}"
        ));
    }

    Ok(())
}

#[cfg(target_os = "linux")]
fn verify_directory_path_matches_file(path: &Path, directory: &File) -> Result<(), String> {
    use std::os::unix::fs::MetadataExt;

    let path_metadata = fs::symlink_metadata(path).map_err(|error| {
        format!(
            "cannot verify visible world directory {}: {error}",
            path.display()
        )
    })?;
    if path_metadata.file_type().is_symlink() || !path_metadata.is_dir() {
        return Err(format!(
            "visible world directory must be a real directory: {}",
            path.display()
        ));
    }
    let descriptor_metadata = directory
        .metadata()
        .map_err(|error| format!("cannot inspect opened world directory: {error}"))?;
    if path_metadata.dev() != descriptor_metadata.dev()
        || path_metadata.ino() != descriptor_metadata.ino()
    {
        return Err(format!(
            "visible world directory changed while authority was being prepared: {}",
            path.display()
        ));
    }
    Ok(())
}

#[cfg(not(target_os = "linux"))]
fn verify_directory_path_matches_file(_path: &Path, _directory: &File) -> Result<(), String> {
    Err("world authority directory pinning currently requires Linux".into())
}

#[cfg(target_os = "linux")]
fn directory_fd_path(directory: &File) -> Result<PathBuf, String> {
    use std::os::fd::AsRawFd;

    let path = PathBuf::from(format!("/proc/self/fd/{}", directory.as_raw_fd()));
    fs::metadata(&path)
        .map_err(|error| format!("cannot resolve pinned world directory descriptor: {error}"))?;
    Ok(path)
}

#[cfg(not(target_os = "linux"))]
fn directory_fd_path(_directory: &File) -> Result<PathBuf, String> {
    Err("world authority directory pinning currently requires Linux /proc".into())
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
struct FileIdentity(u64, u64);

#[cfg(unix)]
fn file_identity(file: &File) -> Option<FileIdentity> {
    use std::os::unix::fs::MetadataExt;

    let metadata = file.metadata().ok()?;
    Some(FileIdentity(metadata.dev(), metadata.ino()))
}

#[cfg(target_os = "windows")]
fn file_identity(file: &File) -> Option<FileIdentity> {
    use std::os::windows::io::AsRawHandle;

    let mut information = std::mem::MaybeUninit::uninit();
    let succeeded = unsafe {
        windows_sys::Win32::Storage::FileSystem::GetFileInformationByHandle(
            file.as_raw_handle() as windows_sys::Win32::Foundation::HANDLE,
            information.as_mut_ptr(),
        )
    };
    if succeeded == 0 {
        return None;
    }
    let information = unsafe { information.assume_init() };
    if information.dwFileAttributes
        & windows_sys::Win32::Storage::FileSystem::FILE_ATTRIBUTE_REPARSE_POINT
        != 0
    {
        return None;
    }
    Some(FileIdentity(
        u64::from(information.dwVolumeSerialNumber),
        (u64::from(information.nFileIndexHigh) << 32) | u64::from(information.nFileIndexLow),
    ))
}

#[cfg(not(any(unix, target_os = "windows")))]
fn file_identity(_file: &File) -> Option<FileIdentity> {
    None
}

fn load_or_create_identity(
    directory_anchor: &Path,
    world_root: &Path,
    authorized_lock_identity: Option<FileIdentity>,
) -> Result<Uuid, String> {
    load_or_create_identity_with_hooks(
        directory_anchor,
        world_root,
        authorized_lock_identity,
        sync_world_directory,
        remove_world_identity_staging_file,
    )
}

#[cfg(target_os = "linux")]
fn read_identity(directory_anchor: &Path, world_root: &Path) -> Result<Uuid, String> {
    let identity_path = directory_anchor.join(IDENTITY_FILE);
    let metadata = fs::symlink_metadata(&identity_path).map_err(|error| {
        format!(
            "cannot inspect inherited world identity at {} for {}: {error}",
            identity_path.display(),
            world_root.display()
        )
    })?;
    if metadata.file_type().is_symlink() || !metadata.is_file() {
        return Err(format!(
            "inherited world identity must be a regular file: {}",
            identity_path.display()
        ));
    }
    if metadata.len() > MAX_IDENTITY_BYTES {
        return Err(format!(
            "inherited world identity exceeds {MAX_IDENTITY_BYTES} bytes: {}",
            identity_path.display()
        ));
    }
    let bytes = read_regular_file(&identity_path, MAX_IDENTITY_BYTES, "world identity")?;
    let identity: PersistedWorldIdentity = serde_json::from_slice(&bytes).map_err(|error| {
        format!(
            "inherited world identity is invalid JSON at {}: {error}",
            identity_path.display()
        )
    })?;
    if identity.schema_version != IDENTITY_SCHEMA_VERSION {
        return Err(format!(
            "unsupported inherited world identity schema {} at {}",
            identity.schema_version,
            identity_path.display()
        ));
    }
    if identity.world_id.is_nil() {
        return Err(format!(
            "inherited world identity contains a nil UUID at {}",
            identity_path.display()
        ));
    }
    Ok(identity.world_id)
}

fn load_or_create_identity_with_hooks<S, R>(
    directory_anchor: &Path,
    world_root: &Path,
    authorized_lock_identity: Option<FileIdentity>,
    mut sync_directory: S,
    mut remove_staging_file: R,
) -> Result<Uuid, String>
where
    S: FnMut(&Path) -> io::Result<()>,
    R: FnMut(&Path) -> io::Result<()>,
{
    let identity_path = directory_anchor.join(IDENTITY_FILE);
    match fs::symlink_metadata(&identity_path) {
        Ok(metadata) => {
            if metadata.file_type().is_symlink() || !metadata.is_file() {
                return Err(format!(
                    "world identity must be a regular file: {}",
                    identity_path.display()
                ));
            }
            if metadata.len() > MAX_IDENTITY_BYTES {
                return Err(format!(
                    "world identity exceeds {MAX_IDENTITY_BYTES} bytes: {}",
                    identity_path.display()
                ));
            }
            let bytes = read_regular_file(&identity_path, MAX_IDENTITY_BYTES, "world identity")?;
            let identity: PersistedWorldIdentity =
                serde_json::from_slice(&bytes).map_err(|error| {
                    format!(
                        "world identity is invalid JSON at {}: {error}",
                        identity_path.display()
                    )
                })?;
            if identity.schema_version != IDENTITY_SCHEMA_VERSION {
                return Err(format!(
                    "unsupported world identity schema {} at {}",
                    identity.schema_version,
                    identity_path.display()
                ));
            }
            if identity.world_id.is_nil() {
                return Err(format!(
                    "world identity contains a nil UUID at {}",
                    identity_path.display()
                ));
            }
            sync_directory(directory_anchor).map_err(|error| {
                format!(
                    "cannot sync world identity directory {}: {error}",
                    directory_anchor.display()
                )
            })?;
            Ok(identity.world_id)
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            // An interrupted pre-open identity write may leave partial bytes in
            // our reserved staging namespace. Preserve them and choose a
            // different UUID; any other existing entry still fails closed.
            let entries = fs::read_dir(directory_anchor).map_err(|error| {
                format!(
                    "cannot inspect unclaimed world root {}: {error}",
                    world_root.display()
                )
            })?;
            let mut inspected_entries = 0;
            let mut reserved_staging_ids = HashSet::new();
            for entry in entries {
                if inspected_entries == MAX_UNCLAIMED_WORLD_ENTRIES {
                    return Err(format!(
                        "unclaimed world root contains more than {MAX_UNCLAIMED_WORLD_ENTRIES} entries: {}",
                        world_root.display()
                    ));
                }
                inspected_entries += 1;
                let entry = entry.map_err(|error| {
                    format!(
                        "cannot inspect an entry in world root {}: {error}",
                        world_root.display()
                    )
                })?;
                let file_name = entry.file_name();
                if file_name.to_str() == Some(AUTHORITY_LOCK_FILE) {
                    if let Some(expected_identity) = authorized_lock_identity {
                        let lock_path = entry.path();
                        let lock_file = open_legacy_lock_file(&lock_path)?;
                        if file_identity(&lock_file) != Some(expected_identity) {
                            return Err(format!(
                                "active world authority lock changed during identity initialization: {}",
                                lock_path.display()
                            ));
                        }
                        continue;
                    }
                }
                let staging_world_id = file_name.to_str().and_then(identity_staging_world_id);
                let Some(staging_world_id) = staging_world_id else {
                    return Err(format!(
                        "refusing to adopt a non-empty world without {}: {}",
                        IDENTITY_FILE,
                        world_root.display()
                    ));
                };
                let staging_path = entry.path();
                let metadata = fs::symlink_metadata(&staging_path).map_err(|error| {
                    format!(
                        "cannot inspect stale world identity staging file {}: {error}",
                        staging_path.display()
                    )
                })?;
                if metadata.file_type().is_symlink() || !metadata.is_file() {
                    return Err(format!(
                        "stale world identity staging entry must be a regular file: {}",
                        staging_path.display()
                    ));
                }
                reserved_staging_ids.insert(staging_world_id);
            }

            let identity = PersistedWorldIdentity {
                schema_version: IDENTITY_SCHEMA_VERSION,
                world_id: loop {
                    let world_id = Uuid::new_v4();
                    if !reserved_staging_ids.contains(&world_id) {
                        break world_id;
                    }
                },
            };
            let bytes = serde_json::to_vec(&identity)
                .map_err(|error| format!("cannot encode new world identity: {error}"))?;
            write_new_identity_atomically(
                directory_anchor,
                &identity_path,
                identity.world_id,
                &bytes,
                &mut sync_directory,
                &mut remove_staging_file,
            )?;
            Ok(identity.world_id)
        }
        Err(error) => Err(format!(
            "cannot inspect world identity {}: {error}",
            identity_path.display()
        )),
    }
}

fn write_new_identity_atomically<S, R>(
    directory_anchor: &Path,
    identity_path: &Path,
    world_id: Uuid,
    bytes: &[u8],
    _sync_directory: &mut S,
    remove_staging_file: &mut R,
) -> Result<(), String>
where
    S: FnMut(&Path) -> io::Result<()>,
    R: FnMut(&Path) -> io::Result<()>,
{
    let temporary_path = identity_staging_path(directory_anchor, world_id);
    let mut temporary_file = OpenOptions::new()
        .create_new(true)
        .write(true)
        .open(&temporary_path)
        .map_err(|error| {
            format!(
                "cannot create world identity staging file {}: {error}",
                temporary_path.display()
            )
        })?;
    let write_result = temporary_file
        .write_all(bytes)
        .and_then(|()| temporary_file.sync_all());
    drop(temporary_file);
    if let Err(error) = write_result {
        let _ = remove_staging_file(&temporary_path);
        return Err(format!(
            "cannot commit world identity {}: {error}",
            identity_path.display()
        ));
    }

    #[cfg(target_os = "windows")]
    if let Err(error) = move_identity_into_place_with_write_through(&temporary_path, identity_path)
    {
        let _ = remove_staging_file(&temporary_path);
        return Err(format!(
            "cannot commit world identity {}: {error}",
            identity_path.display()
        ));
    }

    #[cfg(not(target_os = "windows"))]
    {
        if let Err(error) = fs::hard_link(&temporary_path, identity_path) {
            let _ = remove_staging_file(&temporary_path);
            return Err(format!(
                "cannot commit world identity {}: {error}",
                identity_path.display()
            ));
        }

        // The identity entry must be durable before staging cleanup can fail.
        // If this sync fails, a retry sees the published identity and syncs the
        // directory again before accepting it.
        _sync_directory(directory_anchor).map_err(|error| {
            format!(
                "cannot sync world identity directory {}: {error}",
                directory_anchor.display()
            )
        })?;

        remove_staging_file(&temporary_path).map_err(|error| {
            format!(
                "cannot remove world identity staging file {}: {error}",
                temporary_path.display()
            )
        })?;
    }
    Ok(())
}

fn sync_world_directory(directory_anchor: &Path) -> io::Result<()> {
    #[cfg(target_os = "windows")]
    {
        // Windows publishes both newly-created path components and the world
        // identity with MOVEFILE_WRITE_THROUGH; directory handles are not
        // passed to FlushFileBuffers because that API does not document
        // directory handles as a supported target.
        let _ = directory_anchor;
        Ok(())
    }
    #[cfg(not(target_os = "windows"))]
    {
        File::open(directory_anchor).and_then(|directory| directory.sync_all())
    }
}

fn remove_world_identity_staging_file(path: &Path) -> io::Result<()> {
    fs::remove_file(path)
}

#[cfg(target_os = "windows")]
fn move_identity_into_place_with_write_through(
    temporary_path: &Path,
    identity_path: &Path,
) -> std::io::Result<()> {
    use std::os::windows::ffi::OsStrExt;

    let temporary_path = temporary_path
        .as_os_str()
        .encode_wide()
        .chain(Some(0))
        .collect::<Vec<_>>();
    let identity_path = identity_path
        .as_os_str()
        .encode_wide()
        .chain(Some(0))
        .collect::<Vec<_>>();
    // The staging file is in the same directory, so this is a same-volume
    // move. Omitting MOVEFILE_REPLACE_EXISTING keeps an existing identity
    // fail-closed; WRITE_THROUGH makes the committed directory entry durable.
    let moved = unsafe {
        windows_sys::Win32::Storage::FileSystem::MoveFileExW(
            temporary_path.as_ptr(),
            identity_path.as_ptr(),
            windows_sys::Win32::Storage::FileSystem::MOVEFILE_WRITE_THROUGH,
        )
    };
    if moved == 0 {
        Err(std::io::Error::last_os_error())
    } else {
        Ok(())
    }
}

fn lock_error_message(world_root: &Path, error: std::fs::TryLockError) -> String {
    match error {
        std::fs::TryLockError::WouldBlock => format!(
            "RS_FABRIC_WORLD_AUTHORITY_BUSY root={}: another process holds the world authority",
            world_root.display()
        ),
        std::fs::TryLockError::Error(error) => format!(
            "cannot acquire world directory authority lock root={}: {error}",
            world_root.display()
        ),
    }
}

#[cfg(test)]
mod tests {
    use std::{
        fs,
        path::{Path, PathBuf},
        thread,
        time::{Duration, Instant},
    };

    #[cfg(target_os = "linux")]
    use std::{
        io::{BufRead, Read, Write},
        os::fd::{AsRawFd, FromRawFd},
        process::{Command, Stdio},
    };

    use uuid::Uuid;

    use crate::test_support::TestDirectory;

    #[cfg(unix)]
    use super::prepare_world_directory;
    use super::prepare_world_root_with_hooks;
    use super::{prepare_world_root, WorldAuthorityLease, AUTHORITY_LOCK_FILE, IDENTITY_FILE};

    #[cfg(unix)]
    fn identity_staging_file_count(directory: &Path) -> usize {
        fs::read_dir(directory)
            .unwrap()
            .filter_map(Result::ok)
            .filter(|entry| {
                entry.file_name().to_str().is_some_and(|name| {
                    name.starts_with(".rs-fabric-world-identity.") && name.ends_with(".tmp")
                })
            })
            .count()
    }

    fn acquire_after_release(world_root: &Path) -> Result<WorldAuthorityLease, String> {
        // A test process launched in parallel can briefly inherit a locked
        // directory descriptor between fork and exec. The kernel correctly
        // keeps its flock until that inherited descriptor closes, so retry
        // only genuine busy results for a short bounded interval.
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

    #[test]
    fn identity_is_stable_across_exclusive_lease_reacquisition() {
        let directory = TestDirectory::new("world-authority-test");
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let first_id = first.world_id();
        assert_eq!(first.world_root(), directory.path().canonicalize().unwrap());
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        #[cfg(target_os = "linux")]
        assert!(!directory.path().join(".rs-fabric-authority.lock").exists());
        #[cfg(not(target_os = "linux"))]
        assert!(directory.path().join(AUTHORITY_LOCK_FILE).is_file());

        drop(first);
        let second = acquire_after_release(directory.path()).unwrap();
        assert_eq!(second.world_id(), first_id);
    }

    #[cfg(unix)]
    #[test]
    fn retry_syncs_identity_after_directory_sync_failed_after_publication() {
        let directory = TestDirectory::new("world-authority-test");
        let sync_calls = std::cell::Cell::new(0);
        let mut sync_directory = |path: &Path| {
            sync_calls.set(sync_calls.get() + 1);
            if sync_calls.get() == 1 {
                Err(std::io::Error::other("simulated directory sync failure"))
            } else {
                super::sync_world_directory(path)
            }
        };
        let mut remove_staging_file = |path: &Path| fs::remove_file(path);

        let first_error = super::load_or_create_identity_with_hooks(
            directory.path(),
            directory.path(),
            None,
            &mut sync_directory,
            &mut remove_staging_file,
        )
        .unwrap_err();

        assert!(first_error.contains("simulated directory sync failure"));
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        assert_eq!(identity_staging_file_count(directory.path()), 1);
        let recovered_identity = super::load_or_create_identity_with_hooks(
            directory.path(),
            directory.path(),
            None,
            &mut sync_directory,
            &mut remove_staging_file,
        )
        .unwrap();

        assert_eq!(sync_calls.get(), 2);
        assert_eq!(identity_staging_file_count(directory.path()), 1);
        let persisted_identity =
            super::load_or_create_identity(directory.path(), directory.path(), None).unwrap();
        assert_eq!(recovered_identity, persisted_identity);
    }

    #[cfg(unix)]
    #[test]
    fn retry_accepts_durable_identity_after_staging_cleanup_failed() {
        let directory = TestDirectory::new("world-authority-test");
        let sync_calls = std::cell::Cell::new(0);
        let mut sync_directory = |path: &Path| {
            sync_calls.set(sync_calls.get() + 1);
            super::sync_world_directory(path)
        };
        let mut fail_first_cleanup = true;
        let mut remove_staging_file = |path: &Path| {
            if fail_first_cleanup
                && path.file_name().is_some_and(|name| {
                    name.to_string_lossy()
                        .starts_with(".rs-fabric-world-identity.")
                })
            {
                fail_first_cleanup = false;
                Err(std::io::Error::other("simulated staging cleanup failure"))
            } else {
                fs::remove_file(path)
            }
        };

        let first_error = super::load_or_create_identity_with_hooks(
            directory.path(),
            directory.path(),
            None,
            &mut sync_directory,
            &mut remove_staging_file,
        )
        .unwrap_err();

        assert!(first_error.contains("simulated staging cleanup failure"));
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        assert_eq!(identity_staging_file_count(directory.path()), 1);
        assert_eq!(sync_calls.get(), 1);
        let recovered_identity = super::load_or_create_identity_with_hooks(
            directory.path(),
            directory.path(),
            None,
            &mut sync_directory,
            &mut remove_staging_file,
        )
        .unwrap();

        assert_eq!(sync_calls.get(), 2);
        assert_eq!(identity_staging_file_count(directory.path()), 1);
        let persisted_identity =
            super::load_or_create_identity(directory.path(), directory.path(), None).unwrap();
        assert_eq!(recovered_identity, persisted_identity);
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn windows_identity_commit_does_not_replace_an_existing_identity() {
        let directory = TestDirectory::new("world-authority-test");
        let staging = directory.path().join("identity.staged");
        let identity = directory.path().join(IDENTITY_FILE);
        fs::write(&staging, b"new identity").unwrap();
        fs::write(&identity, b"existing identity").unwrap();

        let error =
            super::move_identity_into_place_with_write_through(&staging, &identity).unwrap_err();

        assert_eq!(fs::read(&identity).unwrap(), b"existing identity");
        assert!(staging.exists());
        assert_ne!(error.kind(), std::io::ErrorKind::NotFound);
    }

    #[test]
    fn nested_world_path_is_created_component_by_component_under_the_game_directory() {
        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();

        let prepared = prepare_world_root(&game_directory, "saves/factory/world").unwrap();
        let world_root = prepared.world_root().to_path_buf();

        assert_eq!(
            world_root,
            game_directory
                .join("saves/factory/world")
                .canonicalize()
                .unwrap()
        );
        assert!(world_root.is_dir());
        let lease = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        assert!(lease.world_root().join(IDENTITY_FILE).is_file());
    }

    #[test]
    fn parent_directory_sync_failure_prevents_world_startup() {
        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let sync_calls = std::cell::Cell::new(0);

        #[cfg(target_os = "linux")]
        let preparation = prepare_world_root_with_hooks(
            &game_directory,
            "saves/factory/world",
            || {},
            |_, _| {},
            |_| {
                sync_calls.set(sync_calls.get() + 1);
                if sync_calls.get() == 2 {
                    Err(std::io::Error::other("simulated parent sync failure"))
                } else {
                    Ok(())
                }
            },
        );
        #[cfg(not(target_os = "linux"))]
        let preparation = prepare_world_root_with_hooks(
            &game_directory,
            "saves/factory/world",
            || {},
            |_, _| {},
            |_| {
                sync_calls.set(sync_calls.get() + 1);
                if sync_calls.get() == 2 {
                    Err(std::io::Error::other("simulated parent sync failure"))
                } else {
                    Ok(())
                }
            },
        );

        let mut java_start_count = 0;
        let error = match preparation {
            Ok(prepared) => {
                java_start_count += 1;
                WorldAuthorityLease::acquire_prepared(prepared)
                    .err()
                    .unwrap()
            }
            Err(error) => error,
        };
        assert_eq!(java_start_count, 0);
        assert!(error.contains("simulated parent sync failure"), "{error}");
        assert!(!game_directory
            .join("saves/factory/world")
            .join(IDENTITY_FILE)
            .exists());

        let prepared = prepare_world_root(&game_directory, "saves/factory/world").unwrap();
        let lease = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        assert!(lease.world_root().join(IDENTITY_FILE).is_file());
    }

    #[cfg(unix)]
    #[test]
    fn nested_symlink_world_path_never_creates_or_claims_data_outside_game_directory() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        let external_directory = directory.path().join("external");
        fs::create_dir(&game_directory).unwrap();
        fs::create_dir(&external_directory).unwrap();
        symlink(&external_directory, game_directory.join("link")).unwrap();

        let error = prepare_world_directory(&game_directory, "link/world").unwrap_err();

        assert!(
            error.contains("symlink") || error.contains("real directory"),
            "{error}"
        );
        assert!(!external_directory.join("world").exists());
        assert!(!external_directory
            .join("world")
            .join(IDENTITY_FILE)
            .exists());
    }

    #[test]
    fn authority_acquisition_does_not_create_an_unprepared_world_path() {
        let directory = TestDirectory::new("world-authority-test");
        let missing_world = directory.path().join("missing").join("world");

        let error = WorldAuthorityLease::acquire(&missing_world).err().unwrap();

        assert!(
            error.contains("without symlink components")
                || error.contains("cannot resolve world directory")
                || error.contains("cannot inspect world directory")
                || error.contains("No such file or directory"),
            "{error}"
        );
        assert!(!directory.path().join("missing").exists());
    }

    #[test]
    fn concurrent_world_authority_is_rejected_until_the_owner_releases_it() {
        let directory = TestDirectory::new("world-authority-test");
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();
        assert!(error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{error}");

        drop(first);
        let second = acquire_after_release(directory.path()).unwrap();
        assert_eq!(
            second.world_root(),
            directory.path().canonicalize().unwrap()
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn isolated_supervisor_worker_dies_when_parent_is_killed() {
        const HELPER_MODE_ENV: &str = "RS_FABRIC_TEST_PARENT_DEATH_HELPER";
        const WORLD_ROOT_ENV: &str = "RS_FABRIC_TEST_PARENT_DEATH_WORLD_ROOT";
        const WORKER_PID_FILE_ENV: &str = "RS_FABRIC_TEST_PARENT_DEATH_WORKER_PID_FILE";

        if std::env::var_os(HELPER_MODE_ENV).is_some() {
            let world_root = PathBuf::from(std::env::var_os(WORLD_ROOT_ENV).unwrap());
            let worker_pid_file = PathBuf::from(std::env::var_os(WORKER_PID_FILE_ENV).unwrap());
            let lease = WorldAuthorityLease::acquire(&world_root).unwrap();
            let handoff = lease.prepare_child_handoff().unwrap();
            let mut worker_command = Command::new("/bin/sleep");
            use std::os::unix::process::CommandExt;
            worker_command.process_group(0).arg("60");
            let worker = lease
                .spawn_child_with_inherited_fds_and_sigkill_on_parent_death(
                    &mut worker_command,
                    &handoff,
                    &[],
                )
                .unwrap();
            let worker_pid = worker.id() as libc::pid_t;
            let worker_process_group = unsafe { libc::getpgid(worker_pid) };
            fs::write(
                worker_pid_file,
                format!("{} {}\n", worker.id(), worker_process_group),
            )
            .unwrap();
            loop {
                thread::sleep(Duration::from_secs(1));
            }
        }

        let directory = TestDirectory::new("world-authority-parent-death-test");
        let worker_pid_file = directory.path().join("worker-process.txt");
        let test_name =
            "world_authority::tests::isolated_supervisor_worker_dies_when_parent_is_killed";
        let mut helper_command = Command::new(std::env::current_exe().unwrap());
        helper_command
            .args(["--exact", test_name])
            .env(HELPER_MODE_ENV, "1")
            .env(WORLD_ROOT_ENV, directory.path())
            .env(WORKER_PID_FILE_ENV, &worker_pid_file)
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        use std::os::unix::process::CommandExt;
        helper_command.process_group(0);
        let mut helper = helper_command.spawn().unwrap();

        let deadline = Instant::now() + Duration::from_secs(10);
        let worker_details = loop {
            if let Ok(details) = fs::read_to_string(&worker_pid_file) {
                break Some(details);
            }
            if helper.try_wait().unwrap().is_some() || Instant::now() >= deadline {
                break None;
            }
            thread::sleep(Duration::from_millis(10));
        };
        if worker_details.is_none() {
            unsafe {
                libc::kill(helper.id() as libc::pid_t, libc::SIGKILL);
            }
            let _ = helper.wait();
            panic!("isolated supervisor helper did not start its worker");
        }
        let worker_details = worker_details.unwrap();
        let mut fields = worker_details.split_whitespace();
        let worker_pid = fields.next().unwrap().parse::<libc::pid_t>().unwrap();
        let worker_process_group = fields.next().unwrap().parse::<libc::pid_t>().unwrap();

        assert_eq!(
            unsafe { libc::kill(helper.id() as libc::pid_t, libc::SIGKILL) },
            0
        );
        let helper_status = helper.wait().unwrap();
        assert_eq!(
            std::os::unix::process::ExitStatusExt::signal(&helper_status),
            Some(libc::SIGKILL)
        );

        let worker_process_is_live = || {
            let Ok(stat) = fs::read_to_string(format!("/proc/{worker_pid}/stat")) else {
                return false;
            };
            let Some(command_end) = stat.rfind(')') else {
                return true;
            };
            !matches!(stat[command_end + 2..].chars().next(), Some('Z' | 'X'))
        };
        let deadline = Instant::now() + Duration::from_secs(5);
        while worker_process_is_live() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(10));
        }
        let worker_stopped = !worker_process_is_live();
        if !worker_stopped {
            unsafe {
                libc::kill(worker_pid, libc::SIGKILL);
            }
        }
        assert!(worker_stopped, "worker survived its supervisor's death");
        assert_eq!(worker_process_group, worker_pid);

        let reacquired = WorldAuthorityLease::acquire(directory.path()).unwrap();
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn child_handoff_keeps_world_inode_and_lock_after_visible_path_is_replaced() {
        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/phase8-world").unwrap();
        let original_world = prepared.world_root().to_path_buf();
        let moved_world = game_directory.join("saves/phase8-world-original");
        let lease = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let handoff = lease.prepare_child_handoff().unwrap();
        let descriptor_number = handoff.descriptor_number();
        let child_marker = "child-authority-write.txt";
        let mut command = Command::new("/bin/sh");
        command
            .arg("-c")
            .arg(format!(
                "printf 'ready\\n'; IFS= read -r token; printf 'saved through inherited descriptor\\n' > /proc/self/fd/{descriptor_number}/{child_marker}"
            ))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped());
        let mut child = lease.spawn_child(&mut command, &handoff).unwrap();
        let mut stdout = std::io::BufReader::new(child.stdout.take().unwrap());
        let mut ready = String::new();
        stdout.read_line(&mut ready).unwrap();
        assert_eq!(ready, "ready\n");

        fs::rename(&original_world, &moved_world).unwrap();
        fs::create_dir(&original_world).unwrap();
        drop(lease);
        drop(handoff);

        let busy = WorldAuthorityLease::acquire(&moved_world).err().unwrap();
        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");

        let mut child_stdin = child.stdin.take().unwrap();
        child_stdin.write_all(b"continue\n").unwrap();
        child_stdin.flush().unwrap();
        drop(child_stdin);
        let status = child.wait().unwrap();
        assert!(status.success(), "child exited with {status}");
        assert_eq!(
            fs::read_to_string(moved_world.join(child_marker)).unwrap(),
            "saved through inherited descriptor\n"
        );
        assert!(!original_world.join(child_marker).exists());

        let reacquired = acquire_after_release(&moved_world).unwrap();
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn inherited_authority_reuses_parent_identity_without_releasing_parent_lock() {
        const AUTHORITY_FD_ENV: &str = "RS_FABRIC_TEST_INHERITED_AUTHORITY_FD";
        const READY_FD_ENV: &str = "RS_FABRIC_TEST_INHERITED_READY_FD";
        const WORLD_ROOT_ENV: &str = "RS_FABRIC_TEST_INHERITED_WORLD_ROOT";
        const WORLD_ID_ENV: &str = "RS_FABRIC_TEST_INHERITED_WORLD_ID";

        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        fs::create_dir(&game_directory).unwrap();
        let prepared = prepare_world_root(&game_directory, "saves/phase8-world").unwrap();
        let lease = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let handoff = lease.prepare_child_handoff().unwrap();
        let world_root = lease.world_root().to_path_buf();
        let world_id = lease.world_id();
        let mut ready_pipe = [0; 2];
        // SAFETY: `ready_pipe` has space for both descriptors; pipe2 creates
        // a fresh close-on-exec pipe or returns -1.
        assert_eq!(
            unsafe { libc::pipe2(ready_pipe.as_mut_ptr(), libc::O_CLOEXEC) },
            0
        );
        // SAFETY: each returned descriptor is fresh and transferred to one
        // File owner exactly once.
        let mut ready_reader = unsafe { fs::File::from_raw_fd(ready_pipe[0]) };
        let ready_writer = unsafe { fs::File::from_raw_fd(ready_pipe[1]) };

        let mut command = Command::new(std::env::current_exe().unwrap());
        command
            .arg("--exact")
            .arg("world_authority::tests::inherited_authority_child_entry")
            .env(AUTHORITY_FD_ENV, handoff.descriptor_number().to_string())
            .env(READY_FD_ENV, ready_writer.as_raw_fd().to_string())
            .env(WORLD_ROOT_ENV, &world_root)
            .env(WORLD_ID_ENV, world_id.to_string())
            .stdin(Stdio::piped())
            .stdout(Stdio::null());
        let inherited_ready_fds = [ready_writer.as_raw_fd()];
        let mut child = lease
            .spawn_child_with_inherited_fds(&mut command, &handoff, &inherited_ready_fds)
            .unwrap();
        drop(ready_writer);
        let mut ready = [0; 1];
        ready_reader.read_exact(&mut ready).unwrap();
        assert_eq!(&ready, b"R");

        drop(lease);
        drop(handoff);

        let busy = WorldAuthorityLease::acquire(&world_root).err().unwrap();
        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");

        let mut child_stdin = child.stdin.take().unwrap();
        child_stdin.write_all(b"release\n").unwrap();
        child_stdin.flush().unwrap();
        drop(child_stdin);
        let status = child.wait().unwrap();
        assert!(status.success(), "child exited with {status}");

        let reacquired = WorldAuthorityLease::acquire(&world_root).unwrap();
        drop(reacquired);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn inherited_authority_child_entry() {
        let Ok(descriptor) = std::env::var("RS_FABRIC_TEST_INHERITED_AUTHORITY_FD") else {
            return;
        };
        let ready_descriptor = std::env::var("RS_FABRIC_TEST_INHERITED_READY_FD")
            .unwrap()
            .parse::<i32>()
            .unwrap();
        let descriptor = descriptor.parse::<i32>().unwrap();
        let world_root =
            PathBuf::from(std::env::var_os("RS_FABRIC_TEST_INHERITED_WORLD_ROOT").unwrap());
        let world_id = std::env::var("RS_FABRIC_TEST_INHERITED_WORLD_ID")
            .unwrap()
            .parse::<Uuid>()
            .unwrap();

        // TestDirectory may be rooted on a persistent FUSE-backed volume.
        // Wait briefly for cross-process path metadata to become visible after
        // the parent has prepared and synced the world directory.
        let deadline = Instant::now() + Duration::from_secs(2);
        while fs::symlink_metadata(&world_root).is_err() && Instant::now() < deadline {
            thread::sleep(Duration::from_millis(5));
        }

        let inherited =
            WorldAuthorityLease::inherit_from_descriptor(descriptor, world_root, world_id).unwrap();
        // Prove the lease-owned duplicate alone retains the lock after the
        // original exec-inherited descriptor is closed.
        // SAFETY: `descriptor` is the inherited descriptor consumed by this
        // child test, and its lease-owned duplicate remains open.
        assert_eq!(unsafe { libc::close(descriptor) }, 0);

        let ready = b"R";
        // SAFETY: `ready` points to a live byte slice and the environment
        // identifies a pipe descriptor explicitly inherited by this child.
        let written = unsafe { libc::write(ready_descriptor, ready.as_ptr().cast(), ready.len()) };
        assert_eq!(written, ready.len() as isize);
        let mut release = String::new();
        std::io::stdin().read_line(&mut release).unwrap();
        assert_eq!(release.trim(), "release");
        drop(inherited);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn inherited_authority_rejects_an_independent_descriptor_while_parent_holds_lease() {
        use std::os::fd::AsRawFd;

        let directory = TestDirectory::new("world-authority-test");
        let prepared = prepare_world_root(directory.path(), "phase8-world").unwrap();
        let lease = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = lease.world_root().to_path_buf();
        let world_id = lease.world_id();
        let independent_directory = fs::File::open(&world_root).unwrap();

        let error = WorldAuthorityLease::inherit_from_descriptor(
            independent_directory.as_raw_fd(),
            world_root.clone(),
            world_id,
        )
        .err()
        .unwrap();

        assert!(
            error.contains("does not share the active exclusive directory lease"),
            "{error}"
        );
        drop(independent_directory);
        let busy = WorldAuthorityLease::acquire(&world_root).err().unwrap();
        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn inherited_authority_rejects_a_descriptor_without_an_active_parent_lease() {
        use std::os::fd::AsRawFd;

        let directory = TestDirectory::new("world-authority-test");
        let prepared = prepare_world_root(directory.path(), "phase8-world").unwrap();
        let lease = WorldAuthorityLease::acquire_prepared(prepared).unwrap();
        let world_root = lease.world_root().to_path_buf();
        let world_id = lease.world_id();
        let handoff = lease.prepare_child_handoff().unwrap();
        drop(lease);
        drop(handoff);

        let unleased_directory = fs::File::open(&world_root).unwrap();
        // Another parallel test can fork while this lease is open. The child
        // briefly retains the same open-file description until exec closes its
        // close-on-exec descriptor. Retry only that transient independent-lock
        // result; the assertion still requires the released world to report no
        // active parent lease.
        let deadline = Instant::now() + Duration::from_secs(1);
        let error = loop {
            match WorldAuthorityLease::inherit_from_descriptor(
                unleased_directory.as_raw_fd(),
                world_root.clone(),
                world_id,
            ) {
                Err(error)
                    if error.contains("does not share the active exclusive directory lease")
                        && Instant::now() < deadline =>
                {
                    thread::sleep(Duration::from_millis(1));
                }
                Err(error) => break error,
                Ok(lease) if Instant::now() < deadline => {
                    // The transient lock may have been released between the
                    // probe and the independent descriptor's lock attempt.
                    drop(lease);
                    thread::sleep(Duration::from_millis(1));
                }
                Ok(lease) => {
                    drop(lease);
                    panic!("an unleased directory descriptor acquired world authority");
                }
            }
        };

        assert!(
            error.contains("has no active exclusive directory lease"),
            "{error}"
        );
        drop(unleased_directory);
        let reacquired = WorldAuthorityLease::acquire(&world_root).unwrap();
        assert_eq!(reacquired.world_id(), world_id);
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn game_directory_symlink_swap_is_rejected_before_external_world_creation() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        let moved_game_directory = directory.path().join("game-original");
        let external_directory = directory.path().join("external");
        fs::create_dir(&game_directory).unwrap();
        fs::create_dir(&external_directory).unwrap();

        let error = prepare_world_root_with_hooks(
            &game_directory,
            "world",
            || {
                fs::rename(&game_directory, &moved_game_directory).unwrap();
                symlink(&external_directory, &game_directory).unwrap();
            },
            |_, _| {},
            |parent| parent.sync_all(),
        )
        .err()
        .unwrap();

        assert!(
            error.contains("symlink") || error.contains("securely open"),
            "{error}"
        );
        assert!(!external_directory.join("world").exists());
        assert!(!external_directory
            .join("world")
            .join(IDENTITY_FILE)
            .exists());
        assert!(!external_directory
            .join("world")
            .join(".rs-fabric-authority.lock")
            .exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn nested_world_parent_symlink_swap_is_rejected_without_external_side_effects() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("world-authority-test");
        let game_directory = directory.path().join("game");
        let world_parent = game_directory.join("saves");
        let moved_world_parent = game_directory.join("saves-original");
        let external_directory = directory.path().join("external");
        fs::create_dir_all(&world_parent).unwrap();
        fs::create_dir(&external_directory).unwrap();

        let error = prepare_world_root_with_hooks(
            &game_directory,
            "saves/world",
            || {},
            |index, _| {
                if index == 1 {
                    fs::rename(&world_parent, &moved_world_parent).unwrap();
                    symlink(&external_directory, &world_parent).unwrap();
                }
            },
            |parent| parent.sync_all(),
        )
        .err()
        .unwrap();

        assert!(
            error.contains("changed") || error.contains("visible world directory"),
            "{error}"
        );
        assert!(!external_directory.join("world").exists());
        assert!(!external_directory
            .join("world")
            .join(IDENTITY_FILE)
            .exists());
        assert!(!external_directory
            .join("world")
            .join(".rs-fabric-authority.lock")
            .exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn world_root_symlink_swap_is_rejected_before_external_identity_or_lock_creation() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("world-authority-test");
        let world_root = directory.path().join("world");
        let moved_world_root = directory.path().join("world-original");
        let external_directory = directory.path().join("external");
        fs::create_dir(&world_root).unwrap();
        fs::create_dir(&external_directory).unwrap();

        let error = WorldAuthorityLease::acquire_path_with_hook(&world_root, || {
            fs::rename(&world_root, &moved_world_root).unwrap();
            symlink(&external_directory, &world_root).unwrap();
        })
        .err()
        .unwrap();

        assert!(
            error.contains("symlink") || error.contains("without symlink"),
            "{error}"
        );
        assert!(!external_directory.join(IDENTITY_FILE).exists());
        assert!(!external_directory
            .join(".rs-fabric-authority.lock")
            .exists());
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn authority_directory_lock_survives_unlinking_a_legacy_sidecar_name() {
        let directory = TestDirectory::new("world-authority-test");
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let old_sidecar = directory.path().join(".rs-fabric-authority.lock");
        fs::write(&old_sidecar, "legacy sidecar").unwrap();
        fs::remove_file(&old_sidecar).unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();
        assert!(error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{error}");
        drop(first);
        let second = acquire_after_release(directory.path()).unwrap();
        assert_eq!(
            second.world_root(),
            directory.path().canonicalize().unwrap()
        );
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn stale_sidecar_does_not_make_an_unidentified_world_look_empty() {
        let directory = TestDirectory::new("world-authority-test");
        fs::write(directory.path().join(AUTHORITY_LOCK_FILE), b"stale lock").unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();

        assert!(
            error.contains("refusing to adopt a non-empty world"),
            "{error}"
        );
        assert!(!directory.path().join(IDENTITY_FILE).exists());
    }

    #[cfg(unix)]
    #[test]
    fn sidecar_entry_must_still_name_the_active_lock_inode_during_identity_creation() {
        let directory = TestDirectory::new("world-authority-test");
        let lock_path = directory.path().join(AUTHORITY_LOCK_FILE);
        fs::write(&lock_path, b"active lock inode").unwrap();
        let lock_file = super::open_legacy_lock_file(&lock_path).unwrap();
        let expected_identity = super::file_identity(&lock_file).unwrap();

        // Keep the original inode alive, as WorldAuthorityLease does, so the
        // filesystem cannot immediately recycle its inode number for the
        // replacement and make this identity check nondeterministic. Move its
        // name outside the scanned world root; some FUSE filesystems expose a
        // temporary unlink entry there until the final open descriptor closes.
        let displaced_lock_directory = TestDirectory::new("world-authority-test");
        fs::rename(
            &lock_path,
            displaced_lock_directory.path().join("displaced-lock"),
        )
        .unwrap();
        fs::write(&lock_path, b"replacement inode").unwrap();
        let error = super::load_or_create_identity(
            directory.path(),
            directory.path(),
            Some(expected_identity),
        )
        .unwrap_err();
        drop(lock_file);

        assert!(
            error.contains("active world authority lock changed"),
            "{error}"
        );
        assert!(!directory.path().join(IDENTITY_FILE).exists());
    }

    #[test]
    fn only_lock_contention_uses_the_busy_marker() {
        let directory = TestDirectory::new("world-authority-test");
        let busy = super::lock_error_message(directory.path(), std::fs::TryLockError::WouldBlock);
        let io_failure = super::lock_error_message(
            directory.path(),
            std::fs::TryLockError::Error(std::io::Error::other("simulated lock I/O failure")),
        );

        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");
        assert!(
            io_failure.contains("cannot acquire world directory authority lock"),
            "{io_failure}"
        );
        assert!(!io_failure.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"));
    }

    #[test]
    fn existing_unidentified_world_data_is_not_silently_adopted() {
        let directory = TestDirectory::new("world-authority-test");
        fs::write(directory.path().join("region.r.0.0"), b"world data").unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();
        assert!(
            error.contains("refusing to adopt a non-empty world"),
            "{error}"
        );
        assert!(!directory.path().join(IDENTITY_FILE).exists());
    }

    #[test]
    fn partial_identity_stage_does_not_allow_adopting_unidentified_world_data() {
        let directory = TestDirectory::new("world-authority-test");
        let staging_path = directory
            .path()
            .join(super::identity_staging_file_name(Uuid::new_v4()));
        fs::write(&staging_path, b"partial identity").unwrap();
        let world_data = directory.path().join("region.r.0.0");
        fs::write(&world_data, b"world data").unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();

        assert!(
            error.contains("refusing to adopt a non-empty world"),
            "{error}"
        );
        assert_eq!(fs::read(staging_path).unwrap(), b"partial identity");
        assert_eq!(fs::read(world_data).unwrap(), b"world data");
        assert!(!directory.path().join(IDENTITY_FILE).exists());
    }

    #[test]
    fn non_file_identity_stage_entry_is_rejected_and_preserved() {
        let directory = TestDirectory::new("world-authority-test");
        let staging_path = directory
            .path()
            .join(super::identity_staging_file_name(Uuid::new_v4()));
        fs::create_dir(&staging_path).unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();

        assert!(
            error.contains("stale world identity staging entry must be a regular file"),
            "{error}"
        );
        assert!(staging_path.is_dir());
        assert!(!directory.path().join(IDENTITY_FILE).exists());
    }

    #[cfg(unix)]
    #[test]
    fn symlink_identity_stage_entry_is_rejected_without_following_it() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new("world-authority-test");
        let external_directory = TestDirectory::new("world-authority-test");
        let external_target = external_directory.path().join("target");
        fs::write(&external_target, b"external data").unwrap();
        let staging_path = directory
            .path()
            .join(super::identity_staging_file_name(Uuid::new_v4()));
        symlink(&external_target, &staging_path).unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();

        assert!(
            error.contains("stale world identity staging entry must be a regular file"),
            "{error}"
        );
        assert!(fs::symlink_metadata(staging_path)
            .unwrap()
            .file_type()
            .is_symlink());
        assert_eq!(fs::read(external_target).unwrap(), b"external data");
        assert!(!directory.path().join(IDENTITY_FILE).exists());
    }

    #[test]
    fn corrupt_identity_is_fail_closed_without_replacing_it() {
        let directory = TestDirectory::new("world-authority-test");
        let identity = directory.path().join(IDENTITY_FILE);
        fs::write(
            &identity,
            br#"{"schema_version":2,"world_id":"00000000-0000-4000-8000-000000000000"}"#,
        )
        .unwrap();
        let original = fs::read(&identity).unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();
        assert!(
            error.contains("unsupported world identity schema"),
            "{error}"
        );
        assert_eq!(fs::read(identity).unwrap(), original);
    }

    #[test]
    fn partial_identity_staging_files_are_preserved_and_new_identity_is_published() {
        let directory = TestDirectory::new("world-authority-test");
        let mut staging_files = Vec::new();
        for _ in 0..20 {
            let staging_file = directory
                .path()
                .join(super::identity_staging_file_name(Uuid::new_v4()));
            fs::write(&staging_file, b"partial identity").unwrap();
            staging_files.push(staging_file);
        }

        let lease = WorldAuthorityLease::acquire(directory.path()).unwrap();

        assert_ne!(lease.world_id(), Uuid::nil());
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        for staging_file in staging_files {
            assert_eq!(fs::read(staging_file).unwrap(), b"partial identity");
        }
    }

    #[test]
    fn unclaimed_world_scan_accepts_4096_entries_and_rejects_4097() {
        let directory = TestDirectory::new("world-authority-test");
        let sidecar_lock_entries = usize::from(!cfg!(target_os = "linux"));
        let staging_entries_allowed = super::MAX_UNCLAIMED_WORLD_ENTRIES - sidecar_lock_entries;
        let staging_paths: Vec<_> = (1..=staging_entries_allowed)
            .map(|value| {
                directory
                    .path()
                    .join(super::identity_staging_file_name(Uuid::from_u128(
                        value as u128,
                    )))
            })
            .collect();
        for staging_path in &staging_paths {
            fs::write(staging_path, b"partial identity").unwrap();
        }

        let lease = WorldAuthorityLease::acquire(directory.path()).unwrap();
        assert_eq!(
            usize::from(directory.path().join(AUTHORITY_LOCK_FILE).exists()),
            sidecar_lock_entries
        );
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        assert_eq!(
            fs::read_dir(directory.path()).unwrap().count(),
            super::MAX_UNCLAIMED_WORLD_ENTRIES + 1
        );
        drop(lease);

        fs::remove_file(directory.path().join(IDENTITY_FILE)).unwrap();
        let overflow_staging =
            directory
                .path()
                .join(super::identity_staging_file_name(Uuid::from_u128(
                    (staging_entries_allowed + 1) as u128,
                )));
        fs::write(&overflow_staging, b"partial identity").unwrap();

        let error = acquire_after_release(directory.path()).err().unwrap();

        assert!(error.contains("more than 4096 entries"), "{error}");
        assert!(!directory.path().join(IDENTITY_FILE).exists());
        assert!(overflow_staging.is_file());
    }

    #[test]
    fn identity_retry_preserves_unrelated_staging_lookalike_data() {
        let directory = TestDirectory::new("world-authority-test");
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let world_id = first.world_id();
        drop(first);
        let unrelated_data = directory.path().join(".rs-fabric-world-identity.notes.tmp");
        fs::write(&unrelated_data, b"mod-owned data").unwrap();

        let second = acquire_after_release(directory.path()).unwrap();

        assert_eq!(second.world_id(), world_id);
        assert_eq!(fs::read(unrelated_data).unwrap(), b"mod-owned data");
    }

    #[test]
    fn identity_retry_preserves_conflicting_exact_staging_path() {
        let directory = TestDirectory::new("world-authority-test");
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let world_id = first.world_id();
        drop(first);
        let staging_file = super::identity_staging_path(directory.path(), world_id);
        fs::write(&staging_file, b"not the published identity inode").unwrap();

        let second = acquire_after_release(directory.path()).unwrap();

        assert_eq!(second.world_id(), world_id);
        assert_eq!(
            fs::read(staging_file).unwrap(),
            b"not the published identity inode"
        );
    }

    #[test]
    fn nil_world_identity_is_rejected_without_repairing_the_file() {
        let directory = TestDirectory::new("world-authority-test");
        let identity = directory.path().join(IDENTITY_FILE);
        fs::write(
            &identity,
            br#"{"schema_version":1,"world_id":"00000000-0000-0000-0000-000000000000"}"#,
        )
        .unwrap();
        let original = fs::read(&identity).unwrap();

        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();
        assert!(error.contains("nil UUID"), "{error}");
        assert_eq!(fs::read(identity).unwrap(), original);
    }
}
