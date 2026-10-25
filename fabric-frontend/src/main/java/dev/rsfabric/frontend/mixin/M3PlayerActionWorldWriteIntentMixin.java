package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Restricts the opt-in durable action to its forced Vanilla and Fabric callback writes. */
@Mixin(World.class)
public abstract class M3PlayerActionWorldWriteIntentMixin {
    @Inject(
            method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$guardM3PlayerActionWorldWrite(
            BlockPos position,
            BlockState nextState,
            int flags,
            int maxUpdateDepth,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        World world = (World) (Object) this;
        if (!M3PlayerSessionBridge.allowDurablePlayerActionBlockWrite(world, position, nextState)
                || M3PlayerSessionBridge.injectDurablePlayerActionWorldWriteFailureBeforeMutation(
                        world, position, nextState)) {
            callbackInfo.setReturnValue(false);
        }
    }

    @Inject(
            method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$crashAfterM3FabricCallbackWrite(
            BlockPos position,
            BlockState nextState,
            int flags,
            int maxUpdateDepth,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        M3PlayerSessionBridge.haltAfterDurableFabricPlayerActionBlockWrite(
                (World) (Object) this,
                position,
                nextState,
                callbackInfo.getReturnValueZ());
    }
}
