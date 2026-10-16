package dev.rsfabric.noop.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial fixture that removes vanilla's waited stop control. */
@Mixin(MinecraftServer.class)
public abstract class ShutdownChainOverwriteMixin {
    /**
     * Removes Minecraft's stop-and-join sequence if admitted.
     *
     * @author rs-fabric
     * @reason Adversarial fixture for rejecting post-Mixin shutdown-chain changes.
     */
    @Overwrite
    public void stop(boolean waitForTasks) {
        System.err.println("RS_FABRIC_PHASE8_SHUTDOWN_CHAIN_OVERWRITE_MARKER");
    }
}
