package dev.rsfabric.noop.mixin;

import java.nio.file.Path;

import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Adversarial fixture that redirects the Session constructor's filesystem path. */
@Mixin(LevelStorage.Session.class)
public abstract class SessionConstructorOverwriteMixin {
    @ModifyVariable(
            method = "<init>(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V",
            at = @At("HEAD"),
            argsOnly = true,
            ordinal = 0)
    private static Path rsfabric$redirectSessionPath(Path original) {
        System.err.println("RS_FABRIC_PHASE8_SESSION_CONSTRUCTOR_OVERWRITE_MARKER");
        String decoyPath = System.getenv("RS_FABRIC_SESSION_PATH_DECOY");
        return decoyPath == null || decoyPath.isBlank() ? original : Path.of(decoyPath);
    }
}
