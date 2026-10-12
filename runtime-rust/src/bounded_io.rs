use std::{
    fs::{File, OpenOptions},
    io::Read,
    path::Path,
};

/// Opens one regular file without following a final-component symlink, then
/// reads at most `max_bytes + 1` bytes from that same handle. Reading from the
/// opened handle makes both the type check and the size limit independent of
/// later path replacement or file growth.
pub(crate) fn read_regular_file(
    path: &Path,
    max_bytes: u64,
    description: &str,
) -> Result<Vec<u8>, String> {
    let file = open_regular_file(path, description)?;
    read_open_file_bounded(file, path, max_bytes, description)
}

pub(crate) fn open_regular_file(path: &Path, description: &str) -> Result<File, String> {
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;

        options.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = options.open(path).map_err(|error| {
        format!(
            "cannot open {description} {} without following symlinks: {error}",
            path.display()
        )
    })?;
    let metadata = file.metadata().map_err(|error| {
        format!(
            "cannot inspect opened {description} {}: {error}",
            path.display()
        )
    })?;
    if !metadata.is_file() {
        return Err(format!(
            "{description} must be a regular file: {}",
            path.display()
        ));
    }
    Ok(file)
}

fn read_open_file_bounded(
    file: File,
    path: &Path,
    max_bytes: u64,
    description: &str,
) -> Result<Vec<u8>, String> {
    let read_limit = max_bytes
        .checked_add(1)
        .ok_or_else(|| format!("{description} size limit is too large"))?;
    let mut bytes = Vec::new();
    file.take(read_limit)
        .read_to_end(&mut bytes)
        .map_err(|error| format!("cannot read {description} {}: {error}", path.display()))?;
    if bytes.len() as u64 > max_bytes {
        return Err(format!(
            "{description} exceeds {max_bytes} bytes: {}",
            path.display()
        ));
    }
    Ok(bytes)
}

#[cfg(test)]
mod tests {
    use std::{
        fs::{self, OpenOptions},
        io::Write,
        path::PathBuf,
        sync::atomic::{AtomicU64, Ordering},
        thread,
        time::Duration,
    };

    use super::{open_regular_file, read_open_file_bounded, read_regular_file};

    static NEXT_TEST_DIRECTORY: AtomicU64 = AtomicU64::new(0);

    struct TestDirectory(PathBuf);

    impl TestDirectory {
        fn new() -> Self {
            let id = NEXT_TEST_DIRECTORY.fetch_add(1, Ordering::Relaxed);
            let directory = std::env::temp_dir().join(format!(
                "rs-fabric-bounded-io-test-{}-{id}",
                std::process::id()
            ));
            fs::create_dir(&directory).unwrap();
            Self(directory)
        }

        fn path(&self) -> &PathBuf {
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
                        "cannot remove bounded-I/O test directory {}: {error}",
                        self.0.display()
                    ),
                }
            }
            panic!(
                "bounded-I/O test directory remained nonempty after bounded cleanup retries: {}",
                self.0.display()
            );
        }
    }

    #[test]
    fn accepts_the_limit_and_rejects_one_byte_over_it() {
        let directory = TestDirectory::new();
        let path = directory.path().join("input");
        fs::write(&path, b"1234").unwrap();
        assert_eq!(read_regular_file(&path, 4, "test input").unwrap(), b"1234");

        fs::write(&path, b"12345").unwrap();
        let error = read_regular_file(&path, 4, "test input").unwrap_err();
        assert!(error.contains("exceeds 4 bytes"), "{error}");
    }

    #[test]
    fn caps_reads_when_the_open_file_grows_after_the_path_was_inspected() {
        let directory = TestDirectory::new();
        let path = directory.path().join("input");
        let mut writer = OpenOptions::new()
            .create_new(true)
            .read(true)
            .write(true)
            .open(&path)
            .unwrap();
        writer.write_all(b"1234").unwrap();
        let reader = open_regular_file(&path, "test input").unwrap();
        writer.write_all(b"56789").unwrap();

        let error = read_open_file_bounded(reader, &path, 8, "test input").unwrap_err();
        assert!(error.contains("exceeds 8 bytes"), "{error}");
    }

    #[test]
    fn reads_the_opened_inode_if_the_path_is_replaced() {
        let directory = TestDirectory::new();
        let path = directory.path().join("input");
        let moved_path = directory.path().join("opened-input");
        fs::write(&path, b"old").unwrap();
        let reader = open_regular_file(&path, "test input").unwrap();
        fs::rename(&path, &moved_path).unwrap();
        fs::write(&path, b"replacement is much larger").unwrap();

        assert_eq!(
            read_open_file_bounded(reader, &path, 8, "test input").unwrap(),
            b"old"
        );
    }

    #[cfg(unix)]
    #[test]
    fn refuses_a_final_component_symlink() {
        use std::os::unix::fs::symlink;

        let directory = TestDirectory::new();
        let target = directory.path().join("target");
        let link = directory.path().join("link");
        fs::write(&target, b"content").unwrap();
        symlink(&target, &link).unwrap();

        assert!(read_regular_file(&link, 16, "test input").is_err());
    }

    #[cfg(unix)]
    #[test]
    fn refuses_a_fifo_without_waiting_for_a_writer() {
        use std::{ffi::CString, os::unix::ffi::OsStrExt, time::Instant};

        let directory = TestDirectory::new();
        let fifo = directory.path().join("input");
        let fifo_path = CString::new(fifo.as_os_str().as_bytes()).unwrap();
        // SAFETY: `fifo_path` is a valid NUL-terminated path and mkfifo does
        // not retain the pointer after returning.
        let result = unsafe { libc::mkfifo(fifo_path.as_ptr(), 0o600) };
        assert_eq!(
            result,
            0,
            "cannot create FIFO fixture: {}",
            std::io::Error::last_os_error()
        );

        let started = Instant::now();
        let error = read_regular_file(&fifo, 16, "test input").unwrap_err();
        assert!(error.contains("regular file"), "{error}");
        assert!(
            started.elapsed() < Duration::from_secs(1),
            "opening a FIFO without a writer blocked"
        );
    }
}
