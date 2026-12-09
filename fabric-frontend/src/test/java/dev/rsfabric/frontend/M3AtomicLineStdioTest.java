package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class M3AtomicLineStdioTest {
    private static final String MARKER = "RS_FABRIC_M3_TEST_MARKER";

    /** Records each write call as one chunk, so a line split across calls shows up as several chunks. */
    private static final class CallRecorder extends OutputStream {
        private final List<String> chunks = new ArrayList<>();

        @Override
        public synchronized void write(int value) {
            chunks.add(new String(new byte[] {(byte) value}, StandardCharsets.UTF_8));
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            chunks.add(new String(bytes, offset, length, StandardCharsets.UTF_8));
        }

        synchronized List<String> chunks() {
            return new ArrayList<>(chunks);
        }
    }

    @Test
    void everyWriteToTheSinkIsOneWholeLineWhenTwoWritersInterleave() throws InterruptedException {
        CallRecorder sink = new CallRecorder();
        PrintStream out = M3AtomicLineStdio.lineAtomic(sink);
        String payload = "x".repeat(300);
        Thread[] writers = new Thread[2];
        for (int writer = 0; writer < writers.length; writer++) {
            int identity = writer;
            writers[writer] = new Thread(() -> {
                for (int sequence = 0; sequence < 1_000; sequence++) {
                    out.printf("%s writer=%d sequence=%d %s%n", MARKER, identity, sequence, payload);
                }
            });
            writers[writer].start();
        }
        for (Thread writer : writers) {
            writer.join();
        }
        out.flush();

        List<String> chunks = sink.chunks();
        assertEquals(2_000, chunks.size(), "one write call per printed line");
        for (String chunk : chunks) {
            assertTrue(chunk.startsWith(MARKER + " writer="), chunk);
            assertEquals(1, chunk.chars().filter(character -> character == '\n').count(), chunk);
            assertTrue(chunk.endsWith(payload + "\n"), chunk);
        }
    }

    @Test
    void aPartialLineIsHeldUntilItsNewline() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintStream out = M3AtomicLineStdio.lineAtomic(sink);
        out.print("partial ");
        out.flush();
        assertEquals(0, sink.size());
        out.print("line\n");
        assertEquals("partial line\n", sink.toString(StandardCharsets.UTF_8));
        out.print("tail");
        out.flush();
        assertEquals("partial line\n", sink.toString(StandardCharsets.UTF_8));
    }
}
