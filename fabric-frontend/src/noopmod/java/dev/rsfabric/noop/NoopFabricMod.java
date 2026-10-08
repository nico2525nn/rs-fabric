package dev.rsfabric.noop;

import net.fabricmc.api.ModInitializer;

/** A deliberately empty third-party Mod used to exercise the native fast path. */
public final class NoopFabricMod implements ModInitializer {
    @Override
    public void onInitialize() {
        // The Phase 4 baseline Mod intentionally registers no listeners or hooks.
    }
}
