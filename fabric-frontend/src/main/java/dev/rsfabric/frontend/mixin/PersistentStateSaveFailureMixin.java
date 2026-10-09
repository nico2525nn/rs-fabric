package dev.rsfabric.frontend.mixin;

import java.io.File;
import java.io.IOException;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(net.minecraft.world.PersistentState.class)
public abstract class PersistentStateSaveFailureMixin {
    @Redirect(
            method = "save(Ljava/io/File;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/nbt/NbtIo;writeCompressed(Lnet/minecraft/nbt/NbtCompound;Ljava/io/File;)V"))
    private void rsfabric$injectPersistentStateSaveFailure(NbtCompound state, File file) throws IOException {
        if (Boolean.getBoolean("rsfabric.phase8.injectPersistentStateSaveFailure")
                && file.getName().equals("phase8-probe.dat")) {
            System.err.println("RS_FABRIC_PHASE8_PERSISTENT_STATE_SAVE_FAILURE_INJECTED");
            throw new IOException("Phase 8 injected PersistentState write failure");
        }
        NbtIo.writeCompressed(state, file);
    }

    @Redirect(
            method = "save(Ljava/io/File;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportPersistentStateSaveFailure(
            Logger logger, String message, Object state, Object failure) {
        if ("Could not save data {}".equals(message)) {
            Phase8SaveFailureReporter.report("PersistentState: " + message);
        }
        logger.error(message, state, failure);
    }
}
