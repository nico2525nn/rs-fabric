package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import dev.rsfabric.frontend.M3PlayerManagerSaveInvoker;
import dev.rsfabric.frontend.M3PlayerManagerRemoveInvoker;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.network.ClientConnection;
import net.minecraft.registry.Registries;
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
public abstract class PlayerManagerSaveGuardMixin
        implements M3PlayerManagerSaveInvoker, M3PlayerManagerRemoveInvoker {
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

    @Inject(
            method = "savePlayerData(Lnet/minecraft/server/network/ServerPlayerEntity;)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$verifyM3InventoryCallbackPlayerDataReadback(
            ServerPlayerEntity player, CallbackInfo callbackInfo) {
        PlayerManager manager = (PlayerManager) (Object) this;
        M3PlayerSessionBridge.afterPlayerDataSave(manager.getServer(), player);
    }

    @Inject(
            method = "remove(Lnet/minecraft/server/network/ServerPlayerEntity;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$deferM3PlayerRemoval(ServerPlayerEntity player, CallbackInfo callbackInfo) {
        PlayerManager manager = (PlayerManager) (Object) this;
        M3WorldTimeSaveFence.SaveDecision decision =
                M3WorldTimeSaveFence.beforePlayerRemoval(manager.getServer(), player);
        if (decision != M3WorldTimeSaveFence.SaveDecision.DEFER) {
            // A quarantined tick must still be able to disconnect the player; its persistence is
            // already blocked by the save guards, while retaining it would strand the session.
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_REMOVAL_DEFERRED sequence=%d uuid=%s mounted=%s%n",
                M3WorldTimeSaveFence.pendingSequence(manager.getServer()),
                player.getUuid(),
                player.hasVehicle());
        callbackInfo.cancel();
    }

    @Inject(
            method = "onPlayerConnect(Lnet/minecraft/network/ClientConnection;"
                    + "Lnet/minecraft/server/network/ServerPlayerEntity;)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$observeRestoredM3RootVehicle(
            ClientConnection connection, ServerPlayerEntity player, CallbackInfo callbackInfo) {
        if (!Boolean.getBoolean("rsfabric.m3.tickGate") || !player.hasVehicle()) {
            return;
        }
        Entity rootVehicle = player.getRootVehicle();
        Entity attachedVehicle = player.getVehicle();
        String passengerUuid = "none";
        for (Entity passenger : rootVehicle.getPassengersDeep()) {
            if (passenger.getType() == EntityType.PIG) {
                passengerUuid = passenger.getUuid().toString();
                break;
            }
        }
        System.err.printf(
                "RS_FABRIC_M3_ROOT_VEHICLE_RESTORED uuid=%s mounted=true vehicle=%s vehicle_uuid=%s "
                        + "attached_uuid=%s pig_passenger_uuid=%s%n",
                player.getUuid(),
                Registries.ENTITY_TYPE.getId(rootVehicle.getType()),
                rootVehicle.getUuid().toString(),
                attachedVehicle.getUuid().toString(),
                passengerUuid);
    }

    @Override
    @Invoker("savePlayerData")
    public abstract void rsfabric$invokeSavePlayerData(ServerPlayerEntity player);

    @Override
    @Invoker("remove")
    public abstract void rsfabric$invokeRemove(ServerPlayerEntity player);

    @Unique
    private static void rsfabric$cancelM3PlayerSave(
            PlayerManager manager, String scope, ServerPlayerEntity player, CallbackInfo callbackInfo) {
        if (M3PlayerSessionBridge.shouldSuppressPlayerDataSaveForDurableReadback(manager.getServer(), player)) {
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_SAVE_DUPLICATE_SUPPRESSED scope=%s "
                            + "reason=exact-playerdata-file-readback-owned%n",
                    scope);
            callbackInfo.cancel();
            return;
        }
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
