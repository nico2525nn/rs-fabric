package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Arms a test-only write fault or storage-worker delay for one exact M3 region chunk. */
public final class M3RegionWriteFaultProbe {
    private static final String SHUTDOWN_DELAY_PROPERTY = "rsfabric.m3.shutdownRegionWriteDelayProbe";
    private static final String JAVA_WORKER_DELAY_PROPERTY = "rsfabric.m3.regionWriteJavaWorkerDelayProbe";
    private static final AtomicBoolean javaWorkerDelayApplied = new AtomicBoolean();

    private M3RegionWriteFaultProbe() {}

    private static String regionWriteFault(
            java.util.function.Function<M3FixtureScenario.RegionWriteFault, String> field) {
        M3FixtureScenario.RegionWriteFault fault = M3FixtureScenario.current().regionWriteFault();
        return fault == null ? null : field.apply(fault);
    }

    private static boolean enabled() {
        String mode = regionWriteFault(M3FixtureScenario.RegionWriteFault::mode);
        return "once".equals(mode) || "delay".equals(mode);
    }

    public static void armBeforePendingRegionWrite(MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (Boolean.getBoolean(SHUTDOWN_DELAY_PROPERTY)
                || !enabled()
                || !M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            return;
        }
        ChunkPos position = chunk.getPos();
        Path worldRoot = server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
        Path region = worldRoot.resolve("region")
                .resolve("r." + (position.x >> 5) + "." + (position.z >> 5) + ".mca")
                .normalize();
        if (!armExactChunkWrite(worldRoot, region, position)) {
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=%d chunk_z=%d region=%s%n",
                position.x,
                position.z,
                region);
    }

    /** Requeues one durable action chunk and arms its exact write delay at normal shutdown. */
    public static void armBeforeShutdownCommittedRegionWrite(MinecraftServer server) {
        if (!Boolean.getBoolean(SHUTDOWN_DELAY_PROPERTY)) {
            return;
        }
        if (!enabled() || !"delay".equals(regionWriteFault(M3FixtureScenario.RegionWriteFault::mode))) {
            throw new IllegalStateException("M3 shutdown region-write delay probe has no active delay shim");
        }
        if (M3WorldTimeSaveFence.pendingSequence(server) != 0 || M3WorldTimeSaveFence.isQuarantined(server)) {
            throw new IllegalStateException("M3 shutdown region-write delay probe requires a settled save fence");
        }
        M3WorldCommitPersistentState.Snapshot committed =
                M3WorldCommitPersistentState.committedSnapshotForTest(server);
        if (committed == null
                || !"minecraft:overworld".equals(committed.dimension())
                || !"minecraft:glass".equals(committed.beforeBlockId())
                || !"minecraft:air".equals(committed.afterBlockId())) {
            throw new IllegalStateException(
                    "M3 shutdown region-write delay probe requires one committed Overworld Glass-to-Air player action");
        }

        ChunkPos position = new ChunkPos(committed.x() >> 4, committed.z() >> 4);
        ServerWorld world = server.getOverworld();
        BlockPos blockPosition = new BlockPos(committed.x(), committed.y(), committed.z());
        if (world == null
                || !world.isChunkLoaded(position.x, position.z)
                || !world.getBlockState(blockPosition).isAir()) {
            throw new IllegalStateException(
                    "M3 shutdown region-write delay probe requires the exact committed Air chunk to remain loaded");
        }
        Chunk chunk = world.getChunk(position.x, position.z);
        boolean previouslyDirty = chunk.needsSaving();
        chunk.setNeedsSaving(true);
        Path worldRoot = server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
        Path region = worldRoot.resolve("region")
                .resolve("r." + (position.x >> 5) + "." + (position.z >> 5) + ".mca")
                .normalize();
        if (!armExactChunkWrite(worldRoot, region, position)) {
            throw new IllegalStateException(
                    "M3 shutdown region-write delay probe target was superseded by another chunk");
        }
        System.out.printf(
                "RS_FABRIC_M3_SHUTDOWN_REGION_CHUNK_SAVE_REQUESTED sequence=%d revision=%d "
                        + "position=%d,%d,%d chunk_x=%d chunk_z=%d block=minecraft:air "
                        + "previously_dirty=%s forced_shutdown_serialization=true%n",
                committed.sequence(),
                committed.revision(),
                committed.x(),
                committed.y(),
                committed.z(),
                position.x,
                position.z,
                previouslyDirty);
        System.out.printf(
                "RS_FABRIC_M3_SHUTDOWN_REGION_WRITE_FAULT_ARMED sequence=%d revision=%d "
                        + "position=%d,%d,%d chunk_x=%d chunk_z=%d region=%s%n",
                committed.sequence(),
                committed.revision(),
                committed.x(),
                committed.y(),
                committed.z(),
                position.x,
                position.z,
                region);
    }

    private static boolean armExactChunkWrite(Path worldRoot, Path region, ChunkPos position) {
        String armFileValue = regionWriteFault(M3FixtureScenario.RegionWriteFault::armFile);
        if (armFileValue == null || armFileValue.isBlank()) {
            throw new IllegalStateException("M3 region-write fault simulation has no owned arm file");
        }
        Path armFile = Path.of(armFileValue).toAbsolutePath().normalize();
        if (!region.startsWith(worldRoot)
                || armFile.getParent() == null
                || Files.isSymbolicLink(armFile)
                || !Files.isDirectory(armFile.getParent(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("M3 region-write fault path is outside its owned fixture");
        }

        String target = region + System.lineSeparator() + position.x + "," + position.z + System.lineSeparator();
        try {
            if (Files.exists(armFile, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(armFile, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("M3 region-write arm file is not a regular file");
                }
                String armedTarget = Files.readString(armFile);
                if (armedTarget.equals(target)) {
                    return true;
                }
                if (Boolean.getBoolean(JAVA_WORKER_DELAY_PROPERTY)
                        && isValidArmTargetForWorld(worldRoot, armedTarget)) {
                    System.out.printf(
                            "RS_FABRIC_M3_REGION_WRITE_FAULT_NON_TARGET_SKIPPED chunk_x=%d chunk_z=%d "
                                    + "region=%s armed_target=%s%n",
                            position.x,
                            position.z,
                            region,
                            armedTarget.lines().findFirst().orElse("invalid"));
                    return false;
                }
                throw new IOException("M3 region-write arm file already names another target");
            } else {
                Files.writeString(
                        armFile,
                        target,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
            }
            return true;
        } catch (IOException error) {
            throw new IllegalStateException("could not arm the exact M3 region-write fault simulation", error);
        }
    }

    static boolean isValidArmTargetForWorld(Path worldRoot, String encodedTarget) {
        String[] lines = encodedTarget.split("\\R", -1);
        if (lines.length != 3 || !lines[2].isEmpty()) {
            return false;
        }
        String[] coordinates = lines[1].split(",", -1);
        if (coordinates.length != 2) {
            return false;
        }
        try {
            ChunkPos position = new ChunkPos(Integer.parseInt(coordinates[0]), Integer.parseInt(coordinates[1]));
            Path recordedRegion = Path.of(lines[0]).toAbsolutePath().normalize();
            Path expectedRegion = worldRoot.resolve("region")
                    .resolve("r." + (position.x >> 5) + "." + (position.z >> 5) + ".mca")
                    .normalize();
            return recordedRegion.equals(expectedRegion);
        } catch (IllegalArgumentException invalidTarget) {
            return false;
        }
    }

    static boolean isExactRegionTarget(Path expectedRegion, Path actualRegionDirectory, ChunkPos position) {
        if (expectedRegion == null || actualRegionDirectory == null || position == null) {
            return false;
        }
        Path expected = expectedRegion.toAbsolutePath().normalize();
        Path actual = actualRegionDirectory.toAbsolutePath().normalize()
                .resolve("r." + (position.x >> 5) + "." + (position.z >> 5) + ".mca")
                .normalize();
        return expected.equals(actual);
    }

    public static void activateExactChunkWrite(ChunkPos position, Path regionDirectory) {
        if (!enabled() || position == null || regionDirectory == null) {
            return;
        }
        String armFileValue = regionWriteFault(M3FixtureScenario.RegionWriteFault::armFile);
        String activeFileValue = regionWriteFault(M3FixtureScenario.RegionWriteFault::activeFile);
        if (armFileValue == null || activeFileValue == null) {
            throw new IllegalStateException("M3 region-write fault has incomplete arm paths");
        }
        Path armFile = Path.of(armFileValue).toAbsolutePath().normalize();
        Path activeFile = Path.of(activeFileValue).toAbsolutePath().normalize();
        if (Files.isSymbolicLink(armFile) || Files.isSymbolicLink(activeFile)) {
            throw new IllegalStateException("M3 region-write fault arm files are not regular files");
        }
        if (!Files.exists(armFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isRegularFile(armFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("M3 region-write fault arm files are not regular files");
        }

        try {
            String[] target = Files.readString(armFile).split("\\R", -1);
            String expectedChunk = position.x + "," + position.z;
            if (target.length != 3 || !expectedChunk.equals(target[1]) || !Path.of(target[0]).isAbsolute()) {
                return;
            }
            Path expectedRegion = Path.of(target[0]).toAbsolutePath().normalize();
            if (!isExactRegionTarget(expectedRegion, regionDirectory, position)) {
                System.out.printf(
                        "RS_FABRIC_M3_REGION_WRITE_FAULT_NON_TARGET_SKIPPED chunk_x=%d chunk_z=%d "
                                + "actual_region_directory=%s armed_target=%s%n",
                        position.x,
                        position.z,
                        regionDirectory.toAbsolutePath().normalize(),
                        expectedRegion);
                return;
            }
            String activeTarget = target[0] + System.lineSeparator();
            if (Files.exists(activeFile, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(activeFile, LinkOption.NOFOLLOW_LINKS)
                        || !Files.readString(activeFile).equals(activeTarget)) {
                    throw new IOException("M3 region-write active file already names another target");
                }
                return;
            }
            if (activeFile.getParent() == null
                    || !Files.isDirectory(activeFile.getParent(), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("M3 region-write active directory is unavailable");
            }
            Files.writeString(
                    activeFile,
                    activeTarget,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE);
            System.out.printf(
                    "RS_FABRIC_M3_REGION_WRITE_FAULT_TARGET_CHUNK_ACTIVE chunk_x=%d chunk_z=%d region=%s%n",
                    position.x,
                    position.z,
                    target[0]);
            delayExactRegionWorkerWriteIfEnabled(target[0]);
        } catch (IOException error) {
            throw new IllegalStateException("could not activate the exact M3 region chunk write fault", error);
        }
    }

    private static void delayExactRegionWorkerWriteIfEnabled(String regionPath) {
        if (!Boolean.getBoolean(JAVA_WORKER_DELAY_PROPERTY)
                || !"delay".equals(regionWriteFault(M3FixtureScenario.RegionWriteFault::mode))) {
            return;
        }
        String delayValue = regionWriteFault(M3FixtureScenario.RegionWriteFault::delayMillis);
        final long delayMillis;
        try {
            delayMillis = Long.parseLong(delayValue);
        } catch (RuntimeException error) {
            throw new IllegalStateException("M3 region-worker delay probe has an invalid delay", error);
        }
        if (delayMillis <= 0 || delayMillis > 120_000) {
            throw new IllegalStateException("M3 region-worker delay probe is outside its bounded duration");
        }
        if (!javaWorkerDelayApplied.compareAndSet(false, true)) {
            return;
        }

        long startedAt = System.nanoTime();
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_DELAY_STARTED source=JAVA_REGION_WORKER "
                        + "interface=RegionFile.writeChunk delay_ms=%d target=%s monotonic_ns=%d%n",
                delayMillis,
                regionPath,
                startedAt);
        try {
            TimeUnit.MILLISECONDS.sleep(delayMillis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_DELAY_INTERRUPTED source=JAVA_REGION_WORKER "
                            + "interface=RegionFile.writeChunk delay_ms=%d target=%s monotonic_ns=%d%n",
                    delayMillis,
                    regionPath,
                    System.nanoTime());
            throw new IllegalStateException("M3 exact region-worker delay was interrupted", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_DELAY_COMPLETED source=JAVA_REGION_WORKER "
                        + "interface=RegionFile.writeChunk delay_ms=%d target=%s monotonic_ns=%d%n",
                delayMillis,
                regionPath,
                System.nanoTime());
    }
}
