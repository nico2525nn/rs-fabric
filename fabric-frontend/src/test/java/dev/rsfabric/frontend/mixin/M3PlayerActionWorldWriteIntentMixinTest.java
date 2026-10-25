package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;

import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

final class M3PlayerActionWorldWriteIntentMixinTest {
    @Test
    void guardsTheSharedWorldChunkWriteBoundaryBeforeAnyStateMutation() throws NoSuchMethodException {
        Method guard = M3PlayerActionWorldWriteIntentMixin.class.getDeclaredMethod(
                "rsfabric$guardM3PlayerActionWorldWrite",
                BlockPos.class,
                BlockState.class,
                int.class,
                int.class,
                CallbackInfoReturnable.class);
        Inject injection = guard.getAnnotation(Inject.class);

        assertNotNull(injection);
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertEquals(
                "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
                injection.method()[0]);
        assertEquals(1, injection.at().length);
        At point = injection.at()[0];
        assertEquals("HEAD", point.value());
    }

    @Test
    void exposesTheSetterReturnBoundaryForTheCallbackCrashProbe() throws NoSuchMethodException {
        Method hook = M3PlayerActionWorldWriteIntentMixin.class.getDeclaredMethod(
                "rsfabric$crashAfterM3FabricCallbackWrite",
                BlockPos.class,
                BlockState.class,
                int.class,
                int.class,
                CallbackInfoReturnable.class);
        Inject injection = hook.getAnnotation(Inject.class);

        assertNotNull(injection);
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertEquals(
                "setBlockState(Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/BlockState;II)Z",
                injection.method()[0]);
        assertEquals(1, injection.at().length);
        assertEquals("RETURN", injection.at()[0].value());
    }
}
