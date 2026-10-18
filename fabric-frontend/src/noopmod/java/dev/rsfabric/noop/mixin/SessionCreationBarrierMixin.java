package dev.rsfabric.noop.mixin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import net.minecraft.server.Main;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Test-only barrier for replacing the visible world path before Minecraft creates its Session. */
@Mixin(Main.class)
public abstract class SessionCreationBarrierMixin {
    private static final String ENTERED_ENV = "RS_FABRIC_SMOKE_SESSION_BARRIER_ENTERED";
    private static final String RELEASE_ENV = "RS_FABRIC_SMOKE_SESSION_BARRIER_RELEASE";
    private static final Duration MAXIMUM_WAIT = Duration.ofSeconds(90);

    @Inject(method = "main", at = @At("HEAD"))
    private static void rsfabric$waitBeforeSession(String[] args, CallbackInfo callbackInfo) {
        String enteredPath = System.getenv(ENTERED_ENV);
        String releasePath = System.getenv(RELEASE_ENV);
        if (enteredPath == null || releasePath == null) {
            throw new IllegalStateException("session path smoke barrier requires both marker paths");
        }

        try {
            Files.writeString(Path.of(enteredPath), "Main entered before LevelStorage Session creation");
            long deadline = System.nanoTime() + MAXIMUM_WAIT.toNanos();
            while (!Files.exists(Path.of(releasePath))) {
                if (System.nanoTime() >= deadline) {
                    throw new IllegalStateException("session path smoke barrier timed out");
                }
                Thread.sleep(10);
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("session path smoke barrier was interrupted", error);
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("session path smoke barrier failed", error);
        }
    }
}
