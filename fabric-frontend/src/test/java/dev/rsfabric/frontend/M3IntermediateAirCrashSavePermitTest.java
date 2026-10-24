package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3IntermediateAirCrashSavePermitTest {
    private static final String PROPERTY = "rsfabric.m3.crashAfterFabricIntermediateAirRegionWrite";

    @Test
    void permitIsOneShotAndBoundToTheExactServerWorldAndChunk() {
        Object server = new Object();
        Object world = new Object();
        Object other = new Object();
        long chunkPos = -4L;

        withProbeEnabled(() -> {
            assertTrue(M3ChunkSerializerRegionWriteCrashProbe.saveIntermediateAirChunkForCrashProbe(
                    server,
                    world,
                    chunkPos,
                    () -> {
                        assertFalse(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                other, world, chunkPos));
                        assertFalse(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                server, other, chunkPos));
                        assertFalse(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                server, world, chunkPos + 1));
                        assertTrue(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                server, world, chunkPos));
                        assertFalse(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                server, world, chunkPos));
                        return true;
                    }));
            assertFalse(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                    server, world, chunkPos));
        });
    }

    @Test
    void failedSaveAlwaysRemovesTheScopedPermit() {
        Object server = new Object();
        Object world = new Object();
        long chunkPos = 19L;
        IllegalStateException failure = new IllegalStateException("injected save failure");

        withProbeEnabled(() -> {
            assertSame(failure, assertThrows(
                    IllegalStateException.class,
                    () -> M3ChunkSerializerRegionWriteCrashProbe.saveIntermediateAirChunkForCrashProbe(
                            server,
                            world,
                            chunkPos,
                            () -> {
                                assertTrue(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                        server, world, chunkPos));
                                throw failure;
                            })));
            assertFalse(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                    server, world, chunkPos));
        });
    }

    @Test
    void permitBypassesOnlyTheExactPendingTickHoldAndOnlyInsideItsScope() {
        Object server = new Object();
        Object world = new Object();
        long chunkPos = 52L;
        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(server, world, 8, chunkPos);
        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, chunkPos));

        withProbeEnabled(() -> M3ChunkSerializerRegionWriteCrashProbe.saveIntermediateAirChunkForCrashProbe(
                server,
                world,
                chunkPos,
                () -> {
                    boolean exactPermit =
                            M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                                    server, world, chunkPos);
                    assertTrue(exactPermit);
                    assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, chunkPos, false));
                    assertFalse(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, chunkPos, exactPermit));
                    return true;
                }));

        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, chunkPos));
    }

    @Test
    void permitCannotBypassPermanentChunkQuarantine() {
        Object server = new Object();
        Object world = new Object();
        long chunkPos = 77L;
        M3UnsafeWorldSaveGuard.preventChunkSave(server, world, chunkPos);

        withProbeEnabled(() -> M3ChunkSerializerRegionWriteCrashProbe.saveIntermediateAirChunkForCrashProbe(
                server,
                world,
                chunkPos,
                () -> {
                    assertTrue(M3ChunkSerializerRegionWriteCrashProbe.consumeIntermediateAirChunkSavePermit(
                            server, world, chunkPos));
                    assertTrue(M3UnsafeWorldSaveGuard.shouldSkipChunkSave(server, world, chunkPos, true));
                    return false;
                }));
    }

    @Test
    void permitRequiresTheCrashProbeToBeExplicitlyEnabled() {
        String previous = System.getProperty(PROPERTY);
        System.clearProperty(PROPERTY);
        try {
            assertThrows(
                    IllegalStateException.class,
                    () -> M3ChunkSerializerRegionWriteCrashProbe.saveIntermediateAirChunkForCrashProbe(
                            new Object(), new Object(), 0L, () -> true));
        } finally {
            restoreProperty(previous);
        }
    }

    private static void withProbeEnabled(Runnable action) {
        String previous = System.getProperty(PROPERTY);
        System.setProperty(PROPERTY, "true");
        try {
            action.run();
        } finally {
            restoreProperty(previous);
        }
    }

    private static void restoreProperty(String previous) {
        if (previous == null) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, previous);
        }
    }
}
