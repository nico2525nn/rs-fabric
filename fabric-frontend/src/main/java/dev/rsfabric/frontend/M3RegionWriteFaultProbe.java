package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.block.Blocks;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicBoolean;

/** Arms a test-only LD_PRELOAD write-API fault for the exact pending M3 region write. */
public final class M3RegionWriteFaultProbe {
    private static final String FAILURE_ENV = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT";
    private static final String ARM_FILE_ENV = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE";
    private static final String ACTIVE_FILE_ENV = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE";
    private static final String CROSS_DIMENSION_FLUSH_ENV = "RS_FABRIC_M3_TEST_CROSS_DIMENSION_FLUSH";
    private static final BlockPos CROSS_DIMENSION_TEST_POSITION = new BlockPos(512, 80, 0);
    private static final AtomicBoolean CROSS_DIMENSION_TEST_CHUNK_STAGED = new AtomicBoolean();

    private M3RegionWriteFaultProbe() {}

    private static boolean enabled() {
        String mode = System.getenv(FAILURE_ENV);
        return "once".equals(mode) || "delay".equals(mode);
    }

    public static void armBeforePendingRegionWrite(MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!enabled()
                || "prepare".equals(System.getenv(CROSS_DIMENSION_FLUSH_ENV))
                || !M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
            return;
        }
        String armFileValue = System.getenv(ARM_FILE_ENV);
        if (armFileValue == null || armFileValue.isBlank()) {
            throw new IllegalStateException("M3 region-write fault simulation has no owned arm file");
        }

        ChunkPos position = chunk.getPos();
        Path worldRoot = server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
        Path region = worldRoot.resolve("region")
                .resolve("r." + (position.x >> 5) + "." + (position.z >> 5) + ".mca")
                .normalize();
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
                if (!Files.isRegularFile(armFile, LinkOption.NOFOLLOW_LINKS)
                        || !Files.readString(armFile).equals(target)) {
                    throw new IOException("M3 region-write arm file already names another target");
                }
            } else {
                Files.writeString(
                        armFile,
                        target,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not arm the exact M3 region-write fault simulation", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=%d chunk_z=%d region=%s%n",
                position.x,
                position.z,
                region);
    }

    /** Arms the exact Java-owned Nether region write used by the cross-dimension flush regression. */
    public static void armNetherRegionWriteForCrossDimensionFlushTest(
            MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!"prepare".equals(System.getenv(CROSS_DIMENSION_FLUSH_ENV))
                || !enabled()
                || server == null
                || world == null
                || !World.NETHER.equals(world.getRegistryKey())
                || chunk == null) {
            throw new IllegalStateException("M3 cross-dimension region delay is not an exact Nether test target");
        }
        String armFileValue = System.getenv(ARM_FILE_ENV);
        if (armFileValue == null || armFileValue.isBlank()) {
            throw new IllegalStateException("M3 cross-dimension region delay has no owned arm file");
        }

        ChunkPos position = chunk.getPos();
        Path worldRoot = server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
        Path dimensionRoot = worldRoot.resolve("DIM-1").normalize();
        Path region = dimensionRoot.resolve("region")
                .resolve("r." + (position.x >> 5) + "." + (position.z >> 5) + ".mca")
                .normalize();
        Path armFile = Path.of(armFileValue).toAbsolutePath().normalize();
        if (!dimensionRoot.startsWith(worldRoot)
                || !region.startsWith(dimensionRoot)
                || Files.isSymbolicLink(worldRoot)
                || Files.isSymbolicLink(dimensionRoot)
                || Files.isSymbolicLink(region.getParent())
                || armFile.getParent() == null
                || Files.isSymbolicLink(armFile)
                || !Files.isDirectory(armFile.getParent(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("M3 cross-dimension region delay path is outside its owned fixture");
        }

        String target = region + System.lineSeparator() + position.x + "," + position.z + System.lineSeparator();
        try {
            if (Files.exists(armFile, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(armFile, LinkOption.NOFOLLOW_LINKS)
                        || !Files.readString(armFile).equals(target)) {
                    throw new IOException("M3 cross-dimension arm file already names another target");
                }
            } else {
                Files.writeString(
                        armFile,
                        target,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE);
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not arm the exact Nether region-write delay", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_FAULT_ARMED chunk_x=%d chunk_z=%d region=%s%n",
                position.x,
                position.z,
                region);
    }

    /** Adds the Java-owned Nether write only to an exact durable player-action save pass. */
    public static void prepareNetherChunkForCrossDimensionFlushTest(MinecraftServer server) {
        if (!"prepare".equals(System.getenv(CROSS_DIMENSION_FLUSH_ENV))
                || !enabled()
                || server == null
                || !server.isOnThread()
                || !Boolean.getBoolean("rsfabric.m3.tickGate")
                || !Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                || !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || M3WorldCommitPersistentState.pendingCommitPosition(server) == null) {
            return;
        }
        if (!CROSS_DIMENSION_TEST_CHUNK_STAGED.compareAndSet(false, true)) {
            return;
        }
        ServerWorld nether = server.getWorld(World.NETHER);
        if (nether == null || !World.NETHER.equals(nether.getRegistryKey())) {
            throw new IllegalStateException("M3 cross-dimension test has no exact Nether world");
        }
        Chunk chunk = nether.getChunk(
                CROSS_DIMENSION_TEST_POSITION.getX() >> 4,
                CROSS_DIMENSION_TEST_POSITION.getZ() >> 4);
        if (!nether.getBlockState(CROSS_DIMENSION_TEST_POSITION).isAir()
                && !nether.setBlockState(CROSS_DIMENSION_TEST_POSITION, Blocks.AIR.getDefaultState(), 0)) {
            throw new IllegalStateException("M3 cross-dimension test could not clear its owned Nether fixture cell");
        }
        if (!nether.getBlockState(CROSS_DIMENSION_TEST_POSITION).isAir()) {
            throw new IllegalStateException("M3 cross-dimension test Nether fixture cell did not become air");
        }
        if (!nether.setBlockState(CROSS_DIMENSION_TEST_POSITION, Blocks.STONE.getDefaultState(), 0)
                || !nether.getBlockState(CROSS_DIMENSION_TEST_POSITION).isOf(Blocks.STONE)) {
            throw new IllegalStateException("M3 cross-dimension test could not stage its exact Nether Stone");
        }
        chunk.setNeedsSaving(true);
        armNetherRegionWriteForCrossDimensionFlushTest(server, nether, chunk);
        System.out.printf(
                "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_STAGED dimension=minecraft:the_nether "
                        + "position=%d,%d,%d block=minecraft:stone chunk_x=%d chunk_z=%d "
                        + "owner=java dirty=true exact_region_delay_armed=true%n",
                CROSS_DIMENSION_TEST_POSITION.getX(),
                CROSS_DIMENSION_TEST_POSITION.getY(),
                CROSS_DIMENSION_TEST_POSITION.getZ(),
                chunk.getPos().x,
                chunk.getPos().z);
    }

    /** Records the successful return from Vanilla's exact Nether chunk storage submission. */
    public static void reportCrossDimensionNetherChunkWriteSubmitted(
            MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!"prepare".equals(System.getenv(CROSS_DIMENSION_FLUSH_ENV))
                || !enabled()
                || !CROSS_DIMENSION_TEST_CHUNK_STAGED.get()
                || server == null
                || world == null
                || !World.NETHER.equals(world.getRegistryKey())
                || chunk == null
                || chunk.getPos().x != 32
                || chunk.getPos().z != 0) {
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_CROSS_DIMENSION_TEST_NETHER_CHUNK_WRITE_SUBMITTED "
                        + "dimension=minecraft:the_nether chunk_x=%d chunk_z=%d "
                        + "serialized=true storage_worker=nether%n",
                chunk.getPos().x,
                chunk.getPos().z);
    }

    public static void activateExactChunkWrite(ChunkPos position) {
        if (!enabled() || position == null) {
            return;
        }
        String armFileValue = System.getenv(ARM_FILE_ENV);
        String activeFileValue = System.getenv(ACTIVE_FILE_ENV);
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
        } catch (IOException error) {
            throw new IllegalStateException("could not activate the exact M3 region chunk write fault", error);
        }
    }
}
