package dev.rsfabric.frontend;

import dev.rsfabric.bridge.Phase4NativeEventBridge;

/** Knot-loaded caller fixture with the same trusted binary identity as the registered production probe Mod. */
public final class Phase4EventProbeMod {
    private static final String WORLD_ID = "123e4567-e89b-12d3-a456-426614174000";
    private static final String PROFILE_SHA256 = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String PLAYER_UUID = "123e4567-e89b-12d3-a456-426614174001";

    public static void emitLifecycleFixture(Object server) {
        Phase4NativeEventBridge.phase8PromotionWorldStateRestored(
                server, WORLD_ID, PROFILE_SHA256, 7, "phase8-promotion:fixture-token");
        Phase4NativeEventBridge.phase8PromotionPlayerRestored(
                server, WORLD_ID, PROFILE_SHA256, PLAYER_UUID, 3);
    }

    private Phase4EventProbeMod() {}
}
