package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3EntityChunkDataAccessBridge;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerEntityManager;
import net.minecraft.world.storage.ChunkDataAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Consumer;

/** Keeps quarantined entity chunks in memory while still allowing their I/O worker to close. */
@Mixin(ServerEntityManager.class)
public abstract class ServerEntityManagerSaveFenceMixin {
    @Shadow
    @Final
    private ChunkDataAccess<?> dataAccess;

    @Inject(
            method = "trySave(JLjava/util/function/Consumer;)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$deferEntityChunkUnload(long chunkPos, Consumer<?> onUnload,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        MinecraftServer server = rsfabric$owningServer();
        M3WorldTimeSaveFence.SaveDecision decision = M3WorldTimeSaveFence.beforeEntityChunkSave(server);
        if (decision == M3WorldTimeSaveFence.SaveDecision.ALLOW) {
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_ENTITY_CHUNK_UNLOAD_%s sequence=%d chunk=%d state_retained=true%n",
                decision == M3WorldTimeSaveFence.SaveDecision.QUARANTINE ? "QUARANTINED" : "DEFERRED",
                M3WorldTimeSaveFence.pendingSequence(server),
                chunkPos);
        callbackInfo.setReturnValue(false);
    }

    @Inject(method = "flush()V", at = @At("HEAD"), cancellable = true, require = 1, expect = 1)
    private void rsfabric$skipUnsafeEntityFlush(CallbackInfo callbackInfo) {
        MinecraftServer server = rsfabric$owningServer();
        M3WorldTimeSaveFence.SaveDecision decision = M3WorldTimeSaveFence.beforeEntityManagerFlush(server);
        if (decision == M3WorldTimeSaveFence.SaveDecision.ALLOW) {
            return;
        }
        M3WorldTimeSaveFence.reportEntityFlushSkipped(
                server, ((M3EntityChunkDataAccessBridge) dataAccess).rsfabric$getDimension());
        callbackInfo.cancel();
    }

    @Unique
    private MinecraftServer rsfabric$owningServer() {
        if (!(dataAccess instanceof M3EntityChunkDataAccessBridge bridge)) {
            throw new IllegalStateException(
                    "M3 entity save fence cannot identify the ServerEntityManager data access owner");
        }
        return bridge.rsfabric$getServer();
    }
}
