package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.Phase10ContaminationTracker;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.WorldChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Publishes BlockEntity world lifecycle changes into the exact type/spatial contamination map. */
@Mixin(WorldChunk.class)
abstract class WorldChunkContaminationMixin {
    @Inject(method = "setBlockEntity", at = @At("TAIL"))
    private void rsfabric$trackBlockEntity(BlockEntity blockEntity, CallbackInfo callbackInfo) {
        WorldChunk chunk = (WorldChunk) (Object) this;
        if (chunk.getBlockEntities().get(blockEntity.getPos()) == blockEntity) {
            Phase10ContaminationTracker.track(blockEntity);
        }
    }

    @Inject(method = "removeBlockEntity", at = @At("TAIL"))
    private void rsfabric$untrackRemovedBlockEntity(BlockPos position, CallbackInfo callbackInfo) {
        Phase10ContaminationTracker.untrackAt((WorldChunk) (Object) this, position);
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void rsfabric$untrackUnloadedChunk(CallbackInfo callbackInfo) {
        Phase10ContaminationTracker.untrackChunk((WorldChunk) (Object) this);
    }
}
