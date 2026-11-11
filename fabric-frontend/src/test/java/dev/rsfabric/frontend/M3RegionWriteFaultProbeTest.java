package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import net.minecraft.util.math.ChunkPos;
import org.junit.jupiter.api.Test;

final class M3RegionWriteFaultProbeTest {
    @Test
    void acceptsOnlyAnExactChunkAndRegionPairInsideTheOwnedWorld() {
        Path worldRoot = Path.of("/fixture/world").toAbsolutePath().normalize();

        assertTrue(M3RegionWriteFaultProbe.isValidArmTargetForWorld(
                worldRoot,
                worldRoot.resolve("region/r.0.0.mca") + System.lineSeparator()
                        + "31,31" + System.lineSeparator()));
        assertTrue(M3RegionWriteFaultProbe.isValidArmTargetForWorld(
                worldRoot,
                worldRoot.resolve("region/r.-1.-1.mca") + System.lineSeparator()
                        + "-1,-1" + System.lineSeparator()));
        assertFalse(M3RegionWriteFaultProbe.isValidArmTargetForWorld(
                worldRoot,
                worldRoot.resolve("region/r.0.0.mca") + System.lineSeparator()
                        + "31,32" + System.lineSeparator()));
        assertFalse(M3RegionWriteFaultProbe.isValidArmTargetForWorld(
                worldRoot,
                worldRoot.resolve("../outside/r.0.0.mca") + System.lineSeparator()
                        + "31,31" + System.lineSeparator()));
        assertFalse(M3RegionWriteFaultProbe.isValidArmTargetForWorld(
                worldRoot,
                worldRoot.resolve("region/r.0.0.mca") + System.lineSeparator()
                        + "not-a-chunk" + System.lineSeparator()));
    }

    @Test
    void matchesTheExactRegionDirectoryAsWellAsChunkCoordinates() {
        Path worldRoot = Path.of("/fixture/world").toAbsolutePath().normalize();
        Path expectedRegion = worldRoot.resolve("region/r.0.0.mca");
        ChunkPos target = new ChunkPos(31, 31);

        assertTrue(M3RegionWriteFaultProbe.isExactRegionTarget(
                expectedRegion, worldRoot.resolve("region"), target));
        assertFalse(M3RegionWriteFaultProbe.isExactRegionTarget(
                expectedRegion, worldRoot.resolve("DIM-1/region"), target));
        assertFalse(M3RegionWriteFaultProbe.isExactRegionTarget(
                expectedRegion, worldRoot.resolve("region"), new ChunkPos(32, 31)));
        assertFalse(M3RegionWriteFaultProbe.isExactRegionTarget(
                expectedRegion, worldRoot.resolve("region"), new ChunkPos(31, 32)));
        assertFalse(M3RegionWriteFaultProbe.isExactRegionTarget(
                expectedRegion, worldRoot.resolve("region"), new ChunkPos(-1, 31)));
    }
}
