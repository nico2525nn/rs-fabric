package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeClassOriginSnapshotRegistryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void lookupBeforePublicationFailsAndPublicationCannotBeReplaced() throws Exception {
        RuntimeClassOriginSnapshotRegistry registry = new RuntimeClassOriginSnapshotRegistry();
        assertThrows(IllegalStateException.class, registry::snapshot);
        RuntimeClassOriginSnapshot snapshot = snapshot("first");
        registry.publish(snapshot);

        assertTrue(registry.snapshot() == snapshot);
        assertThrows(IllegalStateException.class, () -> registry.publish(snapshot("second")));
        assertTrue(registry.snapshot() == snapshot);
    }

    @Test
    void concurrentPublicationHasExactlyOneWinner() throws Exception {
        RuntimeClassOriginSnapshotRegistry registry = new RuntimeClassOriginSnapshotRegistry();
        RuntimeClassOriginSnapshot first = snapshot("first");
        RuntimeClassOriginSnapshot second = snapshot("second");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger published = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> firstResult = executor.submit(() -> publishAfterStart(registry, first, ready, start, published));
            Future<?> secondResult = executor.submit(() -> publishAfterStart(registry, second, ready, start, published));
            ready.await();
            start.countDown();
            firstResult.get();
            secondResult.get();
        } finally {
            executor.shutdownNow();
        }

        assertEquals(1, published.get());
        assertTrue(registry.snapshot() == first || registry.snapshot() == second);
    }

    private static void publishAfterStart(
            RuntimeClassOriginSnapshotRegistry registry,
            RuntimeClassOriginSnapshot snapshot,
            CountDownLatch ready,
            CountDownLatch start,
            AtomicInteger published) {
        ready.countDown();
        try {
            start.await();
            registry.publish(snapshot);
            published.incrementAndGet();
        } catch (IllegalStateException expectedLoser) {
            // The registry deliberately accepts exactly one immutable snapshot.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    private RuntimeClassOriginSnapshot snapshot(String name) throws Exception {
        Path origin = temporaryDirectory.resolve(name);
        Path classFile = origin.resolve("sample/Type.class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[] {1, 2, 3});
        return RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot(name, origin)),
                RuntimeClassOriginSnapshotRegistryTest.class.getClassLoader(),
                new RuntimeClassOriginSnapshot.Limits(4, 4, 8, 16, 32, 32));
    }
}
