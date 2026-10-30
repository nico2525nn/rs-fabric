package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.block.BlockState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;

/** One-shot, opt-in live Minecraft proof of exact M3 chunk-save failure and recovery. */
public final class M3ChunkSerializerFailureProbe {
    private static final String PROPERTY = "rsfabric.m3.injectChunkSerializerFailureOnce";
    private static final String CRASH_AFTER_FAILURE_PROPERTY = "rsfabric.m3.crashAfterChunkSerializerFailure";
    private static final AtomicBoolean FAILURE_INJECTED = new AtomicBoolean();
    private static final AtomicBoolean PROBE_RUNNING = new AtomicBoolean();
    private static final AtomicBoolean TERMINAL = new AtomicBoolean();
    private static final AtomicInteger ACKNOWLEDGED_TICKS = new AtomicInteger();

    private M3ChunkSerializerFailureProbe() {}

    /** Injects only into the exact loaded marker chunk after Rust has acknowledged its mutation. */
    public static boolean injectOnce(ServerWorld world, Chunk chunk) {
        if (!Boolean.getBoolean(PROPERTY)
                || world == null
                || chunk == null
                || !M3TickTransactionApplier.isMarkerChunk(world, chunk.getPos())
                || !M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(
                        world.getServer(), world, chunk.getPos().toLong())
                || !FAILURE_INJECTED.compareAndSet(false, true)) {
            return false;
        }
        System.out.printf(
                "RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE_INJECTED dimension=%s chunk_x=%d chunk_z=%d%n",
                world.getRegistryKey().getValue(),
                chunk.getPos().x,
                chunk.getPos().z);
        return true;
    }

    /** Runs one normal scoped save that must fail the exact serializer, then a second that must recover. */
    public static void afterAcknowledgedTick(MinecraftServer server) {
        if (!Boolean.getBoolean(PROPERTY) || TERMINAL.get()) {
            return;
        }
        if (Boolean.getBoolean(CRASH_AFTER_FAILURE_PROPERTY)) {
            int acknowledged = ACKNOWLEDGED_TICKS.incrementAndGet();
            if (acknowledged < 2) {
                System.out.println(
                        "RS_FABRIC_M3_CHUNK_SERIALIZER_CRASH_PROBE_WAITING acknowledged_ticks="
                                + acknowledged + " required_ticks=2");
                return;
            }
            System.out.println(
                    "RS_FABRIC_M3_CHUNK_SERIALIZER_CRASH_PROBE_READY acknowledged_ticks="
                            + acknowledged + " required_ticks=2");
        }
        if (!PROBE_RUNNING.compareAndSet(false, true)) {
            return;
        }
        try {
            if (server == null || !server.isOnThread()) {
                fail(server, "probe-not-on-server-thread");
                return;
            }
            ServerWorld world = server.getOverworld();
            BlockPos position = M3TickTransactionApplier.markerPosition();
            if (world == null || position == null) {
                fail(server, "marker-world-or-position-missing");
                return;
            }
            ChunkPos chunkPos = new ChunkPos(position);
            Chunk chunk = world.getChunk(chunkPos.x, chunkPos.z);
            long packedChunkPos = chunkPos.toLong();
            BlockState originalMarkerState = world.getBlockState(position);
            if (!M3TickTransactionApplier.isMarkerChunk(world, chunkPos)
                    || !M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, packedChunkPos)
                    || !chunk.needsSaving()) {
                fail(server, "acknowledged-marker-chunk-not-awaiting-dirty-save");
                return;
            }

            boolean firstServerSaveReturned = server.saveAll(true, false, false);
            if (!firstServerSaveReturned) {
                fail(server, "first-server-save-returned-false");
                return;
            }
            if (!FAILURE_INJECTED.get()) {
                fail(server, "exact-marker-serializer-was-not-invoked");
                return;
            }

            boolean dirtyAfterFailure = chunk.needsSaving();
            boolean awaitingAfterFailure = M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(
                    server, world, packedChunkPos);
            boolean failureRecorded = M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(
                    server, world, packedChunkPos);
            boolean markerUnchanged = originalMarkerState.equals(world.getBlockState(position));
            System.out.printf(
                    "RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE_OBSERVED dirty_after=%s awaiting=%s "
                            + "failure_recorded=%s marker_unchanged=%s%n",
                    dirtyAfterFailure,
                    awaitingAfterFailure,
                    failureRecorded,
                    markerUnchanged);
            if (!dirtyAfterFailure || !awaitingAfterFailure || !failureRecorded || !markerUnchanged) {
                fail(server, "exact-serializer-failure-did-not-retain-dirty-guard-and-marker");
                return;
            }
            System.out.printf(
                    "RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE_RESULT saved=false dirty_after=true awaiting=true "
                            + "failure_recorded=true marker_unchanged=true server_save_returned=true "
                            + "dimension=%s chunk_x=%d chunk_z=%d%n",
                    world.getRegistryKey().getValue(),
                    chunkPos.x,
                    chunkPos.z);

            if (Boolean.getBoolean(CRASH_AFTER_FAILURE_PROPERTY)) {
                TERMINAL.set(true);
                System.out.println(
                        "RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE_CRASH_RESTART_HALT exit=73 retry_attempted=false");
                System.out.flush();
                System.err.flush();
                Runtime.getRuntime().halt(73);
                return;
            }

            boolean recoveryServerSaveReturned = server.saveAll(true, false, false);
            if (!recoveryServerSaveReturned) {
                fail(server, "recovery-server-save-returned-false");
                return;
            }
            boolean dirtyAfterRecovery = chunk.needsSaving();
            boolean awaitingAfterRecovery = M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(
                    server, world, packedChunkPos);
            boolean failureStillRecorded = M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(
                    server, world, packedChunkPos);
            boolean markerUnchangedAfterRecovery = originalMarkerState.equals(world.getBlockState(position));
            if (dirtyAfterRecovery || awaitingAfterRecovery || failureStillRecorded || !markerUnchangedAfterRecovery) {
                fail(server, "normal-save-retry-did-not-clear-exact-persistence-guard");
                return;
            }
            TERMINAL.set(true);
            System.out.printf(
                    "RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE_RECOVERED saved=true dirty_after=false "
                            + "awaiting=false failure_recorded=false marker_unchanged=true "
                            + "server_save_returned=true dimension=%s chunk_x=%d chunk_z=%d%n",
                    world.getRegistryKey().getValue(),
                    chunkPos.x,
                    chunkPos.z);
        } catch (RuntimeException error) {
            fail(server, "probe-exception-" + error.getClass().getSimpleName());
        } finally {
            PROBE_RUNNING.set(false);
        }
    }

    private static void fail(MinecraftServer server, String reason) {
        TERMINAL.set(true);
        System.err.printf("RS_FABRIC_M3_CHUNK_SERIALIZER_FAILURE_FAILED reason=%s%n", reason);
        if (server != null) {
            server.stop(false);
        }
    }
}
