mod test_directory;

pub(crate) use test_directory::TestDirectory;

#[cfg(test)]
mod tests {
    use std::{fs, io, panic::AssertUnwindSafe, path::Path};

    use super::{test_directory::write_cleanup_error, TestDirectory};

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
            let _ = write_cleanup_error(&mut BrokenPipeWriter, Path::new("test-fixture"), &error);
        }));

        assert!(result.is_ok());
    }
}
