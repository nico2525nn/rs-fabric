package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;

/** Test-only lifecycle observation for a Rust-issued world-time save/reload scenario. */
final class M3WorldTimePersistenceProbe {
    private static final String ENABLED_ENV = "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE_PROBE";

    private M3WorldTimePersistenceProbe() {}

    static void recordLoaded(MinecraftServer server) {
        record(server, "loaded");
    }

    static void recordSaved(MinecraftServer server) {
        record(server, "saved");
    }

    private static void record(MinecraftServer server, String phase) {
        String enabled = System.getenv(ENABLED_ENV);
        if (enabled == null || enabled.equals("0")) {
            return;
        }
        if (!enabled.equals("1")) {
            throw new IllegalStateException(ENABLED_ENV + " must be `0` or `1`");
        }
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 world-time persistence observation must run on the server thread");
        }
        ServerWorld overworld = server.getOverworld();
        if (overworld == null
                || overworld.getServer() != server
                || !"minecraft:overworld".equals(overworld.getRegistryKey().getValue().toString())) {
            throw new IllegalStateException("M3 world-time persistence observation has no exact live Overworld");
        }
        System.out.printf(
                "RS_FABRIC_M3_WORLD_TIME_PERSISTENCE phase=%s dimension=minecraft:overworld "
                        + "game_time=%d day_time=%d server_thread=true%n",
                phase,
                overworld.getTime(),
                overworld.getTimeOfDay());
    }
}
