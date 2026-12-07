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
    @Test
    void playerDataForceDelayInjectionRequiresCanonicalBoundedPositiveMilliseconds() {
        assertEquals(0, M3PlayerDataFileReadback.parsePlayerDataForceDelayMillis(null));
        assertEquals(52_000, M3PlayerDataFileReadback.parsePlayerDataForceDelayMillis("52000"));
        assertEquals(120_000, M3PlayerDataFileReadback.parsePlayerDataForceDelayMillis("120000"));
        for (String invalid : new String[] {"", "0", "-1", "+1", "052000", "120001", " 10", "1s"}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> M3PlayerDataFileReadback.parsePlayerDataForceDelayMillis(invalid),
                    invalid);
        }
    }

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
    void forcesAndReadsBackTheExactStoneConsumptionTransitionWithAnEmptyResultInventory(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory());

        M3PlayerDataFileReadback.Result result = M3PlayerDataFileReadback.forceAndVerifyTransition(
                playerDataDirectory, placementInventoryTransition());

        assertEquals(0, result.inventoryEntries());
        assertEquals(Files.size(playerDataDirectory.resolve(PLAYER_UUID + ".dat")), result.byteLength());
        assertEquals(64, result.sha256().length());
    }

    @Test
    void neverSavedPlayerDiscardsTheWalIntentAndLeavesNoFileBehind(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path playerFile = playerDataDirectory.resolve(PLAYER_UUID + ".dat");

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, playerInventoryTransition(), false);

        assertFalse(Files.exists(playerFile), "the absent prior state must stay absent");
    }

    @Test
    void neverSavedPlayerCannotBePromotedWithoutItsReplacementFile(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));

        assertThrows(IOException.class, () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), true));
    }

    @Test
    void neverSavedPlayerDiscardIsRefusedWhileAnUnverifiedTemporaryStillExists(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        NbtIo.writeCompressed(playerData(PLAYER_UUID, inventory()), playerDataDirectory
                .resolve(PLAYER_UUID + "-123456789.dat").toFile());

        assertThrows(IOException.class, () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), false));
    }

    @Test
    void absentPlayerFileIsRefusedWhenTheRecordedBeforeStateIsNotEmpty(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));

        assertThrows(IOException.class, () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, placementInventoryTransition(), false));
    }

    @Test
    void placementWALRecoveryRestoresExactlyOneStoneBeforeStateAndEmptyCommittedState(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path playerFile = playerDataDirectory.resolve(PLAYER_UUID + ".dat");
        var transition = placementInventoryTransition();
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory());

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, transition, false);
        NbtCompound rolledBack = readPlayerFile(playerFile);
        NbtList beforeInventory = rolledBack.getList("Inventory", NbtElement.COMPOUND_TYPE);
        assertEquals(1, beforeInventory.size());
        assertEquals("minecraft:stone", beforeInventory.getCompound(0).getString("id"));
        assertEquals(1, beforeInventory.getCompound(0).getByte("Count"));

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, transition, true);
        assertEquals(0, readPlayerFile(playerFile).getList("Inventory", NbtElement.COMPOUND_TYPE).size());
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
    void callbackWALRecoveryUsesVanillaBackupWithoutTrustingNumericTempForEitherWorldOutcome(@TempDir Path directory)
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
            byte[] unverifiedTemporaryBytes = Files.readAllBytes(vanillaTemporary);

            M3PlayerDataFileReadback.reconcileCallbackTransition(
                    playerDataDirectory, transition, commitAfterState);

            Path restoredFile = playerDataDirectory.resolve(PLAYER_UUID + ".dat");
            NbtCompound restored = readPlayerFile(restoredFile);
            assertEquals(PLAYER_UUID, restored.getUuid("UUID"));
            assertEquals("previous", restored.getString("rsfabric_test_preserved"));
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
            assertTrue(Files.exists(vanillaTemporary), "recovery must preserve an unverified numeric backup");
            assertTrue(java.util.Arrays.equals(unverifiedTemporaryBytes, Files.readAllBytes(vanillaTemporary)));
        }
    }

    @Test
    void callbackWALRecoveryIgnoresValidUnverifiedBackupSidecar(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
        Path sidecar = playerDataDirectory.resolve(PLAYER_UUID + "-backup.dat");
        NbtCompound committedBackup = playerData(PLAYER_UUID, inventory());
        committedBackup.putString("rsfabric_test_source", "dat-old");
        NbtIo.writeCompressed(committedBackup, backup.toFile());
        NbtCompound staleSidecar = playerData(
                PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        staleSidecar.putString("rsfabric_test_source", "unverified-sidecar");
        NbtIo.writeCompressed(staleSidecar, sidecar.toFile());
        byte[] originalSidecar = Files.readAllBytes(sidecar);

        M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), true);

        NbtCompound recovered = readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"));
        assertEquals("dat-old", recovered.getString("rsfabric_test_source"));
        assertEquals(
                "minecraft:diamond",
                recovered.getList("Inventory", NbtElement.COMPOUND_TYPE).getCompound(0).getString("id"));
        assertTrue(Files.exists(backup));
        assertTrue(Files.exists(sidecar));
        assertTrue(java.util.Arrays.equals(originalSidecar, Files.readAllBytes(sidecar)));
    }

    @Test
    void recognizesTheSupportedJavaTempFileNameWithTwentyDigitSuffix(@TempDir Path directory) throws Exception {
        Path generatedDirectory = Files.createDirectories(directory.resolve("generated/playerdata"));
        Path generatedTemporary = Files.createTempFile(generatedDirectory, PLAYER_UUID + "-", ".dat");
        NbtIo.writeCompressed(
                playerData(PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1))),
                generatedTemporary.toFile());

        assertEquals(
                generatedTemporary,
                M3PlayerDataFileReadback.findSingleVanillaDiamondTemporaryFile(generatedDirectory, PLAYER_UUID));

        Path capturedShapeDirectory = Files.createDirectories(directory.resolve("captured-shape/playerdata"));
        Path capturedTwentyDigitTemporary =
                capturedShapeDirectory.resolve(PLAYER_UUID + "-11235872129936093121.dat");
        NbtIo.writeCompressed(
                playerData(PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1))),
                capturedTwentyDigitTemporary.toFile());

        assertEquals(
                capturedTwentyDigitTemporary,
                M3PlayerDataFileReadback.findSingleVanillaDiamondTemporaryFile(
                        capturedShapeDirectory, PLAYER_UUID));
    }

    @Test
    void callbackWALRecoveryFallsBackToDatOldWhenTheOnlyVanillaTempIsIncomplete(@TempDir Path directory)
            throws Exception {
        byte[][] incompleteFiles = {new byte[0], new byte[] {0x1f, (byte) 0x8b, 0x08}};
        for (int index = 0; index < incompleteFiles.length; index++) {
            Path isolatedWorld = Files.createDirectory(directory.resolve("invalid-temp-" + index));
            Path playerDataDirectory = Files.createDirectory(isolatedWorld.resolve("playerdata"));
            Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
            Path invalidTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
            NbtCompound committedBackup = playerData(PLAYER_UUID, inventory());
            committedBackup.putString("rsfabric_test_source", "dat-old");
            NbtIo.writeCompressed(committedBackup, backup.toFile());
            Files.write(invalidTemporary, incompleteFiles[index]);

            M3PlayerDataFileReadback.reconcileCallbackTransition(
                    playerDataDirectory, playerInventoryTransition(), true);

            NbtCompound recovered = readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"));
            assertEquals("dat-old", recovered.getString("rsfabric_test_source"));
            assertEquals(
                    "minecraft:diamond",
                    recovered.getList("Inventory", NbtElement.COMPOUND_TYPE).getCompound(0).getString("id"));
            assertTrue(Files.exists(backup));
            assertTrue(java.util.Arrays.equals(incompleteFiles[index], Files.readAllBytes(invalidTemporary)));
        }
    }

    @Test
    void callbackWALRecoveryFailsClosedWhenOnlyAnUnverifiedNumericTempExists(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path numericTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        NbtIo.writeCompressed(playerData(PLAYER_UUID, inventory()), numericTemporary.toFile());
        byte[] originalBytes = Files.readAllBytes(numericTemporary);

        assertThrows(
                IOException.class,
                () -> M3PlayerDataFileReadback.reconcileCallbackTransition(
                        playerDataDirectory, playerInventoryTransition(), false));

        assertFalse(Files.exists(playerDataDirectory.resolve(PLAYER_UUID + ".dat")));
        assertFalse(Files.exists(playerDataDirectory.resolve(PLAYER_UUID + ".dat_old")));
        assertTrue(Files.exists(numericTemporary));
        assertTrue(java.util.Arrays.equals(originalBytes, Files.readAllBytes(numericTemporary)));
    }

    @Test
    void callbackWALRecoveryIgnoresAndPreservesAnOversizedUnverifiedTemporary(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
        Path oversizedTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        NbtIo.writeCompressed(playerData(PLAYER_UUID, inventory()), backup.toFile());
        Files.write(oversizedTemporary, new byte[M3PlayerDataFileReadback.MAX_PLAYERDATA_BYTES + 1]);

        M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), true);

        assertEquals(
                1,
                readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"))
                        .getList("Inventory", NbtElement.COMPOUND_TYPE)
                        .size());
        assertTrue(Files.exists(backup));
        assertEquals(M3PlayerDataFileReadback.MAX_PLAYERDATA_BYTES + 1L, Files.size(oversizedTemporary));
    }

    @Test
    void callbackWALRecoveryIgnoresValidAndIncompleteNumericTemps(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
        Path incompleteTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        Path validTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-987654321.dat");
        NbtCompound committedBackup = playerData(PLAYER_UUID, inventory());
        committedBackup.putString("rsfabric_test_source", "dat-old");
        NbtIo.writeCompressed(committedBackup, backup.toFile());
        byte[] incompleteBytes = {0x1f, (byte) 0x8b, 0x08};
        Files.write(incompleteTemporary, incompleteBytes);
        NbtCompound inProgressSave = playerData(
                PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        inProgressSave.putString("rsfabric_test_source", "latest-temp");
        NbtIo.writeCompressed(inProgressSave, validTemporary.toFile());
        byte[] validTemporaryBytes = Files.readAllBytes(validTemporary);

        M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), true);

        NbtCompound recovered = readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"));
        assertEquals("dat-old", recovered.getString("rsfabric_test_source"));
        assertEquals(
                "minecraft:diamond",
                recovered.getList("Inventory", NbtElement.COMPOUND_TYPE).getCompound(0).getString("id"));
        assertTrue(Files.exists(backup));
        assertTrue(Files.exists(incompleteTemporary));
        assertTrue(java.util.Arrays.equals(incompleteBytes, Files.readAllBytes(incompleteTemporary)));
        assertTrue(Files.exists(validTemporary));
        assertTrue(java.util.Arrays.equals(validTemporaryBytes, Files.readAllBytes(validTemporary)));
    }

    @Test
    void callbackWALRecoveryCanCompleteTwoConsecutiveVanillaBackupGaps(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
        Path firstTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        Path secondTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-987654321.dat");
        var transition = playerInventoryTransition();
        NbtCompound firstSave = playerData(
                PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        firstSave.putString("rsfabric_test_source", "first-save");
        NbtCompound committedBackup = playerData(PLAYER_UUID, inventory());
        committedBackup.putString("rsfabric_test_source", "committed-backup");
        NbtIo.writeCompressed(committedBackup, backup.toFile());
        NbtIo.writeCompressed(firstSave, firstTemporary.toFile());
        byte[] firstTemporaryBytes = Files.readAllBytes(firstTemporary);

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, transition, true);

        assertTrue(Files.exists(firstTemporary));
        assertTrue(java.util.Arrays.equals(firstTemporaryBytes, Files.readAllBytes(firstTemporary)));
        Files.move(
                playerDataDirectory.resolve(PLAYER_UUID + ".dat"),
                backup,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        NbtCompound secondSave = playerData(
                PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        secondSave.putString("rsfabric_test_source", "second-save");
        NbtIo.writeCompressed(secondSave, secondTemporary.toFile());
        byte[] secondTemporaryBytes = Files.readAllBytes(secondTemporary);

        M3PlayerDataFileReadback.reconcileCallbackTransition(playerDataDirectory, transition, true);

        NbtCompound recovered = readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"));
        assertEquals("committed-backup", recovered.getString("rsfabric_test_source"));
        assertTrue(Files.exists(firstTemporary));
        assertTrue(Files.exists(secondTemporary));
        assertTrue(java.util.Arrays.equals(firstTemporaryBytes, Files.readAllBytes(firstTemporary)));
        assertTrue(java.util.Arrays.equals(secondTemporaryBytes, Files.readAllBytes(secondTemporary)));
    }

    @Test
    void callbackWALRecoveryUsesDatOldAndPreservesTwoMatchingNumericBackups(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path backup = playerDataDirectory.resolve(PLAYER_UUID + ".dat_old");
        Path firstTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        Path secondTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-987654321.dat");
        NbtCompound committedBackup = playerData(PLAYER_UUID, inventory());
        committedBackup.putString("rsfabric_test_source", "dat-old");
        NbtIo.writeCompressed(committedBackup, backup.toFile());
        NbtCompound firstSave = playerData(
                PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        firstSave.putString("rsfabric_test_source", "first");
        NbtCompound secondSave = playerData(
                PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        secondSave.putString("rsfabric_test_source", "second");
        NbtIo.writeCompressed(firstSave, firstTemporary.toFile());
        NbtIo.writeCompressed(secondSave, secondTemporary.toFile());
        byte[] firstBytes = Files.readAllBytes(firstTemporary);
        byte[] secondBytes = Files.readAllBytes(secondTemporary);

        M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), true);

        NbtCompound recovered = readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"));
        assertEquals("dat-old", recovered.getString("rsfabric_test_source"));
        assertEquals(1, recovered.getList("Inventory", NbtElement.COMPOUND_TYPE).size());
        assertTrue(Files.exists(backup));
        assertTrue(Files.exists(playerDataDirectory.resolve(PLAYER_UUID + ".dat")));
        assertTrue(java.util.Arrays.equals(firstBytes, Files.readAllBytes(firstTemporary)));
        assertTrue(java.util.Arrays.equals(secondBytes, Files.readAllBytes(secondTemporary)));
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
            NbtCompound completedTemporary = playerData(
                    PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
            Path completedTemporaryFile = playerDataDirectory.resolve(PLAYER_UUID + "-111111111.dat");
            NbtIo.writeCompressed(completedTemporary, completedTemporaryFile.toFile());
            byte[] completedTemporaryBytes = Files.readAllBytes(completedTemporaryFile);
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
            assertTrue(Files.exists(completedTemporaryFile), "an unverified temp must remain untouched");
            assertTrue(java.util.Arrays.equals(completedTemporaryBytes, Files.readAllBytes(completedTemporaryFile)));
            try (var files = Files.list(playerDataDirectory)) {
                assertEquals(
                        5,
                        files.count(),
                        "recovery must preserve all UUID-prefixed files whose save ownership is unverified");
            }
        }
    }

    @Test
    void callbackWALRecoveryIgnoresAndPreservesUnverifiedTemporaryFileStorm(@TempDir Path directory)
            throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path first = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(), PLAYER_UUID);
        Files.move(playerDataDirectory.resolve(PLAYER_UUID + ".dat"), playerDataDirectory.resolve(PLAYER_UUID + ".dat_old"));
        writePlayerData(playerDataDirectory, PLAYER_UUID, inventory(item((byte) 0, "minecraft:diamond", (byte) 1)));
        Files.move(playerDataDirectory.resolve(PLAYER_UUID + ".dat"), first);
        for (int index = 1; index < 65; index++) {
            Files.copy(
                    first,
                    playerDataDirectory.resolve(PLAYER_UUID + "-" + String.format("%09d", 123456789 + index) + ".dat"));
        }

        M3PlayerDataFileReadback.reconcileCallbackTransition(
                playerDataDirectory, playerInventoryTransition(), false);

        assertEquals(
                0,
                readPlayerFile(playerDataDirectory.resolve(PLAYER_UUID + ".dat"))
                        .getList("Inventory", NbtElement.COMPOUND_TYPE)
                        .size());
        assertTrue(Files.exists(playerDataDirectory.resolve(PLAYER_UUID + ".dat_old")));
        assertTrue(Files.exists(first));
        try (var files = Files.list(playerDataDirectory)) {
            assertEquals(67, files.count(), "recovery must add only the canonical file and leave all inputs intact");
        }
    }

    @Test
    void crashProbeDiscoveryBoundsAllUuidPrefixedEntriesIncludingSidecars(@TempDir Path directory) throws Exception {
        Path playerDataDirectory = Files.createDirectory(directory.resolve("playerdata"));
        Path validTemporary = playerDataDirectory.resolve(PLAYER_UUID + "-123456789.dat");
        writePlayerData(
                playerDataDirectory,
                PLAYER_UUID,
                inventory(item((byte) 0, "minecraft:diamond", (byte) 1)),
                PLAYER_UUID);
        Files.move(playerDataDirectory.resolve(PLAYER_UUID + ".dat"), validTemporary);
        byte[] originalTemporary = Files.readAllBytes(validTemporary);
        Path[] sidecars = new Path[65];
        for (int index = 0; index < sidecars.length; index++) {
            Path sidecar = playerDataDirectory.resolve(PLAYER_UUID + "-backup-" + index + ".dat");
            Files.writeString(sidecar, "unverified sidecar " + index);
            sidecars[index] = sidecar;
        }

        assertThrows(
                IOException.class,
                () -> M3VanillaPlayerDataBackupCrashProbe.findIncomingTemporary(playerDataDirectory, PLAYER_UUID));

        assertTrue(java.util.Arrays.equals(originalTemporary, Files.readAllBytes(validTemporary)));
        for (Path sidecar : sidecars) {
            assertTrue(Files.exists(sidecar));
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

    private static M3WorldCommitPersistentState.PlayerInventoryTransition placementInventoryTransition() {
        return new M3WorldCommitPersistentState.PlayerInventoryTransition(
                1,
                UUID.fromString("01adcfb0-97bb-49a2-8a42-03df9c4e6f12"),
                1,
                PLAYER_UUID,
                M3PlayerInventoryCallbackReceipt.PLACEMENT_VERSION,
                M3PlayerInventoryCallbackReceipt.PLACEMENT_CALLBACK_ID,
                M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                M3PlayerInventoryCallbackReceipt.SLOT,
                "minecraft:stone",
                1,
                "minecraft:air",
                0);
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
