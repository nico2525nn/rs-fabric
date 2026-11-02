package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3RegionDurabilityIoTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void exactRegionOperationsRunOnTheDedicatedDurabilityWorker() throws Exception {
        String threadName = M3RegionDurabilityIo.submit(() -> Thread.currentThread().getName())
                .get(5, TimeUnit.SECONDS);

        assertEquals("rsfabric-m3-region-durability", threadName);
    }

    @Test
    void aSecondInFlightRegionOperationFailsClosedInsteadOfGrowingTheQueue() throws Exception {
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CompletableFuture<String> first = M3RegionDurabilityIo.submit(() -> {
            workerStarted.countDown();
            if (!releaseWorker.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release the M3 region worker");
            }
            return "completed";
        });
        try {
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
            CompletableFuture<String> second = M3RegionDurabilityIo.submit(() -> "must-not-run");

            ExecutionException failure = org.junit.jupiter.api.Assertions.assertThrows(
                    ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class, failure.getCause());
            assertFalse(second.isCancelled());
        } finally {
            releaseWorker.countDown();
        }

        assertEquals("completed", first.get(5, TimeUnit.SECONDS));
    }

    @Test
    void injectedRegionFileForceFailureIsScopedToTheExactRegionArtifact() throws Exception {
        Path regionFile = createRegionFixture();

        IOException failure = assertThrows(
                IOException.class, () -> M3RegionDurabilityIo.forceRegionArtifact(regionFile, "region-file"));

        assertEquals("injected M3 durability force failure at region-file", failure.getMessage());
        assertTrue(Files.isRegularFile(regionFile));
    }

    @Test
    void injectedRegionDirectoryForceFailureOccursAfterTheFileBoundary() throws Exception {
        Path regionFile = createRegionFixture();

        IOException failure = assertThrows(
                IOException.class,
                () -> M3RegionDurabilityIo.forceRegionArtifact(regionFile, "region-directory"));

        assertEquals("injected M3 durability force failure at region-directory", failure.getMessage());
        assertTrue(Files.isRegularFile(regionFile));
    }

    private Path createRegionFixture() throws IOException {
        Path regionDirectory = Files.createDirectory(temporaryDirectory.resolve("region"));
        Path regionFile = regionDirectory.resolve("r.0.0.mca");
        Files.write(regionFile, new byte[] {0});
        return regionFile;
    }
}
