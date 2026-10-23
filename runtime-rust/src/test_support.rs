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

fn write_cleanup_error(writer: &mut impl Write, path: &Path, error: &io::Error) -> io::Result<()> {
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

#[cfg(test)]
mod tests {
    use std::{fs, io, panic::AssertUnwindSafe, path::Path};

    use super::TestDirectory;

    struct BrokenPipeWriter;

    impl io::Write for BrokenPipeWriter {
        fn write(&mut self, _buffer: &[u8]) -> io::Result<usize> {
            Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "simulated unavailable stderr",
            ))
        }

        fn flush(&mut self) -> io::Result<()> {
            Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "simulated unavailable stderr",
            ))
        }
    }

    #[test]
    fn removes_directory_after_normal_scope_exit() {
        let directory = TestDirectory::new("test-support-normal-exit");
        let path = directory.path().to_path_buf();
        assert!(path.is_dir());

        drop(directory);

        assert!(!path.exists());
    }

    #[test]
    fn removes_directory_during_unwinding() {
        let mut path = None;
        let result = std::panic::catch_unwind(AssertUnwindSafe(|| {
            let directory = TestDirectory::new("test-support-unwind");
            fs::write(directory.join("fixture"), b"test").unwrap();
            path = Some(directory.path().to_path_buf());
            panic!("exercise test-directory cleanup during unwinding");
        }));

        assert!(result.is_err());
        assert!(!path.unwrap().exists());
    }

    #[test]
    fn cleanup_error_reporting_does_not_panic_when_stderr_write_fails() {
        let error = io::Error::other("simulated cleanup failure");
        let result = std::panic::catch_unwind(AssertUnwindSafe(|| {
            let _ = super::write_cleanup_error(
                &mut BrokenPipeWriter,
                Path::new("test-fixture"),
                &error,
            );
        }));

        assert!(result.is_ok());
    }
}
