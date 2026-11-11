package dev.rsfabric.m3inventory.mixin;

import dev.rsfabric.m3inventory.M3InventoryCallbackProbeMod;
import net.minecraft.server.network.ServerPlayerInteractionManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Registers a test listener after action admission to exercise the active Rust write fence. */
@Mixin(value = ServerPlayerInteractionManager.class, priority = 1001)
public abstract class M3LateCallbackRegistrationMixin {
    @Shadow @Final protected ServerWorld world;

    @Inject(
            method = "tryBreakBlock(Lnet/minecraft/util/math/BlockPos;)Z",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$registerLateCallback(BlockPos position, CallbackInfoReturnable<Boolean> callbackInfo) {
        M3InventoryCallbackProbeMod.registerLateCallbackDuringAdmittedBreak(world, position);
    }
}
