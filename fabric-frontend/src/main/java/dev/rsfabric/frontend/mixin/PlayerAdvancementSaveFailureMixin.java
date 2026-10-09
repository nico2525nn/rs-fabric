package dev.rsfabric.frontend.mixin;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(net.minecraft.advancement.PlayerAdvancementTracker.class)
public abstract class PlayerAdvancementSaveFailureMixin {
    @Redirect(
            method = "save()V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/nio/file/Files;newBufferedWriter(Ljava/nio/file/Path;Ljava/nio/charset/Charset;[Ljava/nio/file/OpenOption;)Ljava/io/BufferedWriter;"))
    private java.io.BufferedWriter rsfabric$injectAdvancementSaveFailure(
            Path file, Charset charset, OpenOption[] options) throws IOException {
        if (Boolean.getBoolean("rsfabric.phase8.injectAdvancementSaveFailure")
                && file.getFileName().toString().equals("phase8-probe-advancements.json")) {
            System.err.println("RS_FABRIC_PHASE8_ADVANCEMENT_SAVE_FAILURE_INJECTED");
            throw new IOException("Phase 8 injected advancement write failure");
        }
        return Files.newBufferedWriter(file, charset, options);
    }

    @Redirect(
            method = "save()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V",
                    remap = false))
    private void rsfabric$reportAdvancementSaveFailure(
            Logger logger, String message, Object file, Object failure) {
        if ("Couldn't save player advancements to {}".equals(message)) {
            Phase8SaveFailureReporter.report("PlayerAdvancementTracker: " + message);
        }
        logger.error(message, file, failure);
    }
}
