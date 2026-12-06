package dev.rsfabric.m3ticktrace.mixin;

import net.minecraft.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the vanilla entity age for the trace only. */
@Mixin(Entity.class)
public interface EntityAgeAccessor {
    @Accessor("age")
    int rsfabric$getAge();
}
