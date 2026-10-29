package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3VanillaPlayerDataBackupCrashProbe;
import java.io.IOException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.Path;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Adds an opt-in halt immediately after vanilla moves the old playerdata file to .dat_old. */
@Mixin(targets = "net.minecraft.util.Util$5")
abstract class M3VanillaPlayerDataBackupCrashProbeMixin {
    @Redirect(
            method = "getAsBoolean()Z",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/nio/file/Files;move(Ljava/nio/file/Path;Ljava/nio/file/Path;[Ljava/nio/file/CopyOption;)Ljava/nio/file/Path;"),
            require = 1,
            expect = 1)
    private Path rsfabric$moveAndProbePlayerDataBackup(
            Path source, Path target, CopyOption[] options) throws IOException {
        Path moved = Files.move(source, target, options);
        M3VanillaPlayerDataBackupCrashProbe.haltAfterBackupRename(source, target);
        return moved;
    }
}
