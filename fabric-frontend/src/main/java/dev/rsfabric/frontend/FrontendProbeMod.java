package dev.rsfabric.frontend;

import java.lang.reflect.Field;

import net.fabricmc.api.ModInitializer;

/** Confirms that real Fabric Loader startup applied this mod's Mixin. */
public final class FrontendProbeMod implements ModInitializer {
    private static final String MIXIN_MARKER = "rs-fabric-phase2-post-mixin-v1";

    @Override
    public void onInitialize() {
        try {
            Class<?> serverClass = Class.forName("net.minecraft.server.MinecraftServer", false,
                    getClass().getClassLoader());
            Field markerField = serverClass.getDeclaredField("rsfabric$phase2MixinMarker");
            markerField.setAccessible(true);
            Object marker = markerField.get(null);
            if (!MIXIN_MARKER.equals(marker)) {
                throw new IllegalStateException("unexpected Mixin marker value: " + marker);
            }

            System.out.printf("RS_FABRIC_PHASE2_MIXIN_OK class=%s marker=%s java=%d%n",
                    serverClass.getName(), marker, Runtime.version().feature());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("post-Mixin MinecraftServer marker is unavailable", error);
        }
    }
}
