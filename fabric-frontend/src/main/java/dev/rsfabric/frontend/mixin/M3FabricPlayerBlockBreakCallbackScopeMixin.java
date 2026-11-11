package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.network.ServerPlayerInteractionManager;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Marks Java world writes made from Fabric's player block-break callback dispatch. */
@Mixin(value = ServerPlayerInteractionManager.class, priority = 1001)
public abstract class M3FabricPlayerBlockBreakCallbackScopeMixin {
    @Redirect(
            method = "tryBreakBlock(Lnet/minecraft/util/math/BlockPos;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/fabricmc/fabric/api/event/player/PlayerBlockBreakEvents$After;"
                            + "afterBlockBreak(Lnet/minecraft/world/World;"
                            + "Lnet/minecraft/entity/player/PlayerEntity;"
                            + "Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;"
                            + "Lnet/minecraft/block/entity/BlockEntity;)V"),
            require = 1,
            expect = 1)
    private void rsfabric$scopeFabricBlockBreakCallback(
            PlayerBlockBreakEvents.After event,
            World world,
            PlayerEntity player,
            BlockPos position,
            BlockState previousState,
            BlockEntity blockEntity) {
        M3PlayerSessionBridge.enterFabricPlayerBlockBreakCallback(world);
        try {
            event.afterBlockBreak(world, player, position, previousState, blockEntity);
        } finally {
            M3PlayerSessionBridge.exitFabricPlayerBlockBreakCallback(world);
        }
    }
}
