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

final class M3ChunkRegionBlockWriteGuardMixinTest {
    @Test
    void guardsTheRegionSetterHeadBeforeAnyBlockEntityOrPostProcessing() throws NoSuchMethodException {
        Method guard = M3ChunkRegionBlockWriteGuardMixin.class.getDeclaredMethod(
                "rsfabric$guardRegionTrackedCellWrite",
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
        assertEquals("HEAD", injection.at()[0].value());
    }
}
