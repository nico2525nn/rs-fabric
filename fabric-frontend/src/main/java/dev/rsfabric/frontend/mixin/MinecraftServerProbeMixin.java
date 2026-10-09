package dev.rsfabric.frontend.mixin;

import java.io.IOException;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import net.minecraft.server.MinecraftServer;
import java.lang.reflect.InvocationTargetException;
import net.minecraft.server.world.ServerWorld;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

// Run the post-shutdown authorization callback before Fabric's same-TAIL
// SERVER_STOPPED injection, after Minecraft's shutdown body has completed.
@Mixin(value = MinecraftServer.class, priority = 900)
public abstract class MinecraftServerProbeMixin {
    @Unique
    private static final String rsfabric$phase2MixinMarker = "rs-fabric-phase2-post-mixin-v1";

    @Unique
    private long rsfabric$phase4RustTick;

    @Redirect(
            method = "shutdown()V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ServerWorld;close()V"))
    private void rsfabric$injectWorldCloseFailure(ServerWorld world) throws IOException {
        if (Phase8SaveFailureReporter.shouldInjectWorldCloseFailure()) {
            System.err.println("RS_FABRIC_PHASE8_WORLD_CLOSE_FAILURE_INJECTED");
            throw new IOException("Phase 8 injected ServerWorld.close failure");
        }
        world.close();
    }

    @Inject(method = "runServer", at = @At("HEAD"))
    private void rsfabric$markServerRunLoopEntered(CallbackInfo callbackInfo) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("serverRunLoopEntered", Object.class).invoke(null, (Object) this);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system-loaded Fabric lifecycle bridge is unavailable", error);
        }
    }

    @Inject(
            method = "runServer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;createMetadata()Lnet/minecraft/server/ServerMetadata;",
                    ordinal = 0,
                    shift = At.Shift.BEFORE))
    private void rsfabric$authorizeCompletedServerSetup(CallbackInfo callbackInfo) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("authorizeServerStartAtSetupBoundary", Object.class).invoke(null, (Object) this);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Minecraft setup boundary could not authorize SERVER_STARTED", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system-loaded startup boundary bridge is unavailable", error);
        }
    }

    @Inject(method = "shutdown()V", at = @At("TAIL"))
    private void rsfabric$authorizeCompletedShutdown(CallbackInfo callbackInfo) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("authorizeServerStopAtShutdownBoundary", Object.class)
                    .invoke(null, (Object) this);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Minecraft shutdown boundary could not be authorized", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system-loaded shutdown boundary bridge is unavailable", error);
        }
    }

    @Redirect(
            method = "shutdown()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V",
                    remap = false))
    private void rsfabric$reportWorldCloseFailure(Logger logger, String message, Throwable failure) {
        if ("Exception closing the level".equals(message)) {
            Phase8SaveFailureReporter.report("MinecraftServer.shutdown: " + message);
        }
        logger.error(message, failure);
    }

    @Redirect(
            method = "shutdown()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportWorldUnlockFailure(
            Logger logger, String message, Object worldName, Object failure) {
        if ("Failed to unlock level {}".equals(message)) {
            Phase8SaveFailureReporter.report("MinecraftServer.shutdown: " + message);
        }
        logger.error(message, worldName, failure);
    }
}
