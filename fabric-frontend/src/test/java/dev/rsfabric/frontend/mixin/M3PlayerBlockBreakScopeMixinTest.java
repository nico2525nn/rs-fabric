package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.lang.reflect.Method;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class M3PlayerBlockBreakScopeMixinTest {
    @Test
    void wrapsTheFullPlayerBlockBreakExecutionAfterOtherMixins() throws NoSuchMethodException {
        Method wrapper = M3PlayerBlockBreakScopeMixin.class.getDeclaredMethod(
                "rsfabric$scopePlayerBlockBreak", BlockPos.class, Operation.class);
        WrapMethod wrapMethod = wrapper.getAnnotation(WrapMethod.class);

        assertNotNull(wrapMethod);
        assertEquals(1, wrapMethod.require());
        assertEquals(1, wrapMethod.expect());
        assertEquals("tryBreakBlock(Lnet/minecraft/util/math/BlockPos;)Z", wrapMethod.method()[0]);
    }
}
