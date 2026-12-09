package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.block.BlockState;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.ChunkRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Refuses worldgen writes into Rust-tracked M3 cells before ChunkRegion attaches a BlockEntity or marks
 * post-processing. The chunk-level guard still refuses the same write when it is reached directly.
 */
@Mixin(ChunkRegion.class)
public abstract class M3ChunkRegionBlockWriteGuardMixin {
    @Inject(
            method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$guardRegionTrackedCellWrite(
            BlockPos position,
            BlockState nextState,
            int flags,
            int maxUpdateDepth,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        ServerWorld serverWorld = ((ChunkRegion) (Object) this).toServerWorld();
        if (!M3PlayerSessionBridge.allowDirectWorldChunkBlockWrite(serverWorld, position)) {
            callbackInfo.setReturnValue(false);
        }
    }
}
