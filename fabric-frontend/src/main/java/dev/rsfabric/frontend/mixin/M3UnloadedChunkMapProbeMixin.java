package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Test-only simulation of a chunk leaving the loaded-position map during its save callback. */
@Mixin(WorldView.class)
public interface M3UnloadedChunkMapProbeMixin {
    @Inject(
            method = "isChunkLoaded(Lnet/minecraft/util/math/BlockPos;)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$hideExactCallbackChunkFromLoadedMap(
            BlockPos position, CallbackInfoReturnable<Boolean> callbackInfo) {
        if (M3WorldCommitPersistentState.isTestSerializerChunkUnloadedMapQuery((WorldView) (Object) this, position)) {
            callbackInfo.setReturnValue(false);
        }
    }
}
