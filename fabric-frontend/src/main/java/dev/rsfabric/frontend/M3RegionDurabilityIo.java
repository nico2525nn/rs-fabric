package dev.rsfabric.frontend;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtTagSizeTracker;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.RegionFile;

/** Forces and reads back one exact region entry away from Minecraft's server thread. */
public final class M3RegionDurabilityIo {
    static final long SERVER_THREAD_HANDOFF_DEADLINE_MILLIS = 30_000;
    private static final long MAX_REGION_FORCE_DELAY_MILLIS = 120_000;
    private static final long MAX_REGION_CHUNK_NBT_BYTES = 16L * 1024 * 1024;
    private static final String FORCE_DELAY_ENV = "RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS";
    private static final String FORCE_FAILURE_ENV = "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE";
    private static final AtomicBoolean FORCE_DELAY_CONSUMED = new AtomicBoolean();
    private static final Pattern CANONICAL_POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]{0,8}");
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(),
            runnable -> {
                Thread thread = new Thread(runnable, "rsfabric-m3-region-durability");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());

    public record Readback(Path regionPath, long packedChunkPosition, NbtCompound chunkNbt) {
        public Readback {
            if (regionPath == null || chunkNbt == null) {
                throw new IllegalArgumentException("M3 region readback has an invalid target or payload");
            }
        }
    }

    @FunctionalInterface
    interface IoOperation<T> {
        T run() throws Exception;
    }

    private M3RegionDurabilityIo() {}

    public static CompletableFuture<Readback> forceAndReadBack(Path regionPath, ChunkPos chunkPosition) {
        if (regionPath == null || chunkPosition == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "M3 region durability I/O requires an exact region path and chunk position"));
        }
        Path target = regionPath.toAbsolutePath().normalize();
        long packedChunkPosition = chunkPosition.toLong();
        CompletableFuture<Readback> operation = submit(() -> forceAndReadBackNow(target, packedChunkPosition));
        return operation.orTimeout(SERVER_THREAD_HANDOFF_DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
    }

    static <T> CompletableFuture<T> submit(IoOperation<T> operation) {
        if (operation == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("M3 region I/O operation is required"));
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return operation.run();
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            }, EXECUTOR);
        } catch (RejectedExecutionException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private static Readback forceAndReadBackNow(Path regionPath, long packedChunkPosition) throws IOException {
        if (regionPath.getParent() == null
                || !java.nio.file.Files.isRegularFile(regionPath, LinkOption.NOFOLLOW_LINKS)
                || java.nio.file.Files.isSymbolicLink(regionPath)) {
            throw new IOException("M3 region durability target is not an exact regular region file");
        }
        applyTestDelay(regionPath);
        forceRegionArtifact(regionPath, System.getenv(FORCE_FAILURE_ENV));
        ChunkPos chunkPosition = new ChunkPos(packedChunkPosition);
        try (RegionFile region = new RegionFile(regionPath, regionPath.getParent(), true)) {
            DataInputStream input = region.getChunkInputStream(chunkPosition);
            if (input == null) {
                throw new IOException("M3 forced region file has no exact chunk entry");
            }
            try (input) {
                NbtCompound chunkNbt = NbtIo.read(input, new NbtTagSizeTracker(MAX_REGION_CHUNK_NBT_BYTES));
                return new Readback(regionPath, packedChunkPosition, chunkNbt);
            }
        }
    }

    static void forceRegionArtifact(Path regionPath, String injection) throws IOException {
        M3FileSystemDurability.forceFileAndParent(
                regionPath,
                M3FileSystemDurability.Artifact.REGION,
                (artifact, boundary, target) -> {
                    String point = "region-" + boundary.name().toLowerCase(java.util.Locale.ROOT);
                    if (point.equals(injection)) {
                        System.err.printf(
                                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=%s boundary=%s%n",
                                artifact.name().toLowerCase(java.util.Locale.ROOT),
                                boundary.name().toLowerCase(java.util.Locale.ROOT));
                        throw new IOException("injected M3 durability force failure at " + point);
                    }
                });
    }

    private static void applyTestDelay(Path regionPath) throws IOException {
        String configured = System.getenv(FORCE_DELAY_ENV);
        if (configured == null) {
            return;
        }
        if (!CANONICAL_POSITIVE_DECIMAL.matcher(configured).matches()) {
            throw new IOException("M3 test region durability delay is not canonical positive decimal");
        }
        long delayMillis;
        try {
            delayMillis = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IOException("M3 test region durability delay is invalid", error);
        }
        if (delayMillis > MAX_REGION_FORCE_DELAY_MILLIS) {
            throw new IOException("M3 test region durability delay exceeds its bound");
        }
        if (!FORCE_DELAY_CONSUMED.compareAndSet(false, true)) {
            throw new IOException("M3 test region durability delay was already consumed");
        }
        long started = System.nanoTime();
        System.out.printf(
                "RS_FABRIC_M3_REGION_DURABILITY_DELAY_STARTED source=test-delay delay_ms=%d "
                        + "region_file=%s thread=%s monotonic_ns=%d%n",
                delayMillis,
                regionPath.getFileName(),
                Thread.currentThread().getName(),
                started);
        try {
            TimeUnit.MILLISECONDS.sleep(delayMillis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("M3 test region durability delay was interrupted", error);
        }
        long completed = System.nanoTime();
        System.out.printf(
                "RS_FABRIC_M3_REGION_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms=%d "
                        + "region_file=%s thread=%s monotonic_ns=%d elapsed_ns=%d%n",
                delayMillis,
                regionPath.getFileName(),
                Thread.currentThread().getName(),
                completed,
                completed - started);
    }
}
