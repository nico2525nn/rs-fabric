package net.minecraft.server;

/** Class bytes supplied to the deep-stack native provenance probe. */
public final class Phase8DeepHiddenClassFixture {
    static {
        System.setProperty("rsfabric.phase8.deepHiddenClassInitialized", "true");
    }

    private Phase8DeepHiddenClassFixture() {}
}
