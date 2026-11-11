package dev.rsfabric.frontend.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.rsfabric.frontend.M3PlayerSessionBridge;
import net.minecraft.server.network.ServerPlayerInteractionManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Scopes Java world writes to a server player's block-break execution. */
@Mixin(value = ServerPlayerInteractionManager.class, priority = 999)
public abstract class M3PlayerBlockBreakScopeMixin {
    @Shadow @Final protected ServerWorld world;

    @WrapMethod(
            method = "tryBreakBlock(Lnet/minecraft/util/math/BlockPos;)Z",
            require = 1,
            expect = 1)
    private boolean rsfabric$scopePlayerBlockBreak(BlockPos position, Operation<Boolean> original) {
        M3PlayerSessionBridge.enterPlayerBlockBreak(world);
        try {
            return original.call(position);
        } finally {
            M3PlayerSessionBridge.exitPlayerBlockBreak(world);
        }
    }
}
