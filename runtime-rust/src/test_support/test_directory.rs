use std::{
    fs,
    io::{self, Write},
    ops::Deref,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    thread,
    time::Duration,
};
use uuid::Uuid;

static NEXT_TEST_DIRECTORY: AtomicU64 = AtomicU64::new(0);

/// Owns one uniquely named test directory and removes it on every exit path.
pub(crate) struct TestDirectory(PathBuf);

impl TestDirectory {
    pub(crate) fn new(prefix: &str) -> Self {
        Self::new_in(&std::env::temp_dir(), prefix)
    }

    pub(crate) fn new_in(parent: &Path, prefix: &str) -> Self {
        assert!(
            !prefix.is_empty()
                && prefix
                    .bytes()
                    .all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'-'),
            "test-directory prefix must be lowercase ASCII"
        );

        let id = NEXT_TEST_DIRECTORY.fetch_add(1, Ordering::Relaxed);
        let path = parent.join(format!(
            "rs-fabric-{prefix}-{}-{}-{id}",
            std::process::id(),
            Uuid::new_v4()
        ));
        fs::create_dir(&path).unwrap_or_else(|error| {
            panic!("cannot create test directory {}: {error}", path.display())
        });
        Self(path)
    }

    pub(crate) fn path(&self) -> &Path {
        &self.0
    }
}

pub(super) fn write_cleanup_error(
    writer: &mut impl Write,
    path: &Path,
    error: &io::Error,
) -> io::Result<()> {
    writeln!(
        writer,
        "cannot remove test directory {}: {error}",
        path.display()
    )
}

impl Deref for TestDirectory {
    type Target = Path;

    fn deref(&self) -> &Self::Target {
        self.path()
    }
}

impl AsRef<Path> for TestDirectory {
    fn as_ref(&self) -> &Path {
        self.path()
    }
}

impl Drop for TestDirectory {
    fn drop(&mut self) {
        let mut retry = 0;
        loop {
            match fs::remove_dir_all(&self.0) {
                Ok(()) => return,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => return,
                Err(error)
                    if error.kind() == std::io::ErrorKind::DirectoryNotEmpty && retry < 4 =>
                {
                    // Persistent test TMPDIRs may be FUSE-backed, where recently removed entries
                    // can remain visible briefly. Retry this specific transient cleanup failure.
                    retry += 1;
                    thread::sleep(Duration::from_millis(20));
                }
                Err(error) if thread::panicking() => {
                    let _ = write_cleanup_error(&mut io::stderr().lock(), &self.0, &error);
                    return;
                }
                Err(error) => panic!("cannot remove test directory {}: {error}", self.0.display()),
            }
        }
    }
}
