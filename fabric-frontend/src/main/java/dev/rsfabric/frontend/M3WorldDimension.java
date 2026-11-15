package dev.rsfabric.frontend;

import java.nio.file.Path;

import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.dimension.DimensionType;

/** Exact vanilla dimension identity shared by the bounded M3 world-action path. */
final class M3WorldDimension {
    static final String OVERWORLD = "minecraft:overworld";
    static final String NETHER = "minecraft:the_nether";
    static final String END = "minecraft:the_end";

    record CellKey(String dimension, long packedPosition) {}

    private M3WorldDimension() {}

    static boolean isSupported(String dimension) {
        return OVERWORLD.equals(dimension) || NETHER.equals(dimension) || END.equals(dimension);
    }

    static String id(ServerWorld world) {
        return world == null ? null : world.getRegistryKey().getValue().toString();
    }

    static ServerWorld resolve(MinecraftServer server, String dimension) {
        if (server == null || !isSupported(dimension)) {
            return null;
        }
        Identifier identifier = Identifier.tryParse(dimension);
        if (identifier == null || !identifier.toString().equals(dimension)) {
            return null;
        }
        RegistryKey<World> key = RegistryKey.of(RegistryKeys.WORLD, identifier);
        return server.getWorld(key);
    }

    static boolean matches(ServerWorld world, String dimension) {
        return world != null && dimension != null && dimension.equals(id(world));
    }

    static Path regionFile(MinecraftServer server, ServerWorld world, ChunkPos chunk) {
        if (server == null || world == null || chunk == null || !isSupported(id(world))) {
            throw new IllegalArgumentException("M3 region path requires an exact supported vanilla dimension");
        }
        Path dimensionDirectory = DimensionType.getSaveDirectory(
                world.getRegistryKey(), server.getSavePath(WorldSavePath.ROOT));
        return dimensionDirectory
                .resolve("region")
                .resolve("r." + (chunk.x >> 5) + "." + (chunk.z >> 5) + ".mca");
    }

    static CellKey cellKey(String dimension, BlockPos position) {
        if (!isSupported(dimension) || position == null) {
            throw new IllegalArgumentException("M3 world cell key requires a supported dimension and position");
        }
        return new CellKey(dimension, position.asLong());
    }
}
