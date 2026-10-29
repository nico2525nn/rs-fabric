package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3PlayerDataFileReadbackTest {
    private static final UUID PLAYER_UUID = UUID.fromString("01adcfb0-97bb-49a2-8a42-03df9c4e6f11");

    @Test
    void readsBackOnlyTheExactUuidNamedPlayerFileAndSlotZeroDiamond(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));

        M3PlayerDataFileReadback.Result result =
                M3PlayerDataFileReadback.verifySingleDiamondCallback(playerDataDirectory, PLAYER_UUID);

        assertEquals(1, result.inventoryEntries());
        assertEquals(Files.size(playerDataDirectory.resolve(PLAYER_UUID + ".dat")), result.byteLength());
        assertEquals(64, result.sha256().length());
    }

    @Test
    void rejectsAPlayerFileWhoseEmbeddedUuidDoesNotMatchItsFilename(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(
                playerDataDirectory,
                PLAYER_UUID,
                inventory(item((byte) 0, "minecraft:diamond", (byte) 1)),
                UUID.fromString("cd261ef5-d543-47bb-87c4-b0b683b36991"));

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(playerDataDirectory, PLAYER_UUID));
    }

    @Test
    void rejectsWrongSlotItemCountAndAdditionalInventoryEntries(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path wrongSlot = Files.createDirectories(directory.resolve("wrong-slot/playerdata"));
        writePlayerData(wrongSlot, PLAYER_UUID, inventory(item((byte) 1, "minecraft:diamond", (byte) 1)));
        assertThrows(IOException.class, () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(wrongSlot, PLAYER_UUID));

        Path wrongItem = Files.createDirectories(directory.resolve("wrong-item/playerdata"));
        writePlayerData(wrongItem, PLAYER_UUID, inventory(item((byte) 0, "minecraft:emerald", (byte) 1)));
        assertThrows(IOException.class, () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(wrongItem, PLAYER_UUID));

        Path wrongCount = Files.createDirectories(directory.resolve("wrong-count/playerdata"));
        writePlayerData(wrongCount, PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 2)));
        assertThrows(IOException.class, () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(wrongCount, PLAYER_UUID));

        NbtList extraEntry = inventory(item((byte) 0, "minecraft:diamond", (byte) 1));
        extraEntry.add(item((byte) 1, "minecraft:emerald", (byte) 1));
        writePlayerData(playerDataDirectory, PLAYER_UUID, extraEntry);
        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(playerDataDirectory, PLAYER_UUID));
    }

    @Test
    void rejectsUnexpectedPlayerdataDirectoriesAndMissingExactFile(@TempDir Path directory) throws Exception {
        Path wrongDirectory = Files.createDirectory(directory.resolve("stats"));
        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(wrongDirectory, PLAYER_UUID));

        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.verifySingleDiamondCallback(playerDataDirectory, PLAYER_UUID));
    }

    @Test
    void rejectsCompressedNbtWithAnOversizedDeclaredArrayBeforeAllocation() throws Exception {
        byte[] compressed = compressedNbtWithDeclaredByteArrayLength(1_000_000_000);

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.readBoundedCompressed(compressed, 1_048_576, 1_024));
    }

    @Test
    void rejectsNbtWhoseExpandedStreamExceedsItsByteLimit() throws Exception {
        NbtCompound oversized = new NbtCompound();
        oversized.putByteArray("payload", new byte[4_096]);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        NbtIo.writeCompressed(oversized, compressed);

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.readBoundedCompressed(compressed.toByteArray(), 128, 8_192));
    }

    @Test
    void rejectsTrailingBytesAfterTheNbtRootCompound() throws Exception {
        ByteArrayOutputStream expanded = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(expanded)) {
            NbtIo.write(new NbtCompound(), output);
            output.writeByte(0x7f);
        }

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream output = new GZIPOutputStream(compressed)) {
            expanded.writeTo(output);
        }

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.readBoundedCompressed(compressed.toByteArray(), 1_024, 1_024));
    }

    private static NbtList inventory(NbtCompound... items) {
        NbtList inventory = new NbtList();
        for (NbtCompound item : items) {
            inventory.add(item);
        }
        return inventory;
    }

    private static NbtCompound item(byte slot, String id, byte count) {
        NbtCompound item = new NbtCompound();
        item.putByte("Slot", slot);
        item.putString("id", id);
        item.putByte("Count", count);
        return item;
    }

    private static void writePlayerData(Path directory, UUID fileUuid, NbtList inventory) throws IOException {
        writePlayerData(directory, fileUuid, inventory, fileUuid);
    }

    private static void writePlayerData(Path directory, UUID fileUuid, NbtList inventory, UUID embeddedUuid)
            throws IOException {
        NbtCompound playerData = new NbtCompound();
        playerData.putUuid("UUID", embeddedUuid);
        playerData.put("Inventory", inventory);
        NbtIo.writeCompressed(playerData, directory.resolve(fileUuid + ".dat").toFile());
    }

    private static byte[] compressedNbtWithDeclaredByteArrayLength(int declaredLength) throws IOException {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(new GZIPOutputStream(compressed))) {
            output.writeByte(NbtElement.COMPOUND_TYPE);
            output.writeUTF("");
            output.writeByte(NbtElement.BYTE_ARRAY_TYPE);
            output.writeUTF("payload");
            output.writeInt(declaredLength);
            output.writeByte(NbtElement.END_TYPE);
        }
        return compressed.toByteArray();
    }
}
