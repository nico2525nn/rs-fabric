package dev.rsfabric.noop.mixin;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import net.minecraft.server.dedicated.MinecraftDedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that tries to publish D before the vanilla Done call. */
@Mixin(MinecraftDedicatedServer.class)
public abstract class EarlyReadinessOverwriteMixin {
    /**
     * Emits a deliberately early D receipt if the post-Mixin verifier fails open.
     *
     * @author rs-fabric
     * @reason Adversarial fixture for rejecting a post-Mixin setupServer overwrite.
     */
    @Overwrite
    public boolean setupServer() throws IOException {
        try {
            Class<?> bridge = Class.forName(
                    "dev.rsfabric.bridge.Phase8ServerReadinessBridge",
                    true,
                    ClassLoader.getSystemClassLoader());
            Method report = bridge.getMethod("reportServerDoneAndStopOnFailure");
            report.invoke(null);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("early-readiness attack could not invoke D", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("early-readiness attack could not resolve D", error);
        }
        System.err.println("RS_FABRIC_EARLY_READINESS_OVERWRITE_MARKER");
        return true;
    }
}
