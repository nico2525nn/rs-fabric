package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.rsfabric.frontend.M3DeferredChunkUnloadStorage;
import dev.rsfabric.frontend.M3DeferredChunkUnloadQueue;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.Inject;

final class M3UnsafeWorldSaveGuardMixinTest {
    @Test
    void worldSaveObserverAllowsUnrelatedWorldAndChunkDataToSave() {
        Inject injection = Arrays.stream(ServerWorldTickGateMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Inject.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method()).contains("save(Lnet/minecraft/util/ProgressListener;ZZ)V"))
                .findFirst()
                .orElseThrow();

        assertEquals("HEAD", injection.at()[0].value());
        assertFalse(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void successfulMinecraftWorldSaveCompletesDeferredSaveRequests() {
        Inject injection = Arrays.stream(MinecraftServerTickGateMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Inject.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method()).contains("save(ZZZ)Z"))
                .findFirst()
                .orElseThrow();

        assertEquals("RETURN", injection.at()[0].value());
        assertFalse(injection.cancellable());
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

    @Test
    void guardedUnloadIsDeferredBeforeItsCallbackCanRemoveTheChunk() {
        Inject injection = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Inject.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method()).contains(
                                "method_18843(Lnet/minecraft/server/world/ChunkHolder;"
                                        + "Ljava/util/concurrent/CompletableFuture;JLnet/minecraft/world/chunk/Chunk;)V"))
                .findFirst()
                .orElseThrow();

        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertTrue(M3DeferredChunkUnloadStorage.class.isAssignableFrom(ThreadedAnvilChunkStorageSaveGuardMixin.class));
    }

    @Test
    void unloadCallbackCanOnlyBeReplayedThroughPinnedMinecraftUnloadMethod() {
        Invoker invoker = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Invoker.class))
                .filter(candidate -> candidate != null)
                .findFirst()
                .orElseThrow();

        assertEquals("method_18843", invoker.value());
    }

    @Test
    void exactUnloadCallbackWaitsForProtectionToClearAndIsReplayedOnce() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();
        AtomicBoolean protectedChunk = new AtomicBoolean(true);
        List<String> retried = new ArrayList<>();

        assertTrue(queue.deferIfProtected(9L, "unload-callback", ignored -> protectedChunk.get()));
        queue.retryReady(ignored -> protectedChunk.get(), retried::add);
        assertTrue(retried.isEmpty());
        assertEquals(1, queue.size());

        protectedChunk.set(false);
        queue.retryReady(ignored -> protectedChunk.get(), retried::add);
        assertEquals(List.of("unload-callback"), retried);
        queue.retryReady(ignored -> protectedChunk.get(), retried::add);
        assertEquals(List.of("unload-callback"), retried);
        assertEquals(0, queue.size());
    }

    @Test
    void failedCallbackRetryRemainsQueuedForTheNextServerBoundary() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();
        List<String> retried = new ArrayList<>();
        assertTrue(queue.deferIfProtected(11L, "unload-callback", ignored -> true));

        assertThrows(IllegalStateException.class, () -> queue.retryReady(
                ignored -> false,
                ignored -> {
                    throw new IllegalStateException("injected callback failure");
                }));
        assertEquals(1, queue.size());

        queue.retryReady(ignored -> false, retried::add);
        assertEquals(List.of("unload-callback"), retried);
        assertEquals(0, queue.size());
    }

    @Test
    void unrelatedChunkUnloadIsNotDeferred() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();

        assertFalse(queue.deferIfProtected(10L, "unrelated", ignored -> false));
        queue.retryReady(ignored -> false, ignored -> {
            throw new AssertionError("unrelated unload callback must not be queued");
        });
        assertEquals(0, queue.size());
    }
}
