package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.block.BlockState;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.WorldChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Refuses direct WorldChunk block writes to Rust-tracked M3 cells that bypass World.setBlockState,
 * such as ChunkRegion and WrapperProtoChunk worldgen writes into a loaded chunk.
 */
@Mixin(WorldChunk.class)
public abstract class M3WorldChunkBlockWriteGuardMixin {
    @Inject(
            method = "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;Z)Lnet/minecraft/block/BlockState;",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$guardDirectTrackedCellWrite(
            BlockPos position,
            BlockState nextState,
            boolean moved,
            CallbackInfoReturnable<BlockState> callbackInfo) {
        World world = ((WorldChunk) (Object) this).getWorld();
        ServerWorld serverWorld = world instanceof ServerWorld candidate ? candidate : null;
        if (!M3PlayerSessionBridge.allowDirectWorldChunkBlockWrite(serverWorld, position)) {
            callbackInfo.setReturnValue(null);
        }
    }
}
