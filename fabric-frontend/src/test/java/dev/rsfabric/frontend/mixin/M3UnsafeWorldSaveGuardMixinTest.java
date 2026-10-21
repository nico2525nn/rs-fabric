package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.Inject;

final class M3UnsafeWorldSaveGuardMixinTest {
    @Test
    void worldSaveGuardCancelsTheExactSaveBodyAtItsEntry() {
        Inject injection = Arrays.stream(ServerWorldTickGateMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Inject.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method()).contains("save(Lnet/minecraft/util/ProgressListener;ZZ)V"))
                .findFirst()
                .orElseThrow();

        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void chunkSerializerGuardCancelsBeforeTheChunkIsSerializedOrQueued() {
        Inject injection = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Inject.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method())
                                .contains("save(Lnet/minecraft/world/chunk/Chunk;)Z"))
                .findFirst()
                .orElseThrow();

        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }
}
