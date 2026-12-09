package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;

import net.minecraft.server.WorldGenerationProgressListener;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

final class M3SpawnPreparationRegistrationMixinTest {
    @Test
    void registersTheWorldCellStateAtTheHeadOfSpawnPreparation() throws NoSuchMethodException {
        Method register = M3SpawnPreparationRegistrationMixin.class.getDeclaredMethod(
                "rsfabric$registerBeforeSpawnPreparation",
                WorldGenerationProgressListener.class,
                CallbackInfo.class);
        Inject injection = register.getAnnotation(Inject.class);

        assertNotNull(injection);
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertEquals(
                "prepareStartRegion(Lnet/minecraft/server/WorldGenerationProgressListener;)V",
                injection.method()[0]);
        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.at().length == 1);
        assertEquals(At.class, injection.at()[0].annotationType());
    }
}
