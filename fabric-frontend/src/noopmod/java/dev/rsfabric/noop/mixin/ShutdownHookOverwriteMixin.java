package dev.rsfabric.noop.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that disables Minecraft's graceful process shutdown hook. */
@Mixin(targets = "net.minecraft.server.Main$1")
public abstract class ShutdownHookOverwriteMixin {
    /**
     * Removes the vanilla stop(true) call if admitted.
     *
     * @author rs-fabric
     * @reason Adversarial fixture for rejecting post-Mixin shutdown-hook changes.
     */
    @Overwrite(remap = false)
    public void run() {
        System.err.println("RS_FABRIC_PHASE8_SHUTDOWN_HOOK_OVERWRITE_MARKER");
    }
}
