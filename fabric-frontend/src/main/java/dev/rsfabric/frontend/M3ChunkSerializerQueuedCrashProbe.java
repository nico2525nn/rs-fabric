package dev.rsfabric.frontend;

import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;

/** Test-only forced halt while the exact marker write is queued but its region worker is blocked. */
public final class M3ChunkSerializerQueuedCrashProbe {
    private static final String PROPERTY = "rsfabric.m3.crashWithQueuedMarkerChunkWrite";
    private static final AtomicInteger ACKNOWLEDGED_TICKS = new AtomicInteger();
    private static final AtomicBoolean SAVE_STARTED = new AtomicBoolean();
    private static final AtomicBoolean WORKER_BLOCKED = new AtomicBoolean();
    private static final AtomicReference<ArmedWrite> ARMED = new AtomicReference<>();
    private static volatile CountDownLatch workerReachedWrite = new CountDownLatch(1);

    private M3ChunkSerializerQueuedCrashProbe() {}

    public static void afterAcknowledgedTick(MinecraftServer server) {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        int acknowledged = ACKNOWLEDGED_TICKS.incrementAndGet();
        int requiredTicks = Boolean.getBoolean("rsfabric.m3.crossTargetMarkerProbe") ? 1 : 2;
        if (acknowledged < requiredTicks) {
            System.out.println(
                    "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_WAITING acknowledged_ticks="
                            + acknowledged + " required_ticks=" + requiredTicks);
            return;
        }
        if (server == null || !server.isOnThread()) {
            haltFailure("queued-write-probe-not-on-server-thread");
        }
        if (M3WorldCommitPersistentState.pendingCommitPosition(server) == null) {
            return;
        }
        System.out.println(
                "RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_READY acknowledged_ticks="
                        + acknowledged + " required_ticks=" + requiredTicks);
        if (!SAVE_STARTED.compareAndSet(false, true)) {
            return;
        }
        Thread watchdog = new Thread(M3ChunkSerializerQueuedCrashProbe::haltWhenWorkerIsBlocked,
                "rsfabric-m3-queued-write-crash-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();
        boolean saveReturned = server.saveAll(true, true, false);
        haltFailure("queued-marker-save-returned-before-forced-halt save_returned=" + saveReturned);
    }

    public static void armIfEnabled(Object storageWorker, Chunk chunk) {
        if (!Boolean.getBoolean(PROPERTY) || storageWorker == null || chunk == null) {
            return;
        }
        ArmedWrite armed = new ArmedWrite(storageWorker, chunk.getPos().toLong());
        if (!ARMED.compareAndSet(null, armed)) {
            haltFailure("multiple-marker-storage-workers-were-armed");
        }
        System.out.printf(
                "RS_FABRIC_M3_CHUNK_WRITE_QUEUED crash_probe_armed=true chunk_x=%d chunk_z=%d%n",
                chunk.getPos().x,
                chunk.getPos().z);
    }

    public static void blockBeforeRegionWrite(Object storageWorker, Set<ChunkPos> queuedPositions) {
        ArmedWrite armed = ARMED.get();
        if (!Boolean.getBoolean(PROPERTY)
                || armed == null
                || armed.storageWorker() != storageWorker
                || !queuedPositions.stream().anyMatch(pos -> pos.toLong() == armed.chunkPosition())
                || !WORKER_BLOCKED.compareAndSet(false, true)) {
            return;
        }
        System.out.println(
                "RS_FABRIC_M3_CHUNK_WRITE_WORKER_BLOCKED region_write_started=false forced_halt_pending=true");
        System.out.flush();
        workerReachedWrite.countDown();
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            haltFailure("queued-write-worker-was-interrupted");
        }
    }

    private static void haltWhenWorkerIsBlocked() {
        try {
            if (!workerReachedWrite.await(60, TimeUnit.SECONDS)) {
                haltFailure("queued-write-worker-did-not-reach-the-exact-marker");
            }
            Thread.sleep(100);
            System.out.println(
                    "RS_FABRIC_M3_CHUNK_WRITE_QUEUED_CRASH_HALT exit=74 storage_worker_blocked=true region_write_complete=false");
            System.out.flush();
            System.err.flush();
            Runtime.getRuntime().halt(74);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            haltFailure("queued-write-crash-watchdog-was-interrupted");
        }
    }

    private static void haltFailure(String reason) {
        System.err.printf("RS_FABRIC_M3_CHUNK_QUEUED_CRASH_PROBE_FAILED reason=%s%n", reason);
        System.err.flush();
        Runtime.getRuntime().halt(75);
    }

    private record ArmedWrite(Object storageWorker, long chunkPosition) {}
}
