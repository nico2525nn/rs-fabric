package dev.rsfabric.m3ticktrace.mixin;

import net.minecraft.server.world.ChunkTicketManager;
import net.minecraft.server.world.ServerChunkManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the vanilla ticket manager for the chunk-state trace only. */
@Mixin(ServerChunkManager.class)
public interface ChunkManagerAccessor {
    @Accessor("ticketManager")
    ChunkTicketManager rsfabric$getTicketManager();
}
