package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;

import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

final class M3PlayerActionProbeMixinTest {
    private static final String PLAYER_ACTION_METHOD =
            "onPlayerAction(Lnet/minecraft/network/packet/c2s/play/PlayerActionC2SPacket;)V";
    private static final String SERVER_THREAD_ACTION_DISPATCH =
            "Lnet/minecraft/server/network/ServerPlayerInteractionManager;processBlockBreakingAction"
                    + "(Lnet/minecraft/util/math/BlockPos;"
                    + "Lnet/minecraft/network/packet/c2s/play/PlayerActionC2SPacket$Action;"
                    + "Lnet/minecraft/util/math/Direction;II)V";
    private static final String PLAYER_BLOCK_INTERACT_METHOD =
            "onPlayerInteractBlock(Lnet/minecraft/network/packet/c2s/play/PlayerInteractBlockC2SPacket;)V";
    private static final String VANILLA_BLOCK_INTERACT_DISPATCH =
            "Lnet/minecraft/server/network/ServerPlayerInteractionManager;interactBlock"
                    + "(Lnet/minecraft/server/network/ServerPlayerEntity;Lnet/minecraft/world/World;"
                    + "Lnet/minecraft/item/ItemStack;Lnet/minecraft/util/Hand;"
                    + "Lnet/minecraft/util/hit/BlockHitResult;)Lnet/minecraft/util/ActionResult;";

    @Test
    void observesOnlyAfterVanillasMainThreadHandoffAtTheBlockActionDispatch() throws NoSuchMethodException {
        Method observer = M3PlayerActionProbeMixin.class.getDeclaredMethod(
                "rsfabric$observeM3PlayerAction", PlayerActionC2SPacket.class, CallbackInfo.class);
        Inject injection = observer.getAnnotation(Inject.class);

        assertNotNull(injection);
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertEquals(PLAYER_ACTION_METHOD, injection.method()[0]);
        assertEquals(1, injection.at().length);

        At point = injection.at()[0];
        assertEquals("INVOKE", point.value());
        assertEquals(SERVER_THREAD_ACTION_DISPATCH, point.target());
    }

    @Test
    void observesBlockPlacementAtVanillasExactItemInteractionDispatch() throws NoSuchMethodException {
        Method observer = M3PlayerActionProbeMixin.class.getDeclaredMethod(
                "rsfabric$observeM3PlayerBlockPlacement", PlayerInteractBlockC2SPacket.class, CallbackInfo.class);
        Inject injection = observer.getAnnotation(Inject.class);

        assertNotNull(injection);
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertEquals(PLAYER_BLOCK_INTERACT_METHOD, injection.method()[0]);
        assertEquals(1, injection.at().length);
        assertEquals("INVOKE", injection.at()[0].value());
        assertEquals(VANILLA_BLOCK_INTERACT_DISPATCH, injection.at()[0].target());
    }
}
