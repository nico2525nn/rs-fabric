package dev.rsfabric.frontend.mixin;

import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes the directory retained by Minecraft's constructed world Session. */
@Mixin(LevelStorage.Session.class)
public interface Phase8LevelStorageSessionAccessor {
    @Accessor("directory")
    LevelStorage.LevelSave rsfabric$getDirectory();
}
