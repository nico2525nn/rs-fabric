package dev.rsfabric.m3ticktrace.mixin;

import net.minecraft.server.world.ChunkHolder;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Reads the chunk holder for the chunk-state trace only. */
@Mixin(ThreadedAnvilChunkStorage.class)
public interface AnvilChunkStorageAccessor {
    @Invoker("getChunkHolder")
    ChunkHolder rsfabric$getChunkHolder(long pos);
}
