package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicBoolean;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Env-gated live probe for the direct WorldChunk write guard. After the first durable Rust commit it performs
 * one {@code WorldChunk.setBlockState} on that committed cell, the same entry point worldgen reaches through
 * WrapperProtoChunk, and reports the value the guarded setter returned. A refused write returns null.
 */
final class M3DirectChunkWriteProbe {
    /** Admitted by the Rust hybrid validator only with --offline-loopback --rust-player-action-once. */
    static final String ENABLED_ENV = "RS_FABRIC_M3_TEST_INJECT_DIRECT_CHUNK_WRITE";
    private static final AtomicBoolean ATTEMPTED = new AtomicBoolean();

    private M3DirectChunkWriteProbe() {}

    static void register() {
        if (!"1".equals(System.getenv(ENABLED_ENV))) {
            return;
        }
        if (!fixtureProfileActive()) {
            System.err.println("RS_FABRIC_M3_DIRECT_CHUNK_PROBE_INERT reason=fixture-profile-not-active");
            return;
        }
        ServerTickEvents.END_SERVER_TICK.register(M3DirectChunkWriteProbe::probe);
    }

    /**
     * The probe is active only in the durable Rust-mutation once fixture: durable commit and the Rust
     * mutation are on, the repeat profile is off, and the tick gate is installed. The Rust validator is
     * the authority for offline loopback and the once profile, because it admits the variable only there.
     */
    static boolean fixtureProfileActive() {
        return Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                && Boolean.getBoolean("rsfabric.m3.rustPlayerActionMutation")
                && !Boolean.getBoolean("rsfabric.m3.playerActionRepeat")
                && Boolean.getBoolean("rsfabric.m3.tickGate");
    }

    private static void probe(MinecraftServer server) {
        if (ATTEMPTED.get()) {
            return;
        }
        M3WorldDimension.CellKey cell =
                M3WorldCommitPersistentState.firstCommittedWorldAuthorityCellForProbe(server);
        if (cell == null || !ATTEMPTED.compareAndSet(false, true)) {
            return;
        }
        ServerWorld world = M3WorldDimension.resolve(server, cell.dimension());
        BlockPos position = BlockPos.fromLong(cell.packedPosition());
        BlockState before = world.getBlockState(position);
        WorldChunk chunk = (WorldChunk) world.getChunk(position);
        BlockState result = chunk.setBlockState(position, Blocks.STONE.getDefaultState(), false);
        System.err.printf(
                "RS_FABRIC_M3_DIRECT_CHUNK_PROBE_RETURNED dimension=%s position=%d,%d,%d before=%s "
                        + "result=%s on_server_thread=%s%n",
                cell.dimension(),
                position.getX(),
                position.getY(),
                position.getZ(),
                before,
                result == null ? "null" : result,
                server.isOnThread());
    }
}
