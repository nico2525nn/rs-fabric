package dev.rsfabric.frontend.mixin;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Captures the leased world identity before startup, including Java-owned ungated launches. */
@Mixin(value = MinecraftServer.class, priority = 1001)
public abstract class MinecraftServerStartupAuthorityMixin {
    @Unique
    private static final String rsfabric$m3BridgeClass = "dev.rsfabric.bridge.Phase4NativeEventBridge";

    @Inject(
            method = "runServer()V",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$captureServerBeforeStartup(CallbackInfo callbackInfo) {
        try {
            Class<?> bridge = Class.forName(rsfabric$m3BridgeClass, true, ClassLoader.getSystemClassLoader());
            Method capture = bridge.getMethod("serverStarting", Object.class);
            capture.invoke(null, this);
        } catch (ReflectiveOperationException | LinkageError error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            throw new IllegalStateException("could not capture MinecraftServer before authority preflight", cause);
        }
    }
}
