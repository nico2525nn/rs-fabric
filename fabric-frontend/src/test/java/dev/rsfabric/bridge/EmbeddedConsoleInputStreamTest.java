package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

final class EmbeddedConsoleInputStreamTest {
    @Test
    void holdsReadsUntilCloseThenReturnsEndOfInput() throws InterruptedException {
        EmbeddedConsoleInputStream input = new EmbeddedConsoleInputStream();
        CountDownLatch readStarted = new CountDownLatch(1);
        AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);
        AtomicReference<IOException> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            readStarted.countDown();
            try {
                result.set(input.read());
            } catch (IOException error) {
                failure.set(error);
            }
        });
        reader.setDaemon(true);
        reader.start();

        assertTrue(readStarted.await(1, TimeUnit.SECONDS));
        reader.join(50);
        assertTrue(reader.isAlive(), "embedded console input must not consume or close host stdin");

        input.close();
        reader.join(1_000);

        assertFalse(reader.isAlive(), "closing embedded console input must release its reader");
        assertNull(failure.get());
        assertEquals(-1, result.get());
    }

    @Test
    void bulkReadsFollowInputStreamEndOfFileRules() throws IOException {
        EmbeddedConsoleInputStream input = new EmbeddedConsoleInputStream();
        byte[] bytes = new byte[4];

        assertEquals(0, input.read(bytes, 0, 0));
        input.close();
        assertEquals(-1, input.read(bytes, 0, bytes.length));
        assertEquals(-1, input.read());
    }
}
