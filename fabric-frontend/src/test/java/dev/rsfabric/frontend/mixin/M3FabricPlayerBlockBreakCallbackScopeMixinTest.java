package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Method;

import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

final class M3FabricPlayerBlockBreakCallbackScopeMixinTest {
    @Test
    void scopesTheExactFabricAfterCallbackDispatch() throws NoSuchMethodException {
        Method callback = M3FabricPlayerBlockBreakCallbackScopeMixin.class.getDeclaredMethod(
                "rsfabric$scopeFabricBlockBreakCallback",
                PlayerBlockBreakEvents.After.class,
                World.class,
                PlayerEntity.class,
                BlockPos.class,
                BlockState.class,
                BlockEntity.class);
        Redirect redirect = callback.getAnnotation(Redirect.class);

        assertNotNull(redirect);
        assertEquals(1, redirect.require());
        assertEquals(1, redirect.expect());
        assertEquals("tryBreakBlock(Lnet/minecraft/util/math/BlockPos;)Z", redirect.method()[0]);
        assertEquals(1, redirect.at().length);
        At invocation = redirect.at()[0];
        assertEquals("INVOKE", invocation.value());
        assertEquals(
                "Lnet/fabricmc/fabric/api/event/player/PlayerBlockBreakEvents$After;"
                        + "afterBlockBreak(Lnet/minecraft/world/World;"
                        + "Lnet/minecraft/entity/player/PlayerEntity;"
                        + "Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;"
                        + "Lnet/minecraft/block/entity/BlockEntity;)V",
                invocation.target());
    }
}
