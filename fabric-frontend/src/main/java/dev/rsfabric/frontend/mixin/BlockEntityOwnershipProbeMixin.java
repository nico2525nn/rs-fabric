package dev.rsfabric.frontend.mixin;

import net.minecraft.block.entity.BlockEntity;
import dev.rsfabric.frontend.access.Phase5BlockEntityAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(BlockEntity.class)
public abstract class BlockEntityOwnershipProbeMixin implements Phase5BlockEntityAccess {
    @Unique
    private long rsfabric$phase5OwnershipState;

    @Override
    public long rsfabric$getPhase5OwnershipState() {
        return rsfabric$phase5OwnershipState;
    }

    @Override
    public void rsfabric$setPhase5OwnershipState(long value) {
        rsfabric$phase5OwnershipState = value;
    }
}
