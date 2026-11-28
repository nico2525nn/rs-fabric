package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.ChunkStreamVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3SavedChunkReadbackTest {
    private static final BlockPos RECEIPT_CELL = new BlockPos(100, -60, -34);
    private static final ChunkPos CHUNK = new ChunkPos(RECEIPT_CELL);
    private static final int REGION_HEADER_BYTES = 8192;

    @TempDir
    private Path temporaryDirectory;

    @Test
    void readsTheExactSavedChunkWithoutPaddingTheRegion() throws Exception {
        NbtCompound expected = chunk(CHUNK);
        Path region = writeRegionWithChunk(expected, ChunkStreamVersion.DEFLATE.getId());
        byte[] prior = Files.readAllBytes(region);

        assertEquals(expected, M3SavedChunkReadback.readInternalChunk(region, CHUNK));
        assertArrayEquals(prior, Files.readAllBytes(region));
    }

    @Test
    void rejectsMisplacedChunkAndNonIntegerCoordinates() throws Exception {
        NbtCompound misplaced = chunk(new ChunkPos(CHUNK.x + 1, CHUNK.z));
        Path region = writeRegionWithChunk(misplaced, ChunkStreamVersion.DEFLATE.getId());
        byte[] prior = Files.readAllBytes(region);
        IOException mismatch = assertThrows(IOException.class, () -> M3SavedChunkReadback.readInternalChunk(region, CHUNK));
        assertTrue(mismatch.getMessage().contains("coordinates"));
        assertArrayEquals(prior, Files.readAllBytes(region));

        NbtCompound untyped = chunk(CHUNK);
        untyped.putLong("xPos", CHUNK.x);
        Path untypedRegion = writeRegionWithChunk(untyped, ChunkStreamVersion.DEFLATE.getId());
        assertThrows(IOException.class, () -> M3SavedChunkReadback.readInternalChunk(untypedRegion, CHUNK));
    }

    @Test
    void rejectsAnExternalRegionEntry() throws Exception {
        Path region = writeRegionWithChunk(null, ChunkStreamVersion.DEFLATE.getId() | 0x80);
        IOException failure = assertThrows(IOException.class, () -> M3SavedChunkReadback.readInternalChunk(region, CHUNK));
        assertTrue(failure.getMessage().contains("internal Anvil chunk"));
    }

    @Test
    void rejectsAnUnregisteredPaletteIdBeforeItCanDecodeAsAir() throws Exception {
        NbtCompound saved = chunk(CHUNK, "rsfabric:unregistered_fixture");
        Path region = writeRegionWithChunk(saved, ChunkStreamVersion.DEFLATE.getId());
        byte[] prior = Files.readAllBytes(region);
        IOException failure = assertThrows(IOException.class, () -> M3SavedChunkReadback.readBlock(
                region, RECEIPT_CELL, id -> "minecraft:air".equals(id.toString())));
        assertTrue(failure.getMessage().contains("unregistered block"));
        assertArrayEquals(prior, Files.readAllBytes(region));
    }

    private static NbtCompound chunk(ChunkPos coordinates) {
        return chunk(coordinates, "minecraft:gold_block");
    }

    private static NbtCompound chunk(ChunkPos coordinates, String blockId) {
        NbtList palette = new NbtList();
        NbtCompound block = new NbtCompound();
        block.putString("Name", blockId);
        palette.add(block);
        NbtCompound blockStates = new NbtCompound();
        blockStates.put("palette", palette);
        NbtCompound section = new NbtCompound();
        section.putByte("Y", (byte) (RECEIPT_CELL.getY() >> 4));
        section.put("block_states", blockStates);
        NbtList sections = new NbtList();
        sections.add(section);
        NbtCompound chunk = new NbtCompound();
        chunk.putInt("xPos", coordinates.x);
        chunk.putInt("zPos", coordinates.z);
        chunk.put("sections", sections);
        return chunk;
    }

    private Path writeRegionWithChunk(NbtCompound chunk, int version) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        if (chunk != null) {
            try (DataOutputStream encoded = new DataOutputStream(ChunkStreamVersion.DEFLATE.wrap(payload))) {
                NbtIo.write(chunk, encoded);
            }
        }
        ByteBuffer region = ByteBuffer.allocate(REGION_HEADER_BYTES + 5 + payload.size());
        int entry = (CHUNK.x & 31) + (CHUNK.z & 31) * 32;
        region.putInt(entry * Integer.BYTES, (2 << 8) | 1);
        region.position(REGION_HEADER_BYTES);
        region.putInt(payload.size() + 1);
        region.put((byte) version);
        region.put(payload.toByteArray());
        return Files.write(Files.createTempFile(temporaryDirectory, "region", ".mca"), region.array());
    }
}
