package dev.rsfabric.frontend;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;

/**
 * Makes each stdout and stderr line a single write call.
 *
 * <p>The embedded Rust runtime writes its markers to the same file descriptors. The JDK's console
 * stream passes a printf through a 128-byte buffer, so a Rust line can land inside a Java marker.
 * This stream holds bytes until a newline and then writes every complete line in one call. A
 * partial line stays buffered until its newline; it is not written on flush.
 */
public final class M3AtomicLineStdio {
    private static final int MAX_PENDING_BYTES = 64 * 1024;

    private M3AtomicLineStdio() {}

    /** Replaces the process's standard streams. Call once, before the M3 markers are written. */
    public static void install() {
        System.setOut(lineAtomic(new FileOutputStream(FileDescriptor.out)));
        System.setErr(lineAtomic(new FileOutputStream(FileDescriptor.err)));
    }

    static PrintStream lineAtomic(OutputStream sink) {
        return new PrintStream(new LineAtomicStream(sink), true, Charset.defaultCharset());
    }

    static final class LineAtomicStream extends OutputStream {
        private final OutputStream sink;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        LineAtomicStream(OutputStream sink) {
            this.sink = sink;
        }

        @Override
        public synchronized void write(int value) throws IOException {
            write(new byte[] {(byte) value}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            int end = offset + length;
            int lastNewline = end - 1;
            while (lastNewline >= offset && bytes[lastNewline] != '\n') {
                lastNewline--;
            }
            if (lastNewline < offset) {
                pending.write(bytes, offset, length);
            } else {
                pending.write(bytes, offset, lastNewline + 1 - offset);
                emit();
                pending.write(bytes, lastNewline + 1, end - lastNewline - 1);
            }
            if (pending.size() >= MAX_PENDING_BYTES) {
                emit();
            }
        }

        /**
         * A PrintStream with autoflush calls this after every byte-array write, so it must not emit a
         * partial line; complete lines were already written when their newline arrived.
         */
        @Override
        public synchronized void flush() throws IOException {
            sink.flush();
        }

        private void emit() throws IOException {
            if (pending.size() > 0) {
                pending.writeTo(sink);
                pending.reset();
            }
        }
    }
}
