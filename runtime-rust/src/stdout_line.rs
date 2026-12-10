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
    // Unlike `println!`, a failed write is not turned into a panic: a closed stdout has
    // no other channel to report it, and the marker is already lost either way.
    let _ = write_line_to(&mut io::stdout().lock(), arguments);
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

    fn write_marker_lines(recorder: &CallRecorder, writer: &str) {
        for sequence in 0..500 {
            let mut sink = recorder;
            let payload = "x".repeat(300);
            let _ = write_line_to(
                &mut sink,
                format_args!("RS_FABRIC_TEST_MARKER writer={writer} sequence={sequence} {payload}"),
            );
        }
    }

    #[test]
    fn two_writers_interleave_only_between_whole_lines() {
        let recorder = CallRecorder::default();
        std::thread::scope(|scope| {
            scope.spawn(|| write_marker_lines(&recorder, "rust-a"));
            scope.spawn(|| write_marker_lines(&recorder, "rust-b"));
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

    /// Both crate roots must define the `println!` override that routes here (the #491 wiring). A behavioural
    /// test cannot read the process's stdout, so this checks the two definitions directly.
    #[test]
    fn both_crate_roots_route_println_through_the_one_write_line_writer() {
        for (root, source) in [
            ("lib.rs", include_str!("lib.rs")),
            ("main.rs", include_str!("main.rs")),
        ] {
            assert!(
                source.contains("macro_rules! println {"),
                "{root} must define the crate's println! override"
            );
            assert!(
                source.contains("write_line(format_args!("),
                "{root}'s println! must route through write_line"
            );
        }
    }
}
