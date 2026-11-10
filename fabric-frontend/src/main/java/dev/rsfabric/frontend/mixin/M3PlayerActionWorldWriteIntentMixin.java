package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Validates exact player-action writes before projecting any Rust-committed result. */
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
        if (M3PlayerSessionBridge.consumeRustWorldProjectionBodyEntry(
                world, position, nextState, flags, maxUpdateDepth)) {
            return;
        }
        if (!M3PlayerSessionBridge.allowDurablePlayerActionBlockWrite(
                world, position, nextState, flags, maxUpdateDepth)) {
            callbackInfo.setReturnValue(false);
            return;
        }
        Boolean projected = M3PlayerSessionBridge.projectAuthorizedRustPlayerActionBlockWrite(
                world, position, nextState, flags, maxUpdateDepth);
        if (projected != null) {
            callbackInfo.setReturnValue(projected);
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
        M3PlayerSessionBridge.haltAfterJavaFallbackPlayerActionBlockWrite(
                (World) (Object) this,
                position,
                nextState,
                callbackInfo.getReturnValueZ());
    }
}
