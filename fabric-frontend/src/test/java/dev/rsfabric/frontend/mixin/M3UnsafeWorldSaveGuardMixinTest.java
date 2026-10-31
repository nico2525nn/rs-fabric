package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import dev.rsfabric.frontend.M3DeferredChunkUnloadStorage;
import dev.rsfabric.frontend.M3DeferredChunkUnloadQueue;
import net.minecraft.world.chunk.Chunk;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.gen.Invoker;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;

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
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void successfulMinecraftWorldSaveCompletesDeferredSaveRequests() {
        Inject injection = Arrays.stream(MinecraftServerTickGateMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$completeM3DeferredSavesAfterWorldSave"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertEquals("RETURN", injection.at()[0].value());
        assertFalse(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void durableReceiptHookRunsAtTheMinecraftSaveReturnAfterExactParticipantSave() {
        var hook = Arrays.stream(MinecraftServerTickGateMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$acknowledgeM3DurableCommitAfterExactParticipantSave"))
                .findFirst()
                .orElseThrow();
        Inject injection = hook.getAnnotation(Inject.class);

        assertTrue(injection != null);
        assertTrue(Arrays.asList(injection.method()).contains("save(ZZZ)Z"));
        assertEquals("RETURN", injection.at()[0].value());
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
                                .contains("save(Lnet/minecraft/world/chunk/Chunk;)Z")
                        && candidate.at()[0].value().equals("HEAD"))
                .findFirst()
                .orElseThrow();

        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void rejectedWorldTimeQuarantineCancelsDirectChunkSerialization() {
        Inject injection = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$blockUnsafeChunkSerialization"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertTrue(Arrays.asList(injection.method()).contains("save(Lnet/minecraft/world/chunk/Chunk;)Z"));
        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void entityChunkWriterIsCancelledBeforeItCanQueueEntityNbt() {
        Inject injection = Arrays.stream(EntityChunkDataAccessSaveFenceMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$blockUnacknowledgedEntityChunkWrite"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertTrue(Arrays.asList(injection.method()).contains(
                "writeChunkData(Lnet/minecraft/world/storage/ChunkDataList;)V"));
        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void quarantinedEntityFlushIsSkippedWhileDataAccessCloseRemainsEnabled() {
        Inject flush = Arrays.stream(ServerEntityManagerSaveFenceMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$skipUnsafeEntityFlush"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();
        Inject close = Arrays.stream(EntityChunkDataAccessSaveFenceMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$recordEntityWorkerClosed"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertTrue(Arrays.asList(flush.method()).contains("flush()V"));
        assertEquals("HEAD", flush.at()[0].value());
        assertTrue(flush.cancellable());
        assertEquals(1, flush.require());
        assertEquals(1, flush.expect());
        assertTrue(Arrays.asList(close.method()).contains("close()V"));
        assertEquals("RETURN", close.at()[0].value());
        assertFalse(close.cancellable());
        assertEquals(1, close.require());
        assertEquals(1, close.expect());
    }

    @Test
    void entityChunkUnloadCannotSerializeWhileItsWorldTickIsUnacknowledged() {
        Inject injection = Arrays.stream(ServerEntityManagerSaveFenceMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$deferEntityChunkUnload"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertTrue(Arrays.asList(injection.method()).contains("trySave(JLjava/util/function/Consumer;)Z"));
        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void markerWriteTracksTheDimensionWorkerBarrierWithoutJoiningOnTheServerThread() {
        Inject injection = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$trackM3MarkerRegionWrite"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertFalse(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
        assertEquals("INVOKE", injection.at()[0].value());
        assertEquals(
                "Lnet/minecraft/server/world/ThreadedAnvilChunkStorage;setNbt("
                        + "Lnet/minecraft/util/math/ChunkPos;Lnet/minecraft/nbt/NbtCompound;)V",
                injection.at()[0].target());
        assertEquals(org.spongepowered.asm.mixin.injection.At.Shift.AFTER, injection.at()[0].shift());
        assertTrue(Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .anyMatch(method -> method.getName().equals("rsfabric$completeMarkerWriteOnServerThread")));
        assertFalse(Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .anyMatch(method -> method.getName().equals("rsfabric$waitForM3MarkerRegionWrite")));
    }

    @Test
    void pendingDimensionWorkerBarrierDefersTheNextM3TickBeforeRequestingAnotherRustPermit() {
        Inject injection = Arrays.stream(MinecraftServerTickGateMixin.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("rsfabric$admitM3Tick"))
                .map(method -> method.getAnnotation(Inject.class))
                .findFirst()
                .orElseThrow();

        assertTrue(Arrays.asList(injection.method()).contains("tick(Ljava/util/function/BooleanSupplier;)V"));
        assertEquals("HEAD", injection.at()[0].value());
        assertTrue(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void chunkSerializerReturnRecordsExactChunkPersistenceResult() {
        Inject injection = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Inject.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method())
                                .contains("save(Lnet/minecraft/world/chunk/Chunk;)Z")
                        && candidate.at()[0].value().equals("RETURN"))
                .findFirst()
                .orElseThrow();

        assertFalse(injection.cancellable());
        assertEquals(1, injection.require());
        assertEquals(1, injection.expect());
    }

    @Test
    void guardedChunkDirtyBitIsRetainedAcrossVanillaSerializationAttempt() {
        Redirect redirect = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Redirect.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method())
                                .contains("save(Lnet/minecraft/world/chunk/Chunk;)Z"))
                .findFirst()
                .orElseThrow();

        assertEquals("INVOKE", redirect.at()[0].value());
        assertEquals("Lnet/minecraft/world/chunk/Chunk;setNeedsSaving(Z)V", redirect.at()[0].target());
        assertEquals(1, redirect.require());
        assertEquals(1, redirect.expect());
    }

    @Test
    void liveFailureProbeRedirectsThePinnedExactChunkSerializerCall() {
        Redirect redirect = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class.getDeclaredMethods())
                .map(method -> method.getAnnotation(Redirect.class))
                .filter(candidate -> candidate != null
                        && Arrays.asList(candidate.method())
                                .contains("save(Lnet/minecraft/world/chunk/Chunk;)Z")
                        && candidate.at()[0].target().startsWith("Lnet/minecraft/world/ChunkSerializer;serialize("))
                .findFirst()
                .orElseThrow();

        assertEquals("INVOKE", redirect.at()[0].value());
        assertEquals(
                "Lnet/minecraft/world/ChunkSerializer;serialize(Lnet/minecraft/server/world/ServerWorld;"
                        + "Lnet/minecraft/world/chunk/Chunk;)Lnet/minecraft/nbt/NbtCompound;",
                redirect.at()[0].target());
        assertEquals(1, redirect.require());
        assertEquals(1, redirect.expect());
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
                .filter(candidate -> candidate != null && candidate.value().equals("method_18843"))
                .findFirst()
                .orElseThrow();

        assertEquals("method_18843", invoker.value());
    }

    @Test
    void exactChunkPersistenceUsesPinnedPrivateChunkSerializer() {
        java.lang.reflect.Method invokerMethod = Arrays.stream(ThreadedAnvilChunkStorageSaveGuardMixin.class
                        .getDeclaredMethods())
                .filter(method -> {
                    Invoker candidate = method.getAnnotation(Invoker.class);
                    return candidate != null && candidate.value().equals("save");
                })
                .findFirst()
                .orElseThrow();

        assertEquals(boolean.class, invokerMethod.getReturnType());
        assertEquals(List.of(Chunk.class), Arrays.asList(invokerMethod.getParameterTypes()));
    }

    @Test
    void exactUnloadCallbackWaitsForProtectionToClearAndIsReplayedOnce() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();
        AtomicBoolean protectedChunk = new AtomicBoolean(true);
        List<String> retried = new ArrayList<>();

        assertTrue(queue.deferIfProtected(9L, "unload-callback", ignored -> protectedChunk.get()));
        queue.retryReady(ignored -> protectedChunk.get(), (chunkPos, callback) -> retried.add(callback));
        assertTrue(retried.isEmpty());
        assertEquals(1, queue.size());

        protectedChunk.set(false);
        queue.retryReady(ignored -> protectedChunk.get(), (chunkPos, callback) -> retried.add(callback));
        assertEquals(List.of("unload-callback"), retried);
        queue.retryReady(ignored -> protectedChunk.get(), (chunkPos, callback) -> retried.add(callback));
        assertEquals(List.of("unload-callback"), retried);
        assertEquals(0, queue.size());
    }

    @Test
    void replayCanDeferAnotherUnloadWithoutInvalidatingTheActiveIteration() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();
        Set<Long> protectedChunks = new HashSet<>(Set.of(9L));
        List<String> retried = new ArrayList<>();
        assertTrue(queue.deferIfProtected(9L, "first", protectedChunks::contains));
        protectedChunks.remove(9L);

        queue.retryReady(protectedChunks::contains, (chunkPos, callback) -> {
            retried.add(callback);
            if (callback.equals("first")) {
                protectedChunks.add(10L);
                assertTrue(queue.deferIfProtected(10L, "nested", protectedChunks::contains));
                queue.retryReady(ignored -> false, (nestedChunkPos, nestedCallback) -> {
                    retried.add("nested-boundary:" + nestedCallback);
                    return true;
                });
            }
            return true;
        });

        assertEquals(List.of("first"), retried);
        assertEquals(1, queue.size());
        protectedChunks.remove(10L);
        queue.retryReady(protectedChunks::contains, (chunkPos, callback) -> {
            retried.add(callback);
            return true;
        });
        assertEquals(List.of("first", "nested"), retried);
        assertEquals(0, queue.size());
    }

    @Test
    void failedReplayRetainsTheCurrentAndUnprocessedCallbacksBeforeNestedUnloads() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();
        Set<Long> protectedChunks = new HashSet<>(Set.of(9L, 10L));
        List<String> retried = new ArrayList<>();
        assertTrue(queue.deferIfProtected(9L, "first", protectedChunks::contains));
        assertTrue(queue.deferIfProtected(10L, "second", protectedChunks::contains));
        protectedChunks.remove(9L);

        assertThrows(IllegalStateException.class, () -> queue.retryReady(
                protectedChunks::contains,
                (chunkPos, callback) -> {
                    retried.add(callback);
                    protectedChunks.add(11L);
                    assertTrue(queue.deferIfProtected(11L, "nested", protectedChunks::contains));
                    throw new IllegalStateException("injected replay failure");
                }));

        assertEquals(List.of("first"), retried);
        assertEquals(3, queue.size());
        queue.retryReady(protectedChunks::contains, (chunkPos, callback) -> {
            retried.add(callback);
            return true;
        });
        assertEquals(List.of("first", "first"), retried);
        assertEquals(2, queue.size());

        protectedChunks.clear();
        queue.retryReady(protectedChunks::contains, (chunkPos, callback) -> {
            retried.add(callback);
            return true;
        });
        assertEquals(List.of("first", "first", "second", "nested"), retried);
        assertEquals(0, queue.size());
    }

    @Test
    void failedCallbackRetryRemainsQueuedForTheNextServerBoundary() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();
        List<String> retried = new ArrayList<>();
        assertTrue(queue.deferIfProtected(11L, "unload-callback", ignored -> true));

        assertThrows(IllegalStateException.class, () -> queue.retryReady(
                ignored -> false,
                (chunkPos, callback) -> {
                    throw new IllegalStateException("injected callback failure");
                }));
        assertEquals(1, queue.size());

        queue.retryReady(ignored -> false, (chunkPos, callback) -> retried.add(callback));
        assertEquals(List.of("unload-callback"), retried);
        assertEquals(0, queue.size());
    }

    @Test
    void unrelatedChunkUnloadIsNotDeferred() {
        M3DeferredChunkUnloadQueue<String> queue = new M3DeferredChunkUnloadQueue<>();

        assertFalse(queue.deferIfProtected(10L, "unrelated", ignored -> false));
        queue.retryReady(ignored -> false, (chunkPos, callback) -> {
            throw new AssertionError("unrelated unload callback must not be queued");
        });
        assertEquals(0, queue.size());
    }
}
