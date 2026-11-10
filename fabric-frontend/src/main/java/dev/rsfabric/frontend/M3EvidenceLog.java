package dev.rsfabric.frontend;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Emits one bounded M3 evidence marker with a single byte-array write. */
public final class M3EvidenceLog {
    private M3EvidenceLog() {}

    public static void printLine(String format, Object... arguments) {
        String message = String.format(Locale.ROOT, format, arguments);
        if (message.indexOf('\n') >= 0 || message.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("M3 evidence marker must contain exactly one line");
        }
        byte[] line = (message + "\n").getBytes(StandardCharsets.UTF_8);
        PrintStream output = System.out;
        synchronized (output) {
            // Rust and Java share stdout in the embedded server. Keeping a
            // marker below PIPE_BUF and writing it as one byte array prevents
            // their independent formatters from splicing markers together.
            output.write(line, 0, line.length);
            output.flush();
        }
    }
}
