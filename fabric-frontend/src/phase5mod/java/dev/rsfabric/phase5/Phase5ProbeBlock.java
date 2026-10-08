package dev.rsfabric.phase5;

import net.minecraft.block.AbstractBlock;
import net.minecraft.block.BlockWithEntity;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.util.math.BlockPos;

public final class Phase5ProbeBlock extends BlockWithEntity {
    public Phase5ProbeBlock(AbstractBlock.Settings settings) {
        super(settings);
    }

    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return Phase5OwnershipProbeMod.instantiateRegisteredFactory(pos, state);
    }
}
