package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import dev.rsfabric.frontend.M3PlayerManagerSaveInvoker;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Extends the opt-in M3 persistence fence to vanilla player, stats, and advancement saves. */
@Mixin(PlayerManager.class)
public abstract class PlayerManagerSaveGuardMixin implements M3PlayerManagerSaveInvoker {
    @Inject(
            method = "saveAllPlayerData()V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$guardM3SaveAllPlayerData(CallbackInfo callbackInfo) {
        PlayerManager manager = (PlayerManager) (Object) this;
        rsfabric$cancelM3PlayerSave(manager, "all", null, callbackInfo);
    }

    @Inject(
            method = "savePlayerData(Lnet/minecraft/server/network/ServerPlayerEntity;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$guardM3SavePlayerData(ServerPlayerEntity player, CallbackInfo callbackInfo) {
        PlayerManager manager = (PlayerManager) (Object) this;
        rsfabric$cancelM3PlayerSave(manager, "single:" + player.getUuid(), player, callbackInfo);
    }

    @Override
    @Invoker("savePlayerData")
    public abstract void rsfabric$invokeSavePlayerData(ServerPlayerEntity player);

    @Unique
    private static void rsfabric$cancelM3PlayerSave(
            PlayerManager manager, String scope, ServerPlayerEntity player, CallbackInfo callbackInfo) {
        M3WorldTimeSaveFence.SaveDecision decision = player == null
                ? M3WorldTimeSaveFence.beforePlayerSave(manager.getServer())
                : M3WorldTimeSaveFence.beforePlayerSave(manager.getServer(), player);
        if (decision == M3WorldTimeSaveFence.SaveDecision.ALLOW) {
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_SAVE_%s scope=%s sequence=%d%n",
                decision == M3WorldTimeSaveFence.SaveDecision.QUARANTINE ? "QUARANTINED" : "DEFERRED",
                scope,
                M3WorldTimeSaveFence.pendingSequence(manager.getServer()));
        callbackInfo.cancel();
    }
}
