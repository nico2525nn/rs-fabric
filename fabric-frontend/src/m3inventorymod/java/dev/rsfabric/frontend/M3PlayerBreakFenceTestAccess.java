package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;

/** Package bridge exposing read-only M3 cell ownership to the separately loaded test Mod. */
public final class M3PlayerBreakFenceTestAccess {
    private M3PlayerBreakFenceTestAccess() {}

    public static boolean isRustTrackedCell(MinecraftServer server, BlockPos position) {
        return M3WorldCommitPersistentState.isWorldAuthorityCellTracked(server, position);
    }
}
