package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;
/** Opt-in process crash after forcing the exact pending marker region write, before receipt promotion. */
public final class M3ChunkSerializerRegionWriteCrashProbe {
    private static final String PROPERTY = "rsfabric.m3.crashAfterMarkerRegionWrite";
    private static final AtomicInteger ACKNOWLEDGED_TICKS = new AtomicInteger();
    private static final AtomicBoolean SAVE_STARTED = new AtomicBoolean();

    private M3ChunkSerializerRegionWriteCrashProbe() {}

    public static void afterAcknowledgedTick(MinecraftServer server) {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        int acknowledged = ACKNOWLEDGED_TICKS.incrementAndGet();
        if (acknowledged < 2) {
            System.out.printf(
                    "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_WAITING acknowledged_ticks=%d required_ticks=2%n",
                    acknowledged);
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_READY acknowledged_ticks=%d required_ticks=2%n",
                acknowledged);
        if (!SAVE_STARTED.compareAndSet(false, true)) {
            return;
        }
        if (server == null || !server.isOnThread()) {
            fail("completed-write-crash-probe-not-on-server-thread");
            return;
        }
        ServerWorld world = server.getOverworld();
        BlockPos markerPosition = M3TickTransactionApplier.markerPosition();
        if (world == null || markerPosition == null || !world.isChunkLoaded(markerPosition)) {
            fail("completed-write-crash-probe-marker-is-not-loaded");
            return;
        }
        ChunkPos chunkPos = new ChunkPos(markerPosition);
        Chunk chunk = world.getChunk(chunkPos.x, chunkPos.z);
        if (!M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)
                || !M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos.toLong())
                || !chunk.needsSaving()) {
            fail("completed-write-crash-probe-marker-is-not-pending-and-dirty");
            return;
        }
        boolean saveReturned = server.saveAll(true, true, false);
        fail("exact-marker-region-write-returned-without-forced-halt save_returned=" + saveReturned);
    }

    public static void haltAfterCompletedWrite(MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        if (server == null || !server.isOnThread()
                || !M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            fail("completed-write-crash-probe-is-not-on-the-exact-pending-marker-chunk");
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_CRASH_HALT exit=76 region_write_complete=true "
                        + "region_file_force=true region_directory_force=true "
                        + "participant_commit_recorded=false chunk_x=%d chunk_z=%d%n",
                chunk.getPos().x,
                chunk.getPos().z);
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(76);
    }

    private static void fail(String reason) {
        System.err.printf("RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_FAILED reason=%s%n", reason);
        System.err.flush();
        Runtime.getRuntime().halt(77);
    }
}
