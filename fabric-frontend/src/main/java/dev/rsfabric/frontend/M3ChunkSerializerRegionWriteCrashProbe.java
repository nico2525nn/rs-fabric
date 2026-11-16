package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;

/** Opt-in process crash after forcing the exact pending commit region write, before receipt promotion. */
public final class M3ChunkSerializerRegionWriteCrashProbe {
    private static final String PROPERTY = "rsfabric.m3.crashAfterMarkerRegionWrite";
    private static final String INTERMEDIATE_AIR_PROPERTY =
            "rsfabric.m3.crashAfterFabricIntermediateAirRegionWrite";
    private static final AtomicInteger ACKNOWLEDGED_TICKS = new AtomicInteger();
    private static final AtomicBoolean READY_REPORTED = new AtomicBoolean();
    private static final AtomicBoolean SAVE_STARTED = new AtomicBoolean();
    private static final ThreadLocal<IntermediateAirChunkSavePermit> INTERMEDIATE_AIR_SAVE_PERMIT =
            new ThreadLocal<>();

    private static final class IntermediateAirChunkSavePermit {
        private final Object server;
        private final Object world;
        private final long chunkPos;
        private boolean consumed;

        private IntermediateAirChunkSavePermit(Object server, Object world, long chunkPos) {
            this.server = server;
            this.world = world;
            this.chunkPos = chunkPos;
        }
    }

    private M3ChunkSerializerRegionWriteCrashProbe() {}

    public static void recordAcknowledgedTick(MinecraftServer server) {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        int acknowledged = ACKNOWLEDGED_TICKS.incrementAndGet();
        int requiredTicks = Boolean.getBoolean("rsfabric.m3.crossTargetMarkerProbe") ? 1 : 2;
        if (acknowledged < requiredTicks) {
            System.out.println(
                    "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_WAITING acknowledged_ticks="
                            + acknowledged + " required_ticks=" + requiredTicks);
            return;
        }
        if (server == null || !server.isOnThread()) {
            fail("completed-write-crash-probe-not-on-server-thread");
            return;
        }
        if (READY_REPORTED.compareAndSet(false, true)) {
            System.out.println(
                    "RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_READY acknowledged_ticks="
                            + acknowledged + " required_ticks=" + requiredTicks);
        }
    }

    /** Requests one exact save; true means its worker callback owns persistence until the forced halt. */
    public static boolean crashPendingCommitBeforePostCommitSave(MinecraftServer server) {
        if (!Boolean.getBoolean(PROPERTY) || !READY_REPORTED.get()) {
            return false;
        }
        if (SAVE_STARTED.get()) {
            return true;
        }
        if (server == null || !server.isOnThread()) {
            fail("completed-write-crash-probe-not-on-server-thread");
            return true;
        }
        M3WorldCommitPersistentState.Snapshot pending =
                M3WorldCommitPersistentState.pendingCommitSnapshot(server);
        if (pending == null) {
            return false;
        }
        ServerWorld world = M3WorldDimension.resolve(server, pending.dimension());
        BlockPos commitPosition = new BlockPos(pending.x(), pending.y(), pending.z());
        if (world == null || !world.isChunkLoaded(commitPosition)) {
            return false;
        }
        ChunkPos chunkPos = new ChunkPos(commitPosition);
        Chunk chunk = world.getChunk(chunkPos.x, chunkPos.z);
        if (!M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)
                || !M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos.toLong())
                || !chunk.needsSaving()) {
            return false;
        }
        if (!SAVE_STARTED.compareAndSet(false, true)) {
            return true;
        }
        boolean saveAccepted = server.saveAll(true, true, false);
        if (!saveAccepted) {
            fail("exact-pending-region-write-save-was-not-accepted");
        }
        return true;
    }

    public static void haltAfterCompletedWrite(MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!Boolean.getBoolean(PROPERTY)) {
            return;
        }
        if (server == null || !server.isOnThread()) {
            fail("completed-write-crash-probe-is-not-on-the-server-thread");
            return;
        }
        M3WorldCommitPersistentState.Snapshot pending =
                M3WorldCommitPersistentState.pendingCommitSnapshot(server);
        if (pending == null
                || !M3WorldDimension.matches(world, pending.dimension())
                || !M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            fail("completed-write-crash-probe-is-not-on-the-exact-pending-commit-chunk");
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_CRASH_TARGET world_id=%s sequence=%d revision=%d "
                        + "dimension=%s position=%d,%d,%d before=%s after=%s digest=%s%n",
                pending.worldId(),
                pending.sequence(),
                pending.revision(),
                pending.dimension(),
                pending.x(),
                pending.y(),
                pending.z(),
                pending.beforeBlockId(),
                pending.afterBlockId(),
                pending.digest());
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

    /** Runs one exact crash-probe save under a one-shot permit and always removes the permit. */
    static boolean saveIntermediateAirChunkForCrashProbe(
            Object server, Object world, long chunkPos, BooleanSupplier save) {
        if (!Boolean.getBoolean(INTERMEDIATE_AIR_PROPERTY)) {
            throw new IllegalStateException("M3 intermediate-Air chunk-save permit is not enabled");
        }
        if (server == null || world == null || save == null || INTERMEDIATE_AIR_SAVE_PERMIT.get() != null) {
            throw new IllegalStateException("M3 intermediate-Air chunk-save permit is invalid or nested");
        }
        IntermediateAirChunkSavePermit permit =
                new IntermediateAirChunkSavePermit(server, world, chunkPos);
        INTERMEDIATE_AIR_SAVE_PERMIT.set(permit);
        try {
            return save.getAsBoolean();
        } finally {
            INTERMEDIATE_AIR_SAVE_PERMIT.remove();
        }
    }

    /** Consumes the scoped permit only for the exact server, world, and chunk at save entry. */
    public static boolean consumeIntermediateAirChunkSavePermit(Object server, Object world, long chunkPos) {
        IntermediateAirChunkSavePermit permit = INTERMEDIATE_AIR_SAVE_PERMIT.get();
        if (permit == null || permit.consumed
                || permit.server != server || permit.world != world || permit.chunkPos != chunkPos) {
            return false;
        }
        permit.consumed = true;
        return true;
    }

    public static void haltAfterFabricIntermediateAirRegionForce(
            MinecraftServer server, ServerWorld world, Chunk chunk, M3WorldCommitPersistentState.Snapshot pending) {
        if (!Boolean.getBoolean("rsfabric.m3.crashAfterFabricIntermediateAirRegionWrite")) {
            return;
        }
        requireExactPendingState(server, world, chunk, pending, "minecraft:air", 0);
        halt(
                "RS_FABRIC_M3_FABRIC_INTERMEDIATE_AIR_CRASH_HALT exit=80 region_write_complete=true "
                        + "region_file_force=true wal_gold_retained=true",
                80);
    }

    public static void haltAfterStartupRollbackMemoryRestore(
            MinecraftServer server, BlockPos position, M3WorldCommitPersistentState.Snapshot pending) {
        if (!Boolean.getBoolean("rsfabric.m3.crashAfterStartupRollbackMemoryRestore")) {
            return;
        }
        ServerWorld world = server == null ? null : server.getOverworld();
        if (world == null || position == null || !world.isChunkLoaded(position)
                || !"minecraft:glass".equals(pending.beforeBlockId())
                || !world.getBlockState(position).isOf(Blocks.GLASS)) {
            fail("startup-rollback-memory-crash-probe-state-mismatch");
            return;
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        requireExactPendingState(server, world, chunk, pending, "minecraft:glass", pending.beforeBlockStateId());
        halt(
                "RS_FABRIC_M3_STARTUP_ROLLBACK_MEMORY_CRASH_HALT exit=81 "
                        + "live_glass=true region_saved=false wal_gold_retained=true "
                        + startupRollbackIdentity(pending),
                81);
    }

    public static void haltAfterStartupRollbackRegionForce(
            MinecraftServer server, ServerWorld world, Chunk chunk, M3WorldCommitPersistentState.Snapshot pending) {
        if (!Boolean.getBoolean("rsfabric.m3.crashAfterStartupRollbackRegionForce")) {
            return;
        }
        requireExactPendingState(server, world, chunk, pending, "minecraft:glass", pending.beforeBlockStateId());
        halt(
                "RS_FABRIC_M3_STARTUP_ROLLBACK_REGION_CRASH_HALT exit=82 "
                        + "region_file_force=true region_readback=true wal_gold_retained=true "
                        + startupRollbackIdentity(pending),
                82);
    }

    private static String startupRollbackIdentity(M3WorldCommitPersistentState.Snapshot pending) {
        return "world_id=" + pending.worldId()
                + " sequence=" + pending.sequence()
                + " revision=" + pending.revision()
                + " dimension=" + pending.dimension()
                + " position=" + pending.x() + "," + pending.y() + "," + pending.z()
                + " before=" + pending.beforeBlockId()
                + " before_state_id=" + pending.beforeBlockStateId()
                + " after=" + pending.afterBlockId()
                + " after_state_id=" + pending.afterBlockStateId()
                + " digest=" + pending.digest();
    }

    private static void requireExactPendingState(
            MinecraftServer server,
            ServerWorld world,
            Chunk chunk,
            M3WorldCommitPersistentState.Snapshot pending,
            String expectedBlock,
            int expectedStateId) {
        if (server == null || !server.isOnThread() || world != server.getOverworld() || chunk == null
                || pending == null || !M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)
                || !world.isChunkLoaded(new BlockPos(pending.x(), pending.y(), pending.z()))
                || !expectedBlock.equals(net.minecraft.registry.Registries.BLOCK
                        .getId(world.getBlockState(new BlockPos(pending.x(), pending.y(), pending.z())).getBlock())
                        .toString())
                || net.minecraft.block.Block.STATE_IDS.getRawId(
                                world.getBlockState(new BlockPos(pending.x(), pending.y(), pending.z())))
                        != expectedStateId) {
            fail("startup-rollback-crash-probe-state-mismatch");
        }
    }

    private static void halt(String marker, int exitCode) {
        System.out.println(marker);
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(exitCode);
    }

    private static void fail(String reason) {
        System.err.printf("RS_FABRIC_M3_REGION_WRITE_CRASH_PROBE_FAILED reason=%s%n", reason);
        System.err.flush();
        Runtime.getRuntime().halt(77);
    }
}
