package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.Inject;

final class M3PlayerBreakCallbackInterestMixinTest {
    @Test
    void observesBothArrayBackedEventRegistrationOverloads() throws NoSuchMethodException {
        Method defaultPhase = M3PlayerBreakCallbackInterestMixin.class.getDeclaredMethod(
                "rsfabric$afterDefaultPhaseRegistration", Object.class,
                org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
        Method namedPhase = M3PlayerBreakCallbackInterestMixin.class.getDeclaredMethod(
                "rsfabric$afterNamedPhaseRegistration", net.minecraft.util.Identifier.class, Object.class,
                org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
        Inject defaultInjection = defaultPhase.getAnnotation(Inject.class);
        Inject namedInjection = namedPhase.getAnnotation(Inject.class);

        assertNotNull(defaultInjection);
        assertNotNull(namedInjection);
        assertEquals("register(Ljava/lang/Object;)V", defaultInjection.method()[0]);
        assertEquals("register(Lnet/minecraft/util/Identifier;Ljava/lang/Object;)V", namedInjection.method()[0]);
        assertEquals(1, defaultInjection.require());
        assertEquals(1, namedInjection.require());
    }
}
