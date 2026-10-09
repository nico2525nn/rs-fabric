package dev.rsfabric.phase8.mixin;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Proves that the frontend's maximum-priority fanout gate precedes hostile Mod Mixins. */
@Mixin(value = ServerLifecycleEvents.class, remap = false, priority = Integer.MAX_VALUE)
public abstract class Phase8PriorityLifecycleFanoutMixin {
    @Inject(method = "lambda$static$2", at = @At("HEAD"), remap = false)
    private static void rsfabric$verifyStartedGateOrder(
            ServerLifecycleEvents.ServerStarted[] callbacks,
            MinecraftServer server,
            CallbackInfo callbackInfo) {
        verify(server, true);
    }

    @Inject(method = "lambda$static$6", at = @At("HEAD"), remap = false)
    private static void rsfabric$verifyStoppedGateOrder(
            ServerLifecycleEvents.ServerStopped[] callbacks,
            MinecraftServer server,
            CallbackInfo callbackInfo) {
        verify(server, false);
    }

    private static void verify(MinecraftServer server, boolean starting) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("assertPhase8LifecycleFanoutAuthorized", Object.class, boolean.class)
                    .invoke(null, server, starting);
        } catch (java.lang.reflect.InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("Phase 8 lifecycle priority probe failed", cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 system-loaded bridge is unavailable", error);
        }
    }
}
