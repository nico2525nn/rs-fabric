package dev.rsfabric.phase5;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.util.math.BlockPos;

public final class Phase5ProbeBlockEntity extends BlockEntity {
    private long javaOwnedMutableState;

    public Phase5ProbeBlockEntity(BlockPos pos, BlockState state) {
        super(Phase5OwnershipProbeMod.PROBE_BLOCK_ENTITY_TYPE, pos, state);
    }

    public long advanceJavaOwnedMutableState() {
        javaOwnedMutableState++;
        return javaOwnedMutableState;
    }
}
