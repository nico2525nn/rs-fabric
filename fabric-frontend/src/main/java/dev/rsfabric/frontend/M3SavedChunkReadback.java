package dev.rsfabric.frontend;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Predicate;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtTagSizeTracker;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.PalettedContainer;
import net.minecraft.world.storage.ChunkStreamVersion;

/** Reads an exact saved receipt cell without opening writable Anvil or live chunk storage. */
final class M3SavedChunkReadback {
    private static final int SECTOR_BYTES = 4096;
    private static final int HEADER_SECTORS = 2;
    private static final int CHUNK_HEADER_BYTES = Integer.BYTES + 1;
    private static final int EXTERNAL_CHUNK_FLAG = 0x80;
    private static final long MAX_CHUNK_NBT_BYTES = 16L * 1024 * 1024;

    private M3SavedChunkReadback() {}

    static BlockState readBlock(
            Path regionFile, BlockPos position, Predicate<Identifier> isRegisteredBlock) throws IOException {
        NbtCompound chunk = readInternalChunk(regionFile, new ChunkPos(position));
        NbtCompound blockStates = null;
        for (NbtElement entry : chunk.getList("sections", NbtElement.COMPOUND_TYPE)) {
            NbtCompound section = (NbtCompound) entry;
            if (!section.contains("Y", NbtElement.BYTE_TYPE)) {
                throw new IOException("M3 saved chunk section has an invalid Y coordinate");
            }
            if (section.getByte("Y") != (position.getY() >> 4)) {
                continue;
            }
            if (blockStates != null || !section.contains("block_states", NbtElement.COMPOUND_TYPE)) {
                throw new IOException("M3 saved receipt section is duplicated or has no block state data");
            }
            blockStates = section.getCompound("block_states");
        }
        if (blockStates == null) {
            throw new IOException("M3 saved chunk has no exact receipt section");
        }
        var savedPalette = blockStates.getList("palette", NbtElement.COMPOUND_TYPE);
        if (savedPalette.isEmpty()) {
            throw new IOException("M3 saved receipt section has no block state palette");
        }
        // The vanilla codec resolves unknown block IDs to the registry's default Air.
        for (NbtElement entry : savedPalette) {
            NbtCompound state = (NbtCompound) entry;
            Identifier id = state.contains("Name", NbtElement.STRING_TYPE)
                    ? Identifier.tryParse(state.getString("Name")) : null;
            if (id == null || !isRegisteredBlock.test(id)) {
                throw new IOException("M3 saved block state palette contains an invalid or unregistered block");
            }
        }
        PalettedContainer<BlockState> palette = PalettedContainer.createPalettedContainerCodec(
                        Block.STATE_IDS, BlockState.CODEC,
                        PalettedContainer.PaletteProvider.BLOCK_STATE, Blocks.AIR.getDefaultState())
                .parse(NbtOps.INSTANCE, blockStates)
                .result()
                .orElseThrow(() -> new IOException("M3 saved receipt section has invalid block state data"));
        return palette.get(position.getX() & 15, position.getY() & 15, position.getZ() & 15);
    }

    static NbtCompound readInternalChunk(Path regionFile, ChunkPos chunkPosition) throws IOException {
        try (FileChannel input = FileChannel.open(regionFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long fileBytes = input.size();
            if (fileBytes < (long) HEADER_SECTORS * SECTOR_BYTES) {
                throw new IOException("M3 saved region header is truncated");
            }
            int locationIndex = (chunkPosition.x & 31) + (chunkPosition.z & 31) * 32;
            int location = readExact(input, (long) locationIndex * Integer.BYTES, Integer.BYTES).getInt();
            int sector = location >>> 8;
            int sectorCount = location & 255;
            long chunkOffset = (long) sector * SECTOR_BYTES;
            if (sector < HEADER_SECTORS || sectorCount == 0 || chunkOffset + CHUNK_HEADER_BYTES > fileBytes) {
                throw new IOException("M3 saved region has no valid exact chunk entry");
            }
            ByteBuffer header = readExact(input, chunkOffset, CHUNK_HEADER_BYTES);
            int streamBytes = header.getInt();
            int version = Byte.toUnsignedInt(header.get());
            if ((version & EXTERNAL_CHUNK_FLAG) != 0) {
                throw new IOException("M3 missing-checkpoint recovery requires an internal Anvil chunk");
            }
            ChunkStreamVersion compression = ChunkStreamVersion.get(version);
            if (compression == null || streamBytes <= 1
                    || (long) streamBytes + Integer.BYTES > (long) sectorCount * SECTOR_BYTES
                    || chunkOffset + Integer.BYTES + streamBytes > fileBytes) {
                throw new IOException("M3 saved region chunk stream is invalid or truncated");
            }
            byte[] payload = readExact(input, chunkOffset + CHUNK_HEADER_BYTES, streamBytes - 1).array();
            try (DataInputStream nbt = new DataInputStream(compression.wrap(new ByteArrayInputStream(payload)))) {
                NbtCompound chunk = NbtIo.read(nbt, new NbtTagSizeTracker(MAX_CHUNK_NBT_BYTES));
                if (nbt.read() != -1) {
                    throw new IOException("M3 saved chunk NBT has trailing data");
                }
                if (!chunk.contains("xPos", NbtElement.INT_TYPE) || !chunk.contains("zPos", NbtElement.INT_TYPE)
                        || chunk.getInt("xPos") != chunkPosition.x || chunk.getInt("zPos") != chunkPosition.z) {
                    throw new IOException("M3 saved chunk coordinates differ from its Anvil entry");
                }
                return chunk;
            }
        }
    }

    private static ByteBuffer readExact(FileChannel input, long offset, int length) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            if (input.read(buffer, offset + buffer.position()) <= 0) {
                throw new IOException("M3 saved region ended inside an exact chunk read");
            }
        }
        return buffer.flip();
    }
}
