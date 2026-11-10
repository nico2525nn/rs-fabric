package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Opt-in observation of real player-action packets on the Java handler bound to the Rust session. */
@Mixin(ServerPlayNetworkHandler.class)
public abstract class M3PlayerActionProbeMixin {
    @Inject(
            method = "onPlayerAction(Lnet/minecraft/network/packet/c2s/play/PlayerActionC2SPacket;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerPlayerInteractionManager;processBlockBreakingAction(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/network/packet/c2s/play/PlayerActionC2SPacket$Action;Lnet/minecraft/util/math/Direction;II)V"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$observeM3PlayerAction(PlayerActionC2SPacket packet, CallbackInfo callbackInfo) {
        if (!M3PlayerSessionBridge.observePlayerAction((ServerPlayNetworkHandler) (Object) this, packet)) {
            callbackInfo.cancel();
        }
    }

    @Inject(
            method = "onPlayerAction(Lnet/minecraft/network/packet/c2s/play/PlayerActionC2SPacket;)V",
            at = @At("TAIL"),
            require = 1,
            expect = 1)
    private void rsfabric$acknowledgeM3PlayerActionAbortAfterVanillaReturns(
            PlayerActionC2SPacket packet, CallbackInfo callbackInfo) {
        M3PlayerSessionBridge.acknowledgeObservedPlayerActionAbort((ServerPlayNetworkHandler) (Object) this);
    }

    @Inject(
            method = "onPlayerInteractBlock(Lnet/minecraft/network/packet/c2s/play/PlayerInteractBlockC2SPacket;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/network/ServerPlayerInteractionManager;interactBlock"
                            + "(Lnet/minecraft/server/network/ServerPlayerEntity;Lnet/minecraft/world/World;"
                            + "Lnet/minecraft/item/ItemStack;Lnet/minecraft/util/Hand;"
                            + "Lnet/minecraft/util/hit/BlockHitResult;)Lnet/minecraft/util/ActionResult;"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$observeM3PlayerBlockPlacement(
            PlayerInteractBlockC2SPacket packet, CallbackInfo callbackInfo) {
        if (!M3PlayerSessionBridge.observePlayerBlockPlacement(
                (ServerPlayNetworkHandler) (Object) this, packet)) {
            callbackInfo.cancel();
        }
    }
}
