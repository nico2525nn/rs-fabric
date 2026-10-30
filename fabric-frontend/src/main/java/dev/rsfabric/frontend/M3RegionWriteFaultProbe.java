package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Arms a test-only LD_PRELOAD write-API fault for the exact pending M3 region write. */
public final class M3RegionWriteFaultProbe {
    private static final String FAILURE_ENV = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT";
    private static final String ARM_FILE_ENV = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE";
    private static final String ACTIVE_FILE_ENV = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE";

    private M3RegionWriteFaultProbe() {}

    private static boolean enabled() {
        String mode = System.getenv(FAILURE_ENV);
        return "once".equals(mode) || "delay".equals(mode);
    }

    public static void armBeforePendingRegionWrite(MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!enabled() || !M3WorldCommitPersistentState.hasPendingChunkSave(server, world, chunk)) {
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
