use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

const IDENTITY_FILE: &str = ".rs-fabric-world-identity.json";
const AUTHORITY_LOCK_FILE: &str = ".rs-fabric-authority.lock";
const IDENTITY_SCHEMA_VERSION: u32 = 1;
const MAX_IDENTITY_BYTES: u64 = 4096;
const MAX_IDENTITY_STAGING_FILES: usize = 16;

/// An exclusive lease on one canonical world root.
///
/// The advisory file lock is held for this value's lifetime. Its lock file is
/// intentionally persistent: deleting a locked inode can let another process
/// lock a replacement inode while this process still owns the original one.
pub struct WorldAuthorityLease {
    world_root: PathBuf,
    world_id: Uuid,
    _lock_file: File,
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
    /// A world identity is created only for an empty directory. Existing world
    /// data without an identity is rejected so a path typo or legacy world is
    /// never silently adopted as a different authority domain.
    pub fn acquire(world_root: &Path) -> Result<Self, String> {
        if world_root.exists() {
            let metadata = fs::symlink_metadata(world_root).map_err(|error| {
                format!(
                    "cannot inspect world root {}: {error}",
                    world_root.display()
                )
            })?;
            if metadata.file_type().is_symlink() || !metadata.is_dir() {
                return Err(format!(
                    "world root must be a real directory, got {}",
                    world_root.display()
                ));
            }
        } else {
            fs::create_dir_all(world_root).map_err(|error| {
                format!("cannot create world root {}: {error}", world_root.display())
            })?;
        }

        let world_root = world_root.canonicalize().map_err(|error| {
            format!(
                "cannot resolve world root {}: {error}",
                world_root.display()
            )
        })?;
        let lock_path = world_root.join(AUTHORITY_LOCK_FILE);
        reject_symlink(&lock_path, "world authority lock")?;
        let mut lock_file = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(&lock_path)
            .map_err(|error| {
                format!(
                    "cannot open world authority lock {}: {error}",
                    lock_path.display()
                )
            })?;
        lock_file
            .try_lock()
            .map_err(|error| lock_error_message(&world_root, &lock_path, error))?;

        let world_id = load_or_create_identity(&world_root)?;
        lock_file
            .set_len(0)
            .and_then(|()| writeln!(lock_file, "pid={} world_id={world_id}", std::process::id()))
            .and_then(|()| lock_file.sync_all())
            .map_err(|error| {
                format!(
                    "cannot persist world authority owner in {}: {error}",
                    lock_path.display()
                )
            })?;

        Ok(Self {
            world_root,
            world_id,
            _lock_file: lock_file,
        })
    }

    pub fn world_root(&self) -> &Path {
        &self.world_root
    }

    pub fn world_id(&self) -> Uuid {
        self.world_id
    }
}

fn load_or_create_identity(world_root: &Path) -> Result<Uuid, String> {
    let identity_path = world_root.join(IDENTITY_FILE);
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
            let mut bytes = Vec::with_capacity(metadata.len() as usize);
            File::open(&identity_path)
                .and_then(|file| file.take(MAX_IDENTITY_BYTES + 1).read_to_end(&mut bytes))
                .map_err(|error| {
                    format!(
                        "cannot read world identity {}: {error}",
                        identity_path.display()
                    )
                })?;
            if bytes.len() as u64 > MAX_IDENTITY_BYTES {
                return Err(format!(
                    "world identity exceeds {MAX_IDENTITY_BYTES} bytes: {}",
                    identity_path.display()
                ));
            }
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
            Ok(identity.world_id)
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            let entries = fs::read_dir(world_root).map_err(|error| {
                format!(
                    "cannot inspect unclaimed world root {}: {error}",
                    world_root.display()
                )
            })?;
            let mut stale_staging_files = Vec::new();
            for entry in entries {
                let entry = entry.map_err(|error| {
                    format!(
                        "cannot inspect an entry in world root {}: {error}",
                        world_root.display()
                    )
                })?;
                let file_name = entry.file_name();
                if file_name == AUTHORITY_LOCK_FILE {
                    continue;
                }
                let is_staging_file = file_name.to_str().is_some_and(|name| {
                    name.starts_with(".rs-fabric-world-identity.") && name.ends_with(".tmp")
                });
                if !is_staging_file || stale_staging_files.len() == MAX_IDENTITY_STAGING_FILES {
                    return Err(format!(
                        "refusing to adopt a non-empty world without {}: {}",
                        IDENTITY_FILE,
                        world_root.display()
                    ));
                }
                let metadata = fs::symlink_metadata(entry.path()).map_err(|error| {
                    format!(
                        "cannot inspect stale world identity staging file {}: {error}",
                        entry.path().display()
                    )
                })?;
                if metadata.file_type().is_symlink() || !metadata.is_file() {
                    return Err(format!(
                        "stale world identity staging entry must be a regular file: {}",
                        entry.path().display()
                    ));
                }
                stale_staging_files.push(entry.path());
            }
            for stale_staging_file in stale_staging_files {
                fs::remove_file(&stale_staging_file).map_err(|error| {
                    format!(
                        "cannot remove stale world identity staging file {}: {error}",
                        stale_staging_file.display()
                    )
                })?;
            }

            let identity = PersistedWorldIdentity {
                schema_version: IDENTITY_SCHEMA_VERSION,
                world_id: Uuid::new_v4(),
            };
            let bytes = serde_json::to_vec(&identity)
                .map_err(|error| format!("cannot encode new world identity: {error}"))?;
            write_new_identity_atomically(&world_root, &identity_path, &bytes)?;
            Ok(identity.world_id)
        }
        Err(error) => Err(format!(
            "cannot inspect world identity {}: {error}",
            identity_path.display()
        )),
    }
}

fn write_new_identity_atomically(
    world_root: &Path,
    identity_path: &Path,
    bytes: &[u8],
) -> Result<(), String> {
    let temporary_path =
        world_root.join(format!(".rs-fabric-world-identity.{}.tmp", Uuid::new_v4()));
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
        .and_then(|()| temporary_file.sync_all())
        .and_then(|()| fs::rename(&temporary_path, identity_path))
        .and_then(|()| File::open(world_root)?.sync_all());
    if let Err(error) = write_result {
        let _ = fs::remove_file(&temporary_path);
        return Err(format!(
            "cannot commit world identity {}: {error}",
            identity_path.display()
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

fn lock_error_message(world_root: &Path, lock_path: &Path, error: std::fs::TryLockError) -> String {
    match error {
        std::fs::TryLockError::WouldBlock => format!(
            "RS_FABRIC_WORLD_AUTHORITY_BUSY root={} lock={}: another process holds the world authority",
            world_root.display(),
            lock_path.display()
        ),
        std::fs::TryLockError::Error(error) => format!(
            "cannot acquire world authority lock root={} lock={}: {error}",
            world_root.display(),
            lock_path.display()
        ),
    }
}

#[cfg(test)]
mod tests {
    use std::{
        fs,
        path::{Path, PathBuf},
        sync::atomic::{AtomicU64, Ordering},
    };

    use uuid::Uuid;

    use super::{WorldAuthorityLease, AUTHORITY_LOCK_FILE, IDENTITY_FILE};

    static NEXT_TEST_DIRECTORY: AtomicU64 = AtomicU64::new(0);

    struct TestDirectory(PathBuf);

    impl TestDirectory {
        fn new() -> Self {
            let id = NEXT_TEST_DIRECTORY.fetch_add(1, Ordering::Relaxed);
            let directory = std::env::temp_dir().join(format!(
                "rs-fabric-world-authority-test-{}-{id}",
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
            fs::remove_dir_all(&self.0).unwrap();
        }
    }

    #[test]
    fn identity_is_stable_across_exclusive_lease_reacquisition() {
        let directory = TestDirectory::new();
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let first_id = first.world_id();
        assert_eq!(first.world_root(), directory.path().canonicalize().unwrap());
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        assert!(directory.path().join(AUTHORITY_LOCK_FILE).is_file());

        drop(first);
        let second = WorldAuthorityLease::acquire(directory.path()).unwrap();
        assert_eq!(second.world_id(), first_id);
    }

    #[test]
    fn concurrent_world_authority_is_rejected_until_the_owner_releases_it() {
        let directory = TestDirectory::new();
        let first = WorldAuthorityLease::acquire(directory.path()).unwrap();
        let error = WorldAuthorityLease::acquire(directory.path())
            .err()
            .unwrap();
        assert!(error.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{error}");

        drop(first);
        assert!(WorldAuthorityLease::acquire(directory.path()).is_ok());
    }

    #[test]
    fn only_lock_contention_uses_the_busy_marker() {
        let directory = TestDirectory::new();
        let lock_path = directory.path().join(AUTHORITY_LOCK_FILE);
        let busy = super::lock_error_message(
            directory.path(),
            &lock_path,
            std::fs::TryLockError::WouldBlock,
        );
        let io_failure = super::lock_error_message(
            directory.path(),
            &lock_path,
            std::fs::TryLockError::Error(std::io::Error::other("simulated lock I/O failure")),
        );

        assert!(busy.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"), "{busy}");
        assert!(
            io_failure.contains("cannot acquire world authority lock"),
            "{io_failure}"
        );
        assert!(!io_failure.contains("RS_FABRIC_WORLD_AUTHORITY_BUSY"));
    }

    #[test]
    fn existing_unidentified_world_data_is_not_silently_adopted() {
        let directory = TestDirectory::new();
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
    fn corrupt_identity_is_fail_closed_without_replacing_it() {
        let directory = TestDirectory::new();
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
    fn incomplete_identity_staging_file_is_removed_before_safe_retry() {
        let directory = TestDirectory::new();
        let staging_file = directory
            .path()
            .join(".rs-fabric-world-identity.00000000-0000-4000-8000-000000000000.tmp");
        fs::write(&staging_file, b"partial identity").unwrap();

        let lease = WorldAuthorityLease::acquire(directory.path()).unwrap();
        assert!(!staging_file.exists());
        assert!(directory.path().join(IDENTITY_FILE).is_file());
        assert_ne!(lease.world_id(), Uuid::nil());
    }

    #[test]
    fn nil_world_identity_is_rejected_without_repairing_the_file() {
        let directory = TestDirectory::new();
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
