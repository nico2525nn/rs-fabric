package dev.rsfabric.frontend;

import net.minecraft.server.world.ChunkHolder;
import net.minecraft.world.chunk.Chunk;

import java.util.concurrent.CompletableFuture;

/** Exact pinned-Minecraft unload callback arguments retained until its chunk save is safe. */
public record M3PendingChunkUnload(
        ChunkHolder holder, CompletableFuture<?> savingFuture, long chunkPos, Chunk chunk) {}
