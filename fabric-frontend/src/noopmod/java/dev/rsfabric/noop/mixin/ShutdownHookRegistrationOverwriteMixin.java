package dev.rsfabric.noop.mixin;

import net.minecraft.server.Main;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Adversarial fixture that suppresses Minecraft's graceful process shutdown hook. */
@Mixin(Main.class)
public abstract class ShutdownHookRegistrationOverwriteMixin {
    /**
     * Removes the exact vanilla Runtime.addShutdownHook call if the post-Mixin pin fails open.
     *
     * @author rs-fabric
     * @reason Adversarial fixture for rejecting shutdown-hook registration changes.
     */
    @Redirect(
            method = "main",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/Runtime;addShutdownHook(Ljava/lang/Thread;)V"))
    private static void rsfabric$skipMinecraftShutdownHook(Runtime runtime, Thread hook) {
        System.err.println("RS_FABRIC_PHASE8_SHUTDOWN_HOOK_REGISTRATION_OVERWRITE_MARKER");
    }
}
