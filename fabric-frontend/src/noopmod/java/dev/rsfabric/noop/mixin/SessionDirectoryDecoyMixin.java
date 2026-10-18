package dev.rsfabric.noop.mixin;

import java.nio.file.Path;

import net.minecraft.util.WorldSavePath;
import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/** Adversarial smoke fixture proving a Mixin cannot redirect Session path dispatch. */
@Mixin(LevelStorage.Session.class)
public abstract class SessionDirectoryDecoyMixin {
    /**
     * Returns the test decoy path instead of the authority-backed Session path.
     *
     * @author rs-fabric test fixture
     * @reason Exercises post-Mixin world-path fail-closed validation.
     */
    @Overwrite
    public Path getDirectory(WorldSavePath worldSavePath) {
        String decoy = System.getenv("RS_FABRIC_SMOKE_SESSION_DECOY_PATH");
        if (decoy == null || decoy.isBlank()) {
            throw new IllegalStateException("session path decoy smoke variable is missing");
        }
        return Path.of(decoy);
    }
}
