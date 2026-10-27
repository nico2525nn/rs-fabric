package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3EntityChunkDataAccessBridge;
import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.storage.ChunkDataList;
import net.minecraft.world.storage.EntityChunkDataAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Fences entity NBT writes while keeping Vanilla's storage worker close path intact. */
@Mixin(EntityChunkDataAccess.class)
public abstract class EntityChunkDataAccessSaveFenceMixin implements M3EntityChunkDataAccessBridge {
    @Shadow
    @Final
    private ServerWorld world;

    @Override
    @Unique
    public MinecraftServer rsfabric$getServer() {
        return world.getServer();
    }

    @Override
    @Unique
    public String rsfabric$getDimension() {
        return world.getRegistryKey().getValue().toString();
    }

    @Inject(
            method = "writeChunkData(Lnet/minecraft/world/storage/ChunkDataList;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$blockUnacknowledgedEntityChunkWrite(
            ChunkDataList<?> chunkData, CallbackInfo callbackInfo) {
        MinecraftServer server = world.getServer();
        if (M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            System.err.printf(
                    "RS_FABRIC_M3_STARTUP_REJECTED_ENTITY_CHUNK_SAVE_SKIPPED world_loaded=%s "
                            + "dimension=%s chunk=%s%n",
                    M3WorldCommitPersistentState.rejectedStartupWorldWasLoaded(server),
                    world.getRegistryKey().getValue(),
                    chunkData.getChunkPos().toLong());
            callbackInfo.cancel();
            return;
        }
        M3WorldTimeSaveFence.SaveDecision decision = M3WorldTimeSaveFence.beforeDirectEntityChunkWrite(server);
        if (decision == M3WorldTimeSaveFence.SaveDecision.ALLOW) {
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_CHUNK_WRITE_%s sequence=%d dimension=%s chunk=%s "
                        + "serialization=blocked%n",
                decision == M3WorldTimeSaveFence.SaveDecision.QUARANTINE ? "QUARANTINED" : "DEFERRED",
                M3WorldTimeSaveFence.pendingSequence(server),
                world.getRegistryKey().getValue(),
                chunkData.getChunkPos().toLong());
        callbackInfo.cancel();
    }

    @Inject(method = "close()V", at = @At("RETURN"), require = 1, expect = 1)
    private void rsfabric$recordEntityWorkerClosed(CallbackInfo callbackInfo) {
        M3WorldTimeSaveFence.entityWorkerClosed(
                world.getServer(), world.getRegistryKey().getValue().toString());
    }
}
