package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Wiring checks for the stdio fix: the probe mod installs the line-atomic streams before it writes any marker,
 * and install() replaces both standard streams. Source-level, because a behavioural check would have to swap the
 * test JVM's own System.out and System.err.
 */
final class M3AtomicStdioWiringTest {
    private static String source(String name) throws IOException {
        return Files.readString(Path.of("src/main/java/dev/rsfabric/frontend/" + name + ".java"));
    }

    @Test
    void probeModInstallsTheLineAtomicStreamsBeforeItWritesAMarker() throws IOException {
        String probe = source("FrontendProbeMod");
        int install = probe.indexOf("M3AtomicLineStdio.install();");
        assertTrue(install >= 0, "FrontendProbeMod must call M3AtomicLineStdio.install()");
        int firstMarker = probe.indexOf("System.out.");
        assertTrue(firstMarker < 0 || install < firstMarker, "install() must precede the first marker write");
    }

    @Test
    void installReplacesBothStandardStreams() throws IOException {
        String atomic = source("M3AtomicLineStdio");
        assertTrue(
                atomic.contains("System.setOut(lineAtomic(new FileOutputStream(FileDescriptor.out)));"),
                "install() must replace System.out");
        assertTrue(
                atomic.contains("System.setErr(lineAtomic(new FileOutputStream(FileDescriptor.err)));"),
                "install() must replace System.err");
    }
}
