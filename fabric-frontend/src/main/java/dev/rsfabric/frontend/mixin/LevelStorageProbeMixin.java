package dev.rsfabric.frontend.mixin;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;

import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelStorage.class)
public abstract class LevelStorageProbeMixin {
    @Invoker("resolve")
    protected abstract Path rsfabric$resolveWorldPath(String directoryName);

    @Inject(
            method = "createSession(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;",
            at = @At("HEAD"))
    private void rsfabric$verifyWorldBeforeSessionOpen(
            String directoryName, CallbackInfoReturnable<LevelStorage.Session> callbackInfo) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            Object levelStorage = (Object) this;
            bridge.getMethod("verifyExpectedWorldDirectoryBeforeOpen", Object.class, Object.class)
                    .invoke(null, levelStorage, rsfabric$resolveWorldPath(directoryName));
            bridge.getMethod("worldSessionOpening", Object.class).invoke(null, levelStorage);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Minecraft world-session pre-open boundary failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("pre-session Minecraft world verification is unavailable", error);
        }
    }

    @Inject(
            method = "createSession(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;",
            at = @At("RETURN"))
    private void rsfabric$recordWorldSessionOpened(
            String directoryName, CallbackInfoReturnable<LevelStorage.Session> callbackInfo) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("worldSessionOpened", Object.class).invoke(null, (Object) this);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not record Minecraft world-session opening", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system-loaded world-session bridge is unavailable", error);
        }
    }
}
