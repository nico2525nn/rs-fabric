package dev.rsfabric.frontend.mixin;

import net.minecraft.server.Main;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Main.class)
public abstract class MainProbeMixin {
    @Inject(
            method = "main([Ljava/lang/String;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;startServer(Ljava/util/function/Function;)Lnet/minecraft/server/MinecraftServer;",
                    shift = At.Shift.BEFORE))
    private static void rsfabric$failAfterWorldSessionWhenProbed(String[] arguments, CallbackInfo callbackInfo) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("failPostSessionStartupProbe").invoke(null);
        } catch (java.lang.reflect.InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("post-session startup probe failed", cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system-loaded post-session probe bridge is unavailable", error);
        }
    }
}
