package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.OutputStream;
import java.io.PrintStream;

import org.junit.jupiter.api.Test;

final class WorldAuthorityKnotPostMixinTransformerTest {
    @Test
    void nullDiagnosticStillTerminatesAndReturnsMalformedBytes() {
        int[] haltStatus = {-1};

        byte[] replacement = WorldAuthorityKnotPostMixinTransformer.failClosed(
                "pinned hook boundary changed",
                null,
                status -> haltStatus[0] = status);

        assertEquals(86, haltStatus[0]);
        assertArrayEquals(new byte[] {0}, replacement);
    }

    @Test
    void throwingDiagnosticStillTerminatesAndReturnsMalformedBytes() {
        int[] haltStatus = {-1};
        PrintStream diagnostic = new PrintStream(OutputStream.nullOutputStream()) {
            @Override
            public void println(String value) {
                throw new IllegalStateException("diagnostic stream failed");
            }
        };

        byte[] replacement = WorldAuthorityKnotPostMixinTransformer.failClosed(
                "pinned hook boundary changed",
                diagnostic,
                status -> haltStatus[0] = status);

        assertEquals(86, haltStatus[0]);
        assertArrayEquals(new byte[] {0}, replacement);
    }

    @Test
    void deniedTerminationStillReturnsMalformedBytes() {
        byte[] replacement = WorldAuthorityKnotPostMixinTransformer.failClosed(
                "pinned hook boundary changed",
                null,
                status -> {
                    throw new SecurityException("process termination was denied");
                });

        assertArrayEquals(new byte[] {0}, replacement);
    }
}
