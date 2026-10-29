package dev.rsfabric.frontend;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtTagSizeTracker;

/** Exact readback of the bounded inventory callback from the vanilla playerdata file. */
final class M3PlayerDataFileReadback {
    private static final int MAX_PLAYERDATA_BYTES = 16 * 1024 * 1024;
    private static final long MAX_PLAYERDATA_NBT_BYTES = 64L * 1024 * 1024;
    private static final String EXPECTED_ITEM = "minecraft:diamond";

    record Result(long byteLength, String sha256, int inventoryEntries) {
        Result {
            if (byteLength <= 0 || byteLength > MAX_PLAYERDATA_BYTES
                    || sha256 == null || !sha256.matches("[0-9a-f]{64}")
                    || inventoryEntries != 1) {
                throw new IllegalArgumentException("M3 playerdata readback result is invalid");
            }
        }
    }

    private M3PlayerDataFileReadback() {}

    static Result verifySingleDiamondCallback(Path playerDataDirectory, UUID expectedPlayerUuid) throws IOException {
        if (playerDataDirectory == null || expectedPlayerUuid == null) {
            throw new IllegalArgumentException("M3 playerdata readback requires a directory and player UUID");
        }
        Path directory = playerDataDirectory.toAbsolutePath().normalize();
        Path directoryName = directory.getFileName();
        if (directoryName == null
                || !"playerdata".equals(directoryName.toString())
                || !java.nio.file.Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || java.nio.file.Files.isSymbolicLink(directory)) {
            throw new IOException("M3 playerdata readback directory is not the exact real playerdata directory");
        }
        Path file = directory.resolve(expectedPlayerUuid + ".dat");
        if (!file.getParent().equals(directory)
                || java.nio.file.Files.isSymbolicLink(file)
                || !java.nio.file.Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 playerdata readback is not the exact UUID-named regular file");
        }

        byte[] encoded = readBoundedFile(file);
        NbtCompound playerData = readBoundedCompressed(encoded, MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        if (!playerData.containsUuid("UUID") || !expectedPlayerUuid.equals(playerData.getUuid("UUID"))) {
            throw new IOException("M3 playerdata readback UUID differs from the admitted player session");
        }
        NbtList inventory = playerData.getList("Inventory", NbtElement.COMPOUND_TYPE);
        if (inventory.size() != 1) {
            throw new IOException("M3 callback playerdata contains an unexpected inventory entry count");
        }
        NbtCompound item = inventory.getCompound(0);
        if (item.getByte("Slot") != M3PlayerInventoryCallbackReceipt.SLOT
                || !EXPECTED_ITEM.equals(item.getString("id"))
                || item.getByte("Count") != 1) {
            throw new IOException("M3 callback playerdata does not contain the exact slot-zero Diamond transition");
        }
        return new Result(encoded.length, sha256(encoded), inventory.size());
    }

    private static byte[] readBoundedFile(Path file) throws IOException {
        OpenOption[] options = {StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS};
        try (FileChannel channel = FileChannel.open(file, options)) {
            long size = channel.size();
            if (size <= 0 || size > MAX_PLAYERDATA_BYTES) {
                throw new IOException("M3 playerdata readback file is empty or exceeds the bounded probe size");
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) size);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new IOException("M3 playerdata readback ended before its reported size");
                }
            }
            if (channel.size() != size) {
                throw new IOException("M3 playerdata file size changed during readback");
            }
            return buffer.array();
        }
    }

    static NbtCompound readBoundedCompressed(byte[] encoded, long maxExpandedBytes, long maxTrackedBytes)
            throws IOException {
        if (encoded == null || maxExpandedBytes <= 0 || maxTrackedBytes <= 0) {
            throw new IllegalArgumentException("M3 playerdata NBT readback requires positive byte limits");
        }
        try (DataInputStream input = new DataInputStream(new BoundedInputStream(
                new GZIPInputStream(new ByteArrayInputStream(encoded)), maxExpandedBytes))) {
            NbtCompound playerData;
            try {
                playerData = NbtIo.read(input, new NbtTagSizeTracker(maxTrackedBytes));
            } catch (RuntimeException error) {
                throw new IOException("M3 playerdata NBT exceeds its tracked allocation limit", error);
            }
            if (input.read() != -1) {
                throw new IOException("M3 playerdata NBT contains trailing expanded data");
            }
            return playerData;
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private long remaining;

        private BoundedInputStream(InputStream input, long maxBytes) {
            super(input);
            remaining = maxBytes;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                if (super.read() == -1) {
                    return -1;
                }
                throw new IOException("M3 playerdata NBT exceeds its expanded byte limit");
            }
            int value = super.read();
            if (value != -1) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                read();
                return -1;
            }
            int allowed = (int) Math.min((long) length, remaining);
            int read = super.read(buffer, offset, allowed);
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            if (count <= 0) {
                return 0;
            }
            if (remaining == 0) {
                read();
                return 0;
            }
            long skipped = super.skip(Math.min(count, remaining));
            remaining -= skipped;
            return skipped;
        }
    }

    private static String sha256(byte[] encoded) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
