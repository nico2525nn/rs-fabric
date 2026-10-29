package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
    void forcesTheExactVanillaPlayerdataFileAndDirectoryBeforeReturningItsDigest(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));

        M3PlayerDataFileReadback.Result result =
                M3PlayerDataFileReadback.forceAndVerifySingleDiamondCallback(playerDataDirectory, PLAYER_UUID);

        assertEquals(1, result.inventoryEntries());
        assertEquals(Files.size(playerDataDirectory.resolve(PLAYER_UUID + ".dat")), result.byteLength());
    }

    @Test
    void callbackWALRecoveryAtomicallyRestoresEitherExactInventoryState(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path playerFile = playerDataDirectory.resolve(PLAYER_UUID + ".dat");
        var transition = playerInventoryTransition();
        NbtCompound original = new NbtCompound();
        original.putUuid("UUID", PLAYER_UUID);
        original.putString("rsfabric_test_preserved", "unchanged");
        original.put("Inventory", inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        NbtIo.writeCompressed(original, playerFile.toFile());

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, transition, false);
        NbtCompound rolledBack = readPlayerFile(playerFile);
        assertEquals(PLAYER_UUID, rolledBack.getUuid("UUID"));
        assertEquals("unchanged", rolledBack.getString("rsfabric_test_preserved"));
        assertEquals(0, rolledBack.getList("Inventory", NbtElement.COMPOUND_TYPE).size());

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, transition, true);
        assertEquals(
                1,
                M3PlayerDataFileReadback.verifySingleDiamondCallback(playerDataDirectory, PLAYER_UUID)
                        .inventoryEntries());
        try (var files = Files.list(playerDataDirectory)) {
            assertEquals(1, files.count(), "atomic recovery should leave no playerdata temp file");
        }
    }

    @Test
    void callbackWALRecoveryRestoresVanillaBackupAndTemporaryGapForEitherWorldOutcome(@TempDir Path directory)
            throws Exception {
        for (boolean commitAfterState : new boolean[] {false, true}) {
            Path isolatedWorld = Files.createDirectory(directory.resolve("world-" + commitAfterState));
            Path playerDataDirectory = Files.createDirectory(isolatedWorld.resolve("playerdata"));
            Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
            Path vanillaTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
            var transition = playerInventoryTransition();
            NbtCompound previousSave = playerData(PLAYER_UUID, inventory());
            previousSave.putString("rsfabric_test_preserved", "previous");
            NbtIo.writeCompressed(previousSave, backup.toFile());
            NbtCompound inProgressSave = playerData(
                    PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
            inProgressSave.putString("rsfabric_test_preserved", "latest");
            NbtIo.writeCompressed(inProgressSave, vanillaTemporary.toFile());
            byte[] originalTemporaryBytes = Files.readAllBytes(vanillaTemporary);

            M3PlayerDataFileReadback.reconcileCallbackTransition(
                    playerDataDirectory, transition, commitAfterState);

            Path restoredFile = playerDataDirectory.resolve(PLAYER_UUID + ".dat");
            NbtCompound restored = readPlayerFile(restoredFile);
            assertEquals(PLAYER_UUID, restored.getUuid("UUID"));
            assertEquals("latest", restored.getString("rsfabric_test_preserved"));
            assertEquals(
                    commitAfterState ? 1 : 0,
                    restored.getList("Inventory", NbtElement.COMPOUND_TYPE).size());
            if (commitAfterState) {
                assertEquals(
                        "minecraft:diamond",
                        restored.getList("Inventory", NbtElement.COMPOUND_TYPE)
                                .getCompound(0)
                                .getString("id"));
            }
            assertTrue(Files.exists(backup));
            assertTrue(Files.exists(vanillaTemporary));
            assertTrue(java.util.Arrays.equals(originalTemporaryBytes, Files.readAllBytes(vanillaTemporary)));
        }
    }

    @Test
    void callbackWALRecoveryPreservesIncompleteTemporariesAndUuidPrefixedSidecars(@TempDir Path directory)
            throws Exception {
        for (boolean commitAfterState : new boolean[] {false, true}) {
            Path isolatedWorld = Files.createDirectory(directory.resolve("partial-temp-" + commitAfterState));
            Path playerDataDirectory = Files.createDirectory(isolatedWorld.resolve("playerdata"));
            NbtList canonicalInventory = commitAfterState
                    ? inventory(item((byte) 0, "minecraft:diamond", (byte) 1))
                    : inventory();
            NbtCompound canonical = playerData(PLAYER_UUID, canonicalInventory);
            canonical.putString("rsfabric_test_source", "canonical-dat");
            NbtIo.writeCompressed(canonical, playerDataDirectory.resolve(PLAYER_UUID + ".dat").toFile());
            Path emptyTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
            Path truncatedTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-987654321.dat");
            Path unverifiedSidecar = playerDataDirectory.resolve(PLAYER_UUID + "-backup.dat");
            Files.createFile(emptyTemporary);
            byte[] truncatedBytes = new byte[] {0x1f, (byte) 0x8b, 0x08};
            byte[] sidecarBytes = new byte[] {0x42, 0x41, 0x43, 0x4b, 0x55, 0x50};
            Files.write(truncatedTemporary, truncatedBytes);
            Files.write(unverifiedSidecar, sidecarBytes);

            M3PlayerDataFileReadback.reconcileCallbackTransition(
                    playerDataDirectory, playerInventoryTransition(), commitAfterState);

            NbtCompound restored = readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"));
            assertEquals("canonical-dat", restored.getString("rsfabric_test_source"));
            assertEquals(
                    commitAfterState ? 1 : 0,
                    restored.getList("Inventory", NbtElement.COMPOUND_TYPE).size());
            assertTrue(Files.exists(emptyTemporary));
            assertTrue(java.util.Arrays.equals(truncatedBytes, Files.readAllBytes(truncatedTemporary)));
            assertTrue(java.util.Arrays.equals(sidecarBytes, Files.readAllBytes(unverifiedSidecar)));
            try (var files = Files.list(playerDataDirectory)) {
                assertEquals(
                        4,
                        files.count(),
                        "recovery must retain UUID-prefixed files whose ownership as vanilla temporaries is unverified");
            }
        }
    }

    @Test
    void callbackWALRecoveryRejectsTemporaryFileStormWithoutChangingCandidates(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path first = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(), PLAYER_UUID);
        Files.move(playerDataDirectory.resolve(PLAYER_UUID + ".dat"), playerDataDirectory.resolve(PLAYER_UUID + ".dat_old"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        Files.move(playerDataDirectory.resolve(PLAYER_UUID + ".dat"), first);
        for (int index = 1; index < 64; index++) {
            Files.copy(first, playerDataDirectory.resolve(PLAYER_UUID + "-candidate-" + index + ".dat"));
        }

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                        playerDataDirectory, playerInventoryTransition(), false));

        assertFalse(Files.exists(playerDataDirectory.resolve(PLAYER_UUID + ".dat")));
        assertTrue(Files.exists(playerDataDirectory.resolve(PLAYER_UUID + ".dat_old")));
        assertTrue(Files.exists(first));
        try (var files = Files.list(playerDataDirectory)) {
            assertEquals(65, files.count(), "ambiguous recovery must leave every candidate and backup untouched");
        }
    }

    @Test
    void callbackWALRecoveryRemovesOnlyItsInterruptedReplacementFiles(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory());
        Path interrupted = playerDataDirectory.resolve(
                "." + PLAYER_UUID + ".rsfabric-m3-" + UUID.randomUUID() + ".tmp");
        Path unrelated = playerDataDirectory.resolve(".unrelated-rsfabric-m3-retain.tmp");
        Files.writeString(interrupted, "interrupted replacement");
        Files.writeString(unrelated, "unrelated entry");

        M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), false);

        assertFalse(Files.exists(interrupted));
        assertTrue(Files.exists(unrelated));
        try (var files = Files.list(playerDataDirectory)) {
            assertEquals(2, files.count());
        }
    }

    @Test
    void callbackWALRecoveryBoundsInterruptedReplacementCleanupWithoutPartialDeletion(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory());
        Path playerFile = playerDataDirectory.resolve(PLAYER_UUID + ".dat");
        byte[] originalPlayerData = Files.readAllBytes(playerFile);
        Path[] interruptedFiles = new Path[65];
        for (int index = 0; index < interruptedFiles.length; index++) {
            Path interrupted = playerDataDirectory.resolve(
                    "." + PLAYER_UUID + ".rsfabric-m3-" + UUID.randomUUID() + ".tmp");
            Files.writeString(interrupted, "interrupted replacement " + index);
            interruptedFiles[index] = interrupted;
        }

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                        playerDataDirectory, playerInventoryTransition(), false));

        assertTrue(java.util.Arrays.equals(originalPlayerData, Files.readAllBytes(playerFile)));
        for (Path interrupted : interruptedFiles) {
            assertTrue(Files.exists(interrupted));
        }
    }

    @Test
    void refusesCallbackWALRecoveryForAnInventoryOutsideBothRecordedStates(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(item((byte) 0, "minecraft:emerald", (byte) 1)));

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                        playerDataDirectory, playerInventoryTransition(), false));
        assertEquals(
                "minecraft:emerald",
                readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"))
                        .getList("Inventory", NbtElement.COMPOUND_TYPE)
                        .getCompound(0)
                        .getString("id"));
    }

    @Test
    void playerdataForceFailureStopsBeforeReadbackReceipt(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));

        for (String boundary : new String[] {"playerdata-file", "playerdata-directory"}) {
            assertThrows(
                    IOException.class,
                    () -> M3PlayerDataFileReadback.forceAndVerifySingleDiamondCallback(
                            playerDataDirectory,
                            PLAYER_UUID,
                            failedBoundary -> {
                                if (boundary.equals(failedBoundary)) {
                                    throw new IOException("injected " + boundary);
                                }
                            }));
        }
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

    private static M3WorldCommitPersistentState.PlayerInventoryTransition playerInventoryTransition() {
        return new M3WorldCommitPersistentState.PlayerInventoryTransition(
                4,
                UUID.fromString("8d342761-a882-47e6-a0c2-16bd92a25211"),
                9,
                PLAYER_UUID,
                M3PlayerInventoryCallbackReceipt.VERSION,
                M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                M3PlayerInventoryCallbackReceipt.SLOT,
                "minecraft:air",
                0,
                "minecraft:diamond",
                1);
    }

    private static NbtCompound readPlayerFile(Path file) throws IOException {
        return M3PlayerDataFileReadback.readBoundedCompressed(Files.readAllBytes(file), 64 * 1024 * 1024L, 64 * 1024 * 1024L);
    }

    private static NbtCompound playerData(UUID playerUuid, NbtList inventory) {
        NbtCompound playerData = new NbtCompound();
        playerData.putUuid("UUID", playerUuid);
        playerData.put("Inventory", inventory);
        return playerData;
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
