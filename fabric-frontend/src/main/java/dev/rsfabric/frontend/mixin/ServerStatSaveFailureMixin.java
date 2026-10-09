package dev.rsfabric.frontend.mixin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;

import dev.rsfabric.frontend.lifecycle.Phase8SaveFailureReporter;
import org.apache.commons.io.FileUtils;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(net.minecraft.stat.ServerStatHandler.class)
public abstract class ServerStatSaveFailureMixin {
    @Redirect(
            method = "save()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/apache/commons/io/FileUtils;writeStringToFile(Ljava/io/File;Ljava/lang/String;)V",
                    remap = false))
    private void rsfabric$injectStatsSaveFailure(File file, String stats) throws IOException {
        if (Boolean.getBoolean("rsfabric.phase8.injectStatsSaveFailure")
                && file.getName().equals("phase8-probe-stats.json")) {
            System.err.println("RS_FABRIC_PHASE8_STATS_SAVE_FAILURE_INJECTED");
            throw new IOException("Phase 8 injected statistics write failure");
        }
        FileUtils.writeStringToFile(file, stats, Charset.defaultCharset());
    }

    @Redirect(
            method = "save()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/slf4j/Logger;error(Ljava/lang/String;Ljava/lang/Throwable;)V",
                    remap = false))
    private void rsfabric$reportStatsSaveFailure(Logger logger, String message, Throwable failure) {
        if ("Couldn't save stats".equals(message)) {
            Phase8SaveFailureReporter.report("ServerStatHandler: " + message);
        }
        logger.error(message, failure);
    }
}
