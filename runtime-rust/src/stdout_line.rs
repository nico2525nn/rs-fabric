//! One write per stdout line.
//!
//! The runtime and the embedded JVM write to the same file descriptor. std's `println!`
//! can issue a write for the line's content and a second write for its newline, so a line
//! from the other writer can land between them. `write_line` formats the whole line,
//! newline included, and hands it to the locked stdout in one `write_all`. The crate's
//! `println!` routes here (see `lib.rs` and `main.rs`).

use std::fmt::{self, Write as _};
use std::io::{self, Write};

#[doc(hidden)]
pub fn write_line(arguments: fmt::Arguments<'_>) {
    let mut stdout = io::stdout().lock();
    if let Err(error) = write_line_to(&mut stdout, arguments) {
        // Match `println!`, which also fails on a closed or broken stdout.
        panic!("failed printing to stdout: {error}");
    }
}

fn write_line_to(out: &mut impl Write, arguments: fmt::Arguments<'_>) -> io::Result<()> {
    let mut line = String::new();
    // Formatting into a String cannot fail.
    let _ = line.write_fmt(arguments);
    line.push('\n');
    out.write_all(line.as_bytes())
}

#[cfg(test)]
mod tests {
    use std::io::{self, Write};
    use std::sync::Mutex;

    use super::write_line_to;

    /// Records every `write` call as one entry, so a split line shows up as two entries.
    #[derive(Default)]
    struct CallRecorder(Mutex<Vec<Vec<u8>>>);

    impl Write for &CallRecorder {
        fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
            self.0.lock().map_or(Ok(0), |mut calls| {
                calls.push(bytes.to_vec());
                Ok(bytes.len())
            })
        }

        fn flush(&mut self) -> io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn two_writers_interleave_only_between_whole_lines() {
        let recorder = CallRecorder::default();
        std::thread::scope(|scope| {
            for writer in ["rust-a", "rust-b"] {
                let recorder = &recorder;
                scope.spawn(move || {
                    for sequence in 0..500 {
                        let mut sink = recorder;
                        write_line_to(
                            &mut sink,
                            format_args!(
                                "RS_FABRIC_TEST_MARKER writer={writer} sequence={sequence} {}",
                                "x".repeat(300)
                            ),
                        )
                        .expect("recording sink cannot fail");
                    }
                });
            }
        });
        let calls = recorder
            .0
            .into_inner()
            .expect("recorder lock is not poisoned");
        assert_eq!(calls.len(), 1000);
        for call in calls {
            let text = String::from_utf8(call).expect("marker lines are UTF-8");
            assert!(
                text.starts_with("RS_FABRIC_TEST_MARKER writer=rust-"),
                "{text}"
            );
            assert_eq!(text.matches('\n').count(), 1, "{text:?}");
            assert!(text.ends_with("x\n"), "{text:?}");
        }
    }
}
