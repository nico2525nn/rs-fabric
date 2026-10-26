package dev.rsfabric.frontend.mixin;

import org.spongepowered.asm.mixin.Mixin;

/** Valid no-op Mixin fixture: targets ServerPropertiesHandler but has no pre-bind injection. */
@Mixin(targets = "net.minecraft.class_3806", remap = false)
public abstract class M3ServerPropertiesSnapshotMixin {}
