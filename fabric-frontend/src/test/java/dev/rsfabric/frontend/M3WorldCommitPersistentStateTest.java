package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Assumptions;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.HexFormat;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3WorldCommitPersistentStateTest {
    private static M3WorldCommitPersistentState.Snapshot snapshot(long sequence, long revision, String before, String after) {
        return snapshot(
                UUID.fromString("00000000-0000-0000-0000-000000000002"), sequence, revision, before, after);
    }

    private static M3WorldCommitPersistentState.Snapshot snapshot(
            UUID epoch, long sequence, long revision, String before, String after) {
        return M3WorldCommitPersistentState.Snapshot.create(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                epoch,
                UUID.nameUUIDFromBytes(("m3-idempotency-" + epoch + "-" + sequence)
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                sequence,
                revision,
                "minecraft:overworld",
                -16,
                72,
                32,
                before,
                (int) (500 + sequence),
                after,
                (int) (600 + sequence));
    }

    private static M3WorldCommitPersistentState.Snapshot linkedSnapshot(
            UUID epoch,
            long sequence,
            long revision,
            String before,
            int beforeStateId,
            String after,
            int afterStateId) {
        return M3WorldCommitPersistentState.Snapshot.create(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                epoch,
                UUID.nameUUIDFromBytes(("m3-linked-idempotency-" + epoch + "-" + sequence)
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                sequence,
                revision,
                "minecraft:overworld",
                -16,
                72,
                32,
                before,
                beforeStateId,
                after,
                afterStateId);
    }

    @Test
    void persistentStateRoundTripsCommittedPendingAndRollbackJournalReceipts() {
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                4,
                19,
                "minecraft:glass",
                519,
                "minecraft:gold_block",
                2091);
        M3WorldCommitPersistentState.Snapshot pending = linkedSnapshot(
                committed.epoch(),
                6,
                21,
                "minecraft:gold_block",
                2091,
                "minecraft:iron_block",
                4096);
        M3WorldCommitPersistentState.Snapshot rollback = snapshot(5, 20, "minecraft:air", "minecraft:gold_block");
        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(nbtV3(
                committed.encode(), pending.encode(), ""));
        NbtCompound serialized = loaded.writeNbt(new NbtCompound());

        assertEquals(6, serialized.getInt("schema"));
        assertEquals(committed.encode(), serialized.getString("committed_receipt"));
        assertEquals(pending.encode(), serialized.getString("pending_receipt"));
        assertEquals(pending.encode(), serialized.getString("rollback_receipt"));
        assertEquals(committed, M3WorldCommitPersistentState.decodeSnapshot(serialized.getString("committed_receipt")));
        assertEquals(pending, M3WorldCommitPersistentState.decodeSnapshot(serialized.getString("pending_receipt")));

        NbtCompound firstCommitPending = M3WorldCommitPersistentState.fromNbt(nbtV3(
                "", pending.encode(), rollback.encode())).writeNbt(new NbtCompound());
        assertEquals(rollback.encode(), firstCommitPending.getString("rollback_receipt"));
    }

    @Test
    void schemaFourPreservesFirstSavedBaselineAcrossCoalescedSameTargetCommits() {
        UUID committedEpoch = UUID.fromString("00000000-0000-0000-0000-000000000032");
        UUID pendingEpoch = UUID.fromString("00000000-0000-0000-0000-000000000033");
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                committedEpoch, 240, 40, "minecraft:gold_block", 2091, "minecraft:iron_block", 2092);
        M3WorldCommitPersistentState.Snapshot firstPending = linkedSnapshot(
                pendingEpoch, 1, 41, "minecraft:iron_block", 2092, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot coalescedPending = linkedSnapshot(
                pendingEpoch, 240, 280, "minecraft:gold_block", 2091, "minecraft:iron_block", 2092);

        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(
                nbtV4(committed.encode(), coalescedPending.encode(), firstPending.encode()));
        NbtCompound serialized = loaded.writeNbt(new NbtCompound());

        assertEquals(committed.encode(), serialized.getString("committed_receipt"));
        assertEquals(coalescedPending.encode(), serialized.getString("pending_receipt"));
        assertEquals(firstPending.encode(), serialized.getString("rollback_receipt"));
        assertEquals(
                committed,
                M3WorldCommitPersistentState.recoverySnapshot(
                        committed, coalescedPending, false, false, true));

        M3WorldCommitPersistentState.Snapshot discontinuousBaseline = linkedSnapshot(
                pendingEpoch, 1, 41, "minecraft:glass", 519, "minecraft:gold_block", 2091);
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV4(committed.encode(), coalescedPending.encode(), discontinuousBaseline.encode())));
    }

    @Test
    void schemaFivePersistsBoundedWorldAuthorityCheckpointAndRequiresItsField() {
        M3WorldCommitPersistentState.Snapshot committed =
                snapshot(8, 31, "minecraft:glass", "minecraft:air");
        String checkpoint = "RSFWA|1|" + committed.worldId() + "|31|1|0||" + "0".repeat(64);
        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(
                nbtV5(committed.encode(), "", "", checkpoint));
        NbtCompound serialized = loaded.writeNbt(new NbtCompound());

        assertEquals(6, serialized.getInt("schema"));
        assertEquals(checkpoint, serialized.getString("world_authority_checkpoint"));
        assertEquals("rust", serialized.getString("committed_authority_owner"));
        assertEquals("unknown", serialized.getString("pending_authority_owner"));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV5(committed.encode(), "", "", "not-a-checkpoint")));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(nbtV5(committed.encode(), "", "", "x".repeat(45 * 1024))));

        NbtCompound missingCheckpoint = nbtV4(committed.encode(), "", "");
        missingCheckpoint.putInt("schema", 5);
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(missingCheckpoint));
    }

    @Test
    void receiptOnlyRevisionOneMigratesToJavaOwnerInsteadOfInventingRustProvenance() {
        M3WorldCommitPersistentState.Snapshot firstJavaReceipt =
                snapshot(1, 1, "minecraft:glass", "minecraft:air");

        NbtCompound migrated = M3WorldCommitPersistentState.fromNbt(
                        nbtV5(firstJavaReceipt.encode(), "", "", ""))
                .writeNbt(new NbtCompound());

        assertEquals(6, migrated.getInt("schema"));
        assertEquals("java", migrated.getString("committed_authority_owner"));
        assertEquals("unknown", migrated.getString("pending_authority_owner"));
        assertEquals("", migrated.getString("world_authority_checkpoint"));
        assertFalse(M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(
                true, false, migrated.getString("committed_authority_owner")));
    }

    @Test
    void javaOwnedDurableReceiptDoesNotReassertRustBaselineOnRestart() {
        assertFalse(M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(true, false, "java"));
        assertTrue(M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(true, false, "rust"));
        assertFalse(M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(false, true, "java"));
        assertTrue(M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(false, true, "rust"));
        // Non-durable marker receipts still seed the Rust commit gate used by that fixture.
        assertTrue(M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(false, false, "java"));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.shouldRestoreRustWorldCommitBaseline(true, false, "unknown"));
    }

    @Test
    void durableReceiptDoesNotRequireGlobalWorldFlushAfterExactVanillaSave() {
        assertFalse(M3WorldCommitPersistentState.shouldAcknowledgeDurableReceiptAfterVanillaSave(
                false, false, true));
        assertTrue(M3WorldCommitPersistentState.shouldAcknowledgeDurableReceiptAfterVanillaSave(
                true, false, false));
        assertTrue(M3WorldCommitPersistentState.shouldAcknowledgeDurableReceiptAfterVanillaSave(
                true, false, true));
        assertFalse(M3WorldCommitPersistentState.shouldAcknowledgeDurableReceiptAfterVanillaSave(
                true, true, false));
        assertTrue(M3WorldCommitPersistentState.shouldAcknowledgeDurableReceiptAfterVanillaSave(
                true, true, true));
    }

    @Test
    void javaOwnedBaselineUsesRevisionOnlyRestoreOnlyForDurableOrRecoveryModes() {
        assertFalse(M3WorldCommitPersistentState.shouldRestoreJavaOwnedWorldCommitBaseline(false, false));
        assertTrue(M3WorldCommitPersistentState.shouldRestoreJavaOwnedWorldCommitBaseline(false, true));
        assertTrue(M3WorldCommitPersistentState.shouldRestoreJavaOwnedWorldCommitBaseline(true, false));
        assertTrue(M3WorldCommitPersistentState.shouldRestoreJavaOwnedWorldCommitBaseline(true, true));
    }

    @Test
    void javaWorldEmptyStartupReconcilesPersistedAuthorityBeforeEnteringJavaMode() {
        assertTrue(M3WorldCommitPersistentState.shouldReconcileJavaWorldAuthorityStartup(true, true, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileJavaWorldAuthorityStartup(false, true, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileJavaWorldAuthorityStartup(true, false, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileJavaWorldAuthorityStartup(true, true, true));
        assertTrue(M3WorldCommitPersistentState.shouldReconcileDisabledM3AuthorityStartup(true, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileDisabledM3AuthorityStartup(false, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileDisabledM3AuthorityStartup(true, true));
        assertDoesNotThrow(
                () -> M3WorldCommitPersistentState.requireJavaWorldAuthorityStartupCheckpointMatch(true));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.requireJavaWorldAuthorityStartupCheckpointMatch(false));
    }

    @Test
    void javaStartupCheckpointReconciliationChecksEveryTrackedCellBeforeDiscardingRustOwnership() {
        int glassStateId = 519;
        int goldStateId = 2091;
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000042");
        M3WorldCommitPersistentState.Snapshot receipt = linkedSnapshot(
                epoch, 2, 2, "minecraft:glass", glassStateId, "minecraft:air", 0);
        BlockPos receiptPosition = new BlockPos(-16, 72, 32);
        BlockPos retainedPosition = new BlockPos(-15, 72, 32);
        String checkpointCells = "minecraft:overworld|-16|72|32|minecraft:air|0\n"
                + "minecraft:overworld|-15|72|32|minecraft:glass|" + glassStateId;
        Map<M3WorldDimension.CellKey, M3WorldCommitPersistentState.LiveBlockState> liveStates = Map.of(
                M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, receiptPosition),
                new M3WorldCommitPersistentState.LiveBlockState("minecraft:air", 0),
                M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, retainedPosition),
                new M3WorldCommitPersistentState.LiveBlockState("minecraft:glass", glassStateId));

        assertTrue(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                checkpointCells, receipt, false, liveStates));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                checkpointCells,
                receipt,
                false,
                Map.of(
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, receiptPosition),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:air", 0),
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, retainedPosition),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:stone", 1))));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                checkpointCells,
                receipt,
                false,
                Map.of(
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, receiptPosition),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:air", 0))));

        M3WorldCommitPersistentState.Snapshot oneAheadReceipt = linkedSnapshot(
                epoch, 3, 3, "minecraft:glass", glassStateId, "minecraft:gold_block", goldStateId);
        String oneAheadCheckpointCells = "minecraft:overworld|-16|72|32|minecraft:glass|" + glassStateId + "\n"
                + "minecraft:overworld|-15|72|32|minecraft:glass|" + glassStateId;
        assertTrue(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                oneAheadCheckpointCells,
                oneAheadReceipt,
                true,
                Map.of(
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, retainedPosition),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:glass", glassStateId))));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                oneAheadCheckpointCells,
                oneAheadReceipt,
                true,
                Map.of(
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, retainedPosition),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:stone", 1))));
    }

    @Test
    void checkpointLiveStateKeysDoNotAliasEqualCoordinatesAcrossVanillaDimensions() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000042");
        M3WorldCommitPersistentState.Snapshot receipt = linkedSnapshot(
                epoch, 2, 2, "minecraft:glass", 519, "minecraft:air", 0);
        BlockPos position = new BlockPos(-16, 72, 32);
        String checkpointCells = "minecraft:overworld|-16|72|32|minecraft:air|0\n"
                + "minecraft:the_nether|-16|72|32|minecraft:glass|519";
        assertTrue(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                checkpointCells,
                receipt,
                false,
                Map.of(
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, position),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:air", 0),
                        M3WorldDimension.cellKey(M3WorldDimension.NETHER, position),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:glass", 519))));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointCellsMatchLiveStates(
                checkpointCells,
                receipt,
                false,
                Map.of(
                        M3WorldDimension.cellKey(M3WorldDimension.OVERWORLD, position),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:air", 0),
                        M3WorldDimension.cellKey(M3WorldDimension.NETHER, position),
                        new M3WorldCommitPersistentState.LiveBlockState("minecraft:stone", 1))));
    }

    @Test
    void nonDurableRustWorldTimeStartupReconciliationRequiresJavaAuthorityWithoutRecovery() {
        assertTrue(M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                true, true, true, false, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                false, true, true, false, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                true, false, true, false, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                true, true, false, false, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                true, true, true, true, false));
        assertFalse(M3WorldCommitPersistentState.shouldReconcileNonDurableJavaWorldTimeStartup(
                true, true, true, false, true));
        assertFalse(M3WorldCommitPersistentState.shouldRestoreJavaOwnedWorldCommitBaseline(false, false));
    }

    @Test
    void schemaSixPersistsExplicitOwnerAndRejectsCheckpointOwnerContradictions() {
        M3WorldCommitPersistentState.Snapshot firstReceipt =
                snapshot(1, 1, "minecraft:glass", "minecraft:air");
        String checkpoint = "RSFWA|1|" + firstReceipt.worldId() + "|1|1|0||" + "0".repeat(64);

        NbtCompound javaReceipt = M3WorldCommitPersistentState.fromNbt(
                        nbtV6(firstReceipt.encode(), "", "", "", "java", "unknown"))
                .writeNbt(new NbtCompound());
        assertEquals("java", javaReceipt.getString("committed_authority_owner"));
        assertEquals("", javaReceipt.getString("world_authority_checkpoint"));

        NbtCompound rustReceipt = M3WorldCommitPersistentState.fromNbt(
                        nbtV6(firstReceipt.encode(), "", "", checkpoint, "rust", "unknown"))
                .writeNbt(new NbtCompound());
        assertEquals("rust", rustReceipt.getString("committed_authority_owner"));
        assertEquals(checkpoint, rustReceipt.getString("world_authority_checkpoint"));

        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV6(firstReceipt.encode(), "", "", checkpoint, "java", "unknown")));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV6(firstReceipt.encode(), "", "", "", "unknown", "unknown")));
    }

    @Test
    void firstJavaOwnedWriteKeepsCommittedOwnerUnknownUntilReceiptPromotion() {
        M3WorldCommitPersistentState.Snapshot firstJavaReceipt =
                snapshot(1, 1, "minecraft:glass", "minecraft:air");

        assertEquals("unknown", M3WorldCommitPersistentState.committedAuthorityOwnerAfterJavaWrite(false));
        assertEquals("java", M3WorldCommitPersistentState.committedAuthorityOwnerAfterJavaWrite(true));

        NbtCompound pendingFirstWrite = M3WorldCommitPersistentState.fromNbt(nbtV6(
                        "",
                        firstJavaReceipt.encode(),
                        firstJavaReceipt.encode(),
                        "",
                        "unknown",
                        "java"))
                .writeNbt(new NbtCompound());
        assertEquals("", pendingFirstWrite.getString("committed_receipt"));
        assertEquals(firstJavaReceipt.encode(), pendingFirstWrite.getString("pending_receipt"));
        assertEquals("unknown", pendingFirstWrite.getString("committed_authority_owner"));
        assertEquals("java", pendingFirstWrite.getString("pending_authority_owner"));
    }

    @Test
    void trackedRustCellsRemainVisibleWhenDurablePlayerActionIsDisabledAtRuntime() {
        String property = "rsfabric.m3.playerActionDurableCommit";
        String previous = System.getProperty(property);
        try {
            System.setProperty(property, "false");
            String checkpoint = "RSFWA|1|00000000-0000-0000-0000-000000000001|2|1|0||"
                    + "0".repeat(64);

            assertTrue(M3WorldCommitPersistentState.hasTrackedWorldAuthorityCells("rust", checkpoint));
            assertFalse(M3WorldCommitPersistentState.hasTrackedWorldAuthorityCells("java", checkpoint));
            assertFalse(M3WorldCommitPersistentState.hasTrackedWorldAuthorityCells("rust", ""));
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    void incompleteAuthorityHandoffRemainsGuardedAfterActiveOwnerChangesToJava() {
        assertTrue(M3WorldCommitPersistentState.hasTrackedWorldAuthorityCells("java", "", true));
        assertFalse(M3WorldCommitPersistentState.hasTrackedWorldAuthorityCells("java", "", false));
    }

    @Test
    void startupTransfersRustOwnershipOnlyWithoutDurableCommitOrRecoveryCapability() {
        assertTrue(M3WorldCommitPersistentState.shouldTransferRustAuthorityToJavaAtStartup(false, false, "rust"));
        assertFalse(M3WorldCommitPersistentState.shouldTransferRustAuthorityToJavaAtStartup(true, false, "rust"));
        assertFalse(M3WorldCommitPersistentState.shouldTransferRustAuthorityToJavaAtStartup(false, true, "rust"));
        assertFalse(M3WorldCommitPersistentState.shouldTransferRustAuthorityToJavaAtStartup(true, true, "rust"));
        assertFalse(M3WorldCommitPersistentState.shouldTransferRustAuthorityToJavaAtStartup(false, false, "java"));
    }

    @Test
    void authorityCheckpointStartupRequiresReceiptWorldAndCompleteHeader() throws Exception {
        M3WorldCommitPersistentState.Snapshot receipt =
                snapshot(1, 1, "minecraft:glass", "minecraft:air");
        String matchingComplete = authorityCheckpoint(receipt, receipt.worldId(), true);
        String wrongWorld = authorityCheckpoint(
                receipt, UUID.fromString("00000000-0000-0000-0000-000000000099"), true);
        String incomplete = authorityCheckpoint(receipt, receipt.worldId(), false);

        assertTrue(M3WorldCommitPersistentState.authorityCheckpointAtReceiptRevision(matchingComplete, receipt));
        assertTrue(M3WorldCommitPersistentState.authorityCheckpointAtReceiptRevision(wrongWorld, receipt));
        assertTrue(M3WorldCommitPersistentState.authorityCheckpointAtReceiptRevision(incomplete, receipt));
        assertTrue(M3WorldCommitPersistentState.authorityCheckpointIdentityAndCompletenessMatch(
                matchingComplete, receipt));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointIdentityAndCompletenessMatch(
                wrongWorld, receipt));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointIdentityAndCompletenessMatch(
                incomplete, receipt));
    }

    @Test
    void startupIdentityPreflightRejectsForeignCommittedPendingRollbackAndCheckpointBeforeRecovery()
            throws Exception {
        M3WorldCommitPersistentState.Snapshot committed = snapshot(1, 1, "minecraft:glass", "minecraft:air");
        UUID foreignWorldId = UUID.fromString("00000000-0000-0000-0000-000000000099");
        M3WorldCommitPersistentState.Snapshot foreign = M3WorldCommitPersistentState.Snapshot.create(
                foreignWorldId,
                committed.epoch(),
                committed.idempotencyKey(),
                committed.sequence(),
                committed.revision(),
                committed.dimension(),
                committed.x(),
                committed.y(),
                committed.z(),
                committed.beforeBlockId(),
                committed.beforeBlockStateId(),
                committed.afterBlockId(),
                committed.afterBlockStateId());
        String matchingCheckpoint = authorityCheckpoint(committed, committed.worldId(), true);
        String foreignCheckpoint = authorityCheckpoint(committed, foreignWorldId, true);

        assertTrue(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(),
                matchingCheckpoint,
                committed.encode(),
                committed.encode(),
                committed.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(), matchingCheckpoint, foreign.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(), "", foreign.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(), matchingCheckpoint, committed.encode(), foreign.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(), "", "", foreign.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(), matchingCheckpoint, committed.encode(), "", foreign.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                committed.worldId().toString(), foreignCheckpoint, committed.encode()));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                null, "", ""));
        assertFalse(M3WorldCommitPersistentState.startupStateMatchesActiveWorld(
                "00000000-0000-0000-0000-000000000000", "", committed.encode()));
    }

    @Test
    void missingCheckpointRecoveryRequiresAResolvedLaterRustReceipt() throws Exception {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000042");
        M3WorldCommitPersistentState.Snapshot initial = linkedSnapshot(
                epoch, 1, 1, "minecraft:glass", 519, "minecraft:air", 0);
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                epoch, 2, 2, "minecraft:air", 0, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot pending = linkedSnapshot(
                epoch, 3, 3, "minecraft:gold_block", 2091, "minecraft:air", 0);

        assertTrue(M3WorldCommitPersistentState.fromNbt(
                nbtV6(committed.encode(), "", "", "", "rust", "unknown"))
                .canRecoverMissingCheckpointAsJava(committed));
        assertFalse(M3WorldCommitPersistentState.fromNbt(
                nbtV6(initial.encode(), "", "", "", "rust", "unknown"))
                .canRecoverMissingCheckpointAsJava(initial));
        assertFalse(M3WorldCommitPersistentState.fromNbt(
                nbtV6(committed.encode(), "", "", "", "java", "unknown"))
                .canRecoverMissingCheckpointAsJava(committed));
        assertFalse(M3WorldCommitPersistentState.fromNbt(
                nbtV6(committed.encode(), pending.encode(), pending.encode(), "", "rust", "rust"))
                .canRecoverMissingCheckpointAsJava(committed));
        assertFalse(M3WorldCommitPersistentState.fromNbt(
                nbtV6(committed.encode(), "", "",
                        authorityCheckpoint(committed, committed.worldId(), 2, true, "minecraft:gold_block", 2091, 2),
                        "rust", "unknown"))
                .canRecoverMissingCheckpointAsJava(committed));
    }

    @Test
    void startupCheckpointPreflightDecodesCheckpointBeforeAcceptingPendingWal() throws Exception {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000042");
        UUID worldId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                epoch, 1, 1, "minecraft:glass", 519, "minecraft:air", 0);
        M3WorldCommitPersistentState.Snapshot pending = linkedSnapshot(
                epoch, 2, 2, "minecraft:air", 0, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot nextPending = linkedSnapshot(
                epoch, 3, 3, "minecraft:gold_block", 2091, "minecraft:iron_block", 2092);
        String completeCheckpoint = authorityCheckpoint(
                committed, worldId, 1, true, "minecraft:air", 0, 1);
        String completeCells = "minecraft:overworld|-16|72|32|minecraft:air|0";

        assertTrue(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), pending.encode(), completeCheckpoint, completeCells));
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), pending.encode(), "", ""),
                "a Rust-owned pending WAL cannot be recovered without its committed authority checkpoint");
        assertTrue(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), "", "", ""),
                "the initial Rust receipt can be checked directly against the live receipt cell");
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                "00000000-0000-0000-0000-000000000099", "rust", committed.encode(), "", "", ""),
                "an empty Rust checkpoint must still match the active world identity");
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", pending.encode(), "", "", ""),
                "a later Rust receipt cannot prove that its complete tracked-cell checkpoint is empty");
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), pending.encode(), completeCheckpoint, ""),
                "Rust must return decoded complete cells before startup accepts the WAL");

        String corruptDigest = completeCheckpoint.substring(0, completeCheckpoint.lastIndexOf('|') + 1)
                + "0".repeat(64);
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), pending.encode(), corruptDigest, ""),
                "a corrupt checksum has no Rust-decoded cell rows and must fail before recovery");

        String staleCheckpoint = authorityCheckpoint(
                pending, worldId, 1, true, "minecraft:air", 0, 1);
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", pending.encode(), nextPending.encode(), staleCheckpoint, completeCells),
                "a pending WAL cannot be reconciled from a checkpoint older than its committed receipt");

        String incompleteCheckpoint = authorityCheckpoint(
                committed, worldId, 1, false, "minecraft:air", 0, 1);
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), pending.encode(), incompleteCheckpoint, completeCells));
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", committed.encode(), pending.encode(), completeCheckpoint,
                "minecraft:overworld|-16|72|32|minecraft:gold_block|2091"),
                "the committed receipt target must match the checkpoint at its exact revision");

        String oneRevisionBehindCheckpoint = authorityCheckpoint(
                pending, worldId, 1, true, "minecraft:air", 0, 1);
        assertTrue(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", pending.encode(), "", oneRevisionBehindCheckpoint, completeCells),
                "a committed receipt may be one revision ahead when its exact before-state is still checkpointed");
        assertFalse(M3WorldCommitPersistentState.startupAuthorityCheckpointMatchesReceipt(
                worldId.toString(), "rust", pending.encode(), "", oneRevisionBehindCheckpoint,
                "minecraft:overworld|-16|72|32|minecraft:gold_block|2091"),
                "an older checkpoint must still preserve the committed receipt's exact before-state");
    }

    @Test
    void startupParticipantIdentityPreflightReadsThePersistedFileWithoutChangingIt(@TempDir Path worldRoot)
            throws Exception {
        UUID worldId = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID foreignWorldId = UUID.fromString("00000000-0000-0000-0000-000000000099");
        M3WorldCommitPersistentState.Snapshot receipt = snapshot(1, 1, "minecraft:glass", "minecraft:air");
        String checkpoint = authorityCheckpoint(receipt, worldId, true);
        Path dataDirectory = Files.createDirectories(worldRoot.resolve("data"));
        Path participantFile = dataDirectory.resolve("rsfabric_m3_world_commit.dat");

        assertTrue(M3WorldCommitPersistentState.startupParticipantMatchesActiveWorld(
                worldId.toString(), worldRoot));

        NbtCompound root = new NbtCompound();
        root.put("data", nbtV6(receipt.encode(), "", "", checkpoint, "rust", "unknown"));
        NbtIo.writeCompressed(root, participantFile.toFile());
        byte[] before = Files.readAllBytes(participantFile);

        assertTrue(M3WorldCommitPersistentState.startupParticipantMatchesActiveWorld(
                worldId.toString(), worldRoot));
        assertFalse(M3WorldCommitPersistentState.startupParticipantMatchesActiveWorld(
                foreignWorldId.toString(), worldRoot));
        assertTrue(Arrays.equals(before, Files.readAllBytes(participantFile)));
    }

    @Test
    void nonDurableRustWorldTimeWithoutReceiptAcceptsOnlyAnEmptyUnknownOwnerState() {
        String[] emptyState = new String[11];
        Arrays.fill(emptyState, "");
        assertTrue(M3WorldCommitPersistentState.nonDurableStartupWithoutReceiptIsPristine(
                "unknown", "unknown", emptyState));
        assertFalse(M3WorldCommitPersistentState.nonDurableStartupWithoutReceiptIsPristine(
                "java", "unknown", emptyState));
        assertFalse(M3WorldCommitPersistentState.nonDurableStartupWithoutReceiptIsPristine(
                "unknown", "rust", emptyState));

        for (int index = 0; index < emptyState.length; index++) {
            String[] inconsistentState = emptyState.clone();
            inconsistentState[index] = "unexpected-persisted-state";
            assertFalse(M3WorldCommitPersistentState.nonDurableStartupWithoutReceiptIsPristine(
                    "unknown", "unknown", inconsistentState),
                    "nonempty participant field must reject the no-receipt startup: " + index);
        }
    }

    private static String authorityCheckpoint(
            M3WorldCommitPersistentState.Snapshot receipt, UUID checkpointWorldId, boolean complete)
            throws Exception {
        return authorityCheckpoint(
                receipt,
                checkpointWorldId,
                receipt.revision(),
                complete,
                receipt.afterBlockId(),
                receipt.afterBlockStateId(),
                receipt.revision());
    }

    private static String authorityCheckpoint(
            M3WorldCommitPersistentState.Snapshot receipt,
            UUID checkpointWorldId,
            long checkpointRevision,
            boolean complete,
            String cellBlockId,
            int cellStateId,
            long cellRevision)
            throws Exception {
        String payload = String.join(
                "|",
                "RSFWA",
                "1",
                checkpointWorldId.toString(),
                Long.toString(checkpointRevision),
                complete ? "1" : "0",
                "1",
                String.join(
                        ",",
                        receipt.dimension(),
                        Integer.toString(receipt.x()),
                        Integer.toString(receipt.y()),
                        Integer.toString(receipt.z()),
                        cellBlockId,
                        Integer.toString(cellStateId),
                        Long.toString(cellRevision)));
        byte[] checksum = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.US_ASCII));
        return payload + "|" + HexFormat.of().formatHex(checksum);
    }

    @Test
    void checkpointOneRevisionBehindReceiptCannotRemainRustAuthorityAfterRecovery() {
        M3WorldCommitPersistentState.Snapshot firstReceipt =
                linkedSnapshot(UUID.fromString("00000000-0000-0000-0000-000000000042"), 1, 1,
                        "minecraft:glass", 519, "minecraft:air", 0);
        M3WorldCommitPersistentState.Snapshot recoveredReceipt =
                linkedSnapshot(firstReceipt.epoch(), 2, 2, "minecraft:glass", 519, "minecraft:air", 0);
        String revisionOneCheckpoint =
                "RSFWA|1|" + firstReceipt.worldId() + "|1|1|0||" + "0".repeat(64);
        String revisionTwoCheckpoint =
                "RSFWA|1|" + recoveredReceipt.worldId() + "|2|1|0||" + "0".repeat(64);

        assertTrue(M3WorldCommitPersistentState.authorityCheckpointAtReceiptRevision(
                revisionOneCheckpoint, firstReceipt));
        assertFalse(M3WorldCommitPersistentState.authorityCheckpointAtReceiptRevision(
                revisionOneCheckpoint, recoveredReceipt));
        assertTrue(M3WorldCommitPersistentState.authorityCheckpointAtReceiptRevision(
                revisionTwoCheckpoint, recoveredReceipt));
    }

    @Test
    void playerActionIntentAcceptsOnlyRustReservedNextRevision() {
        M3WorldCommitPersistentState.Snapshot committed = snapshot(9, 40, "minecraft:glass", "minecraft:gold_block");

        assertEquals(
                41,
                M3WorldCommitPersistentState.requireReservedRevisionFollowsBaseline(committed, 41));
        assertEquals(
                1,
                M3WorldCommitPersistentState.requireReservedRevisionFollowsBaseline(null, 1));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.requireReservedRevisionFollowsBaseline(committed, 40));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.requireReservedRevisionFollowsBaseline(null, 0));
    }

    @Test
    void durableReadbackRejectsAStalePendingReceiptEvenWhenItMatchesTheExpectedSnapshot() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000034");
        M3WorldCommitPersistentState.Snapshot oldCommitted = linkedSnapshot(
                epoch, 53, 53, "minecraft:iron_block", 2092, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot rollback = linkedSnapshot(
                epoch, 54, 54, "minecraft:gold_block", 2091, "minecraft:iron_block", 2092);
        M3WorldCommitPersistentState.Snapshot expected = linkedSnapshot(
                epoch, 235, 235, "minecraft:iron_block", 2092, "minecraft:gold_block", 2091);

        M3WorldCommitPersistentState staleWal = M3WorldCommitPersistentState.fromNbt(
                nbtV4(oldCommitted.encode(), expected.encode(), rollback.encode()));
        assertFalse(M3WorldCommitPersistentState.hasExactCommittedReceipt(staleWal, expected));

        M3WorldCommitPersistentState committed = M3WorldCommitPersistentState.fromNbt(
                nbtV4(expected.encode(), "", ""));
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(committed, expected));
    }

    @Test
    void legacyReceiptLoadsAsUncommittedIntentForLiveChunkReconciliation() {
        String legacyReceipt = snapshot(4, 19, "minecraft:glass", "minecraft:gold_block").encode();
        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(nbtV1(legacyReceipt));
        NbtCompound migrated = loaded.writeNbt(new NbtCompound());

        assertEquals(6, migrated.getInt("schema"));
        assertEquals("", migrated.getString("committed_receipt"));
        assertEquals(legacyReceipt, migrated.getString("pending_receipt"));
        assertEquals(legacyReceipt, migrated.getString("rollback_receipt"));
    }

    @Test
    void persistentStateRejectsChangedPayloadChecksumAndUnknownSchema() {
        String encoded = snapshot(4, 19, "minecraft:glass", "minecraft:gold_block").encode();
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(encoded.replace("|19|", "|20|")));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(encoded + "|extra"));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot("RSFCP"));

        NbtCompound unknownSchema = nbtV3("", "", "");
        unknownSchema.putInt("schema", 7);
        assertThrows(IllegalStateException.class, () -> M3WorldCommitPersistentState.fromNbt(unknownSchema));
    }

    @Test
    void callbackPlayerdataWALSnapshotPersistsItsExactVersionedTransition() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000002");
        M3WorldCommitPersistentState.PlayerInventoryTransition transition =
                new M3WorldCommitPersistentState.PlayerInventoryTransition(
                        4,
                        UUID.fromString("8d342761-a882-47e6-a0c2-16bd92a25211"),
                        9,
                        UUID.fromString("01adcfb0-97bb-49a2-8a42-03df9c4e6f11"),
                        M3PlayerInventoryCallbackReceipt.VERSION,
                        M3PlayerInventoryCallbackReceipt.CALLBACK_ID,
                        M3PlayerInventoryCallbackReceipt.DOMAIN_ID,
                        M3PlayerInventoryCallbackReceipt.SLOT,
                        "minecraft:air",
                        0,
                        "minecraft:diamond",
                        1);
        M3WorldCommitPersistentState.Snapshot snapshot =
                M3WorldCommitPersistentState.Snapshot.createWithPlayerInventoryTransition(
                        UUID.fromString("00000000-0000-0000-0000-000000000001"),
                        epoch,
                        UUID.nameUUIDFromBytes("m3-callback-idempotency".getBytes(StandardCharsets.US_ASCII)),
                        17,
                        2,
                        "minecraft:overworld",
                        -16,
                        72,
                        32,
                        "minecraft:glass",
                        519,
                        "minecraft:air",
                        0,
                        transition);

        String encoded = snapshot.encode();
        assertTrue(encoded.startsWith("RSFCP|2|"));
        assertFalse(M3WorldCommitPersistentState.fromNbt(nbtV6(encoded, "", "", "", "rust", "unknown"))
                .canRecoverMissingCheckpointAsJava(snapshot));
        assertEquals(snapshot, M3WorldCommitPersistentState.decodeSnapshot(encoded));
        assertEquals(transition, M3WorldCommitPersistentState.decodeSnapshot(encoded).playerInventoryTransition());
        M3WorldCommitPersistentState.Snapshot rustReceipt = snapshot.toRustWorldCommitReceipt();
        assertTrue(rustReceipt.encode().startsWith("RSFCP|1|"));
        assertEquals(
                rustReceipt.encode(),
                M3WorldCommitPersistentState.rustWorldCommitBaselineEncoding(snapshot));
        assertNull(rustReceipt.playerInventoryTransition());
        assertEquals(snapshot.worldId(), rustReceipt.worldId());
        assertEquals(snapshot.epoch(), rustReceipt.epoch());
        assertEquals(snapshot.idempotencyKey(), rustReceipt.idempotencyKey());
        assertEquals(snapshot.sequence(), rustReceipt.sequence());
        assertEquals(snapshot.revision(), rustReceipt.revision());
        assertEquals(snapshot.dimension(), rustReceipt.dimension());
        assertEquals(snapshot.x(), rustReceipt.x());
        assertEquals(snapshot.y(), rustReceipt.y());
        assertEquals(snapshot.z(), rustReceipt.z());
        assertEquals(snapshot.beforeBlockId(), rustReceipt.beforeBlockId());
        assertEquals(snapshot.beforeBlockStateId(), rustReceipt.beforeBlockStateId());
        assertEquals(snapshot.afterBlockId(), rustReceipt.afterBlockId());
        assertEquals(snapshot.afterBlockStateId(), rustReceipt.afterBlockStateId());
        assertEquals(rustReceipt, M3WorldCommitPersistentState.decodeSnapshot(rustReceipt.encode()));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(encoded.replace("minecraft:diamond", "minecraft:emerald")));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.Snapshot.createWithPlayerInventoryTransition(
                        UUID.fromString("00000000-0000-0000-0000-000000000001"),
                        epoch,
                        UUID.nameUUIDFromBytes("m3-invalid-callback-idempotency".getBytes(StandardCharsets.US_ASCII)),
                        18,
                        2,
                        "minecraft:overworld",
                        -16,
                        72,
                        32,
                        "minecraft:glass",
                        519,
                        "minecraft:gold_block",
                        2091,
                        transition));
    }

    @Test
    void persistentStateRejectsInvalidJournalOrderAndMalformedReceipt() {
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                4,
                19,
                "minecraft:glass",
                519,
                "minecraft:gold_block",
                2091);
        M3WorldCommitPersistentState.Snapshot repeatedRevision = linkedSnapshot(
                committed.epoch(),
                5,
                19,
                "minecraft:gold_block",
                2091,
                "minecraft:iron_block",
                4096);
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(nbtV3(
                        committed.encode(), repeatedRevision.encode(), "")));
        M3WorldCommitPersistentState.Snapshot pending = linkedSnapshot(
                committed.epoch(),
                5,
                20,
                "minecraft:gold_block",
                2091,
                "minecraft:iron_block",
                4096);
        M3WorldCommitPersistentState.Snapshot tooNewRollback = snapshot(6, 21, "minecraft:air", "minecraft:gold_block");
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(nbtV3(
                        "", pending.encode(), tooNewRollback.encode())));
        M3WorldCommitPersistentState.Snapshot sequenceAheadRollback = snapshot(
                6, 19, "minecraft:air", "minecraft:gold_block");
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(nbtV3(
                        "", pending.encode(), sequenceAheadRollback.encode())));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(nbtV3("", pending.encode(), "")));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(
                        "x".repeat(4097)));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(new NbtCompound()));
    }

    @Test
    void committedJournalCanAdvanceToAnotherPositionOnlyWithAnExactPendingBaseline() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000022");
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                epoch, 4, 19, "minecraft:glass", 519, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot moved = M3WorldCommitPersistentState.Snapshot.create(
                committed.worldId(),
                epoch,
                UUID.nameUUIDFromBytes("m3-different-marker-position"
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                5,
                20,
                "minecraft:overworld",
                100,
                72,
                32,
                "minecraft:gold_block",
                2091,
                "minecraft:air",
                0);

        assertDoesNotThrow(() -> M3WorldCommitPersistentState.requireCommittedMutationState(committed, moved));
        M3WorldCommitPersistentState.Snapshot sameTarget = M3WorldCommitPersistentState.Snapshot.create(
                committed.worldId(),
                epoch,
                UUID.nameUUIDFromBytes("m3-same-marker-position"
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                5,
                20,
                committed.dimension(),
                committed.x(),
                committed.y(),
                committed.z(),
                "minecraft:gold_block",
                2091,
                "minecraft:air",
                0);
        assertFalse(M3WorldCommitPersistentState.requiresPersistedBaseline(committed, null, sameTarget));
        assertTrue(M3WorldCommitPersistentState.requiresPersistedBaseline(committed, null, moved));
        assertTrue(M3WorldCommitPersistentState.requiresPersistedBaseline(null, null, moved));
        assertFalse(M3WorldCommitPersistentState.requiresPersistedBaseline(committed, moved, moved));
        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(
                nbtV4(committed.encode(), moved.encode(), moved.encode()));
        NbtCompound migrated = loaded.writeNbt(new NbtCompound());
        assertEquals(6, migrated.getInt("schema"));
        assertEquals(committed.encode(), migrated.getString("committed_receipt"));
        assertEquals(moved.encode(), migrated.getString("pending_receipt"));
        assertEquals(moved.encode(), migrated.getString("rollback_receipt"));

        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV4(committed.encode(), moved.encode(), "")));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV3(committed.encode(), moved.encode(), moved.encode())));
        M3WorldCommitPersistentState.Snapshot wrongTargetBaseline = M3WorldCommitPersistentState.Snapshot.create(
                moved.worldId(),
                epoch,
                moved.idempotencyKey(),
                moved.sequence(),
                moved.revision(),
                moved.dimension(),
                moved.x() + 1,
                moved.y(),
                moved.z(),
                moved.beforeBlockId(),
                moved.beforeBlockStateId(),
                moved.afterBlockId(),
                moved.afterBlockStateId());
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV4(committed.encode(), moved.encode(), wrongTargetBaseline.encode())));
    }

    @Test
    void discardingDifferentTargetPendingMutationRestoresThePriorCommittedReceipt() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000024");
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                epoch, 4, 19, "minecraft:glass", 519, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot pending = M3WorldCommitPersistentState.Snapshot.create(
                committed.worldId(),
                epoch,
                UUID.nameUUIDFromBytes("m3-discarded-target".getBytes(java.nio.charset.StandardCharsets.US_ASCII)),
                5,
                20,
                "minecraft:overworld",
                100,
                72,
                32,
                "minecraft:glass",
                519,
                "minecraft:air",
                0);

        assertEquals(
                committed,
                M3WorldCommitPersistentState.recoverySnapshot(committed, pending, false, false, true));
        assertEquals(
                pending,
                M3WorldCommitPersistentState.recoverySnapshot(committed, pending, false, true, false));
        assertNull(M3WorldCommitPersistentState.recoverySnapshot(null, pending, false, false, true));
    }

    @Test
    void candidateMustContinueTheExactCommittedStateWhenItReusesTheSameTarget() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000023");
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                epoch, 4, 19, "minecraft:glass", 519, "minecraft:gold_block", 2091);
        M3WorldCommitPersistentState.Snapshot discontinuous = linkedSnapshot(
                epoch, 5, 20, "minecraft:glass", 519, "minecraft:air", 0);

        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.requireCommittedMutationState(committed, discontinuous));
        assertTrue(M3WorldCommitPersistentState.allowsJavaOwnedSameTargetFallbackContinuity(
                committed, discontinuous, true, "java", true, true));
        assertFalse(M3WorldCommitPersistentState.allowsJavaOwnedSameTargetFallbackContinuity(
                committed, discontinuous, false, "java", true, true));
        assertFalse(M3WorldCommitPersistentState.allowsJavaOwnedSameTargetFallbackContinuity(
                committed, discontinuous, true, "rust", true, true));
        assertFalse(M3WorldCommitPersistentState.allowsJavaOwnedSameTargetFallbackContinuity(
                committed, discontinuous, true, "java", false, true));
        assertFalse(M3WorldCommitPersistentState.allowsJavaOwnedSameTargetFallbackContinuity(
                committed, discontinuous, true, "java", true, false));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV3(committed.encode(), discontinuous.encode(), "")));
    }

    @Test
    void javaOwnedFallbackJournalMayUseItsExactJavaBeforeStateAtTheSameTarget() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000025");
        M3WorldCommitPersistentState.Snapshot committed = linkedSnapshot(
                epoch, 4, 19, "minecraft:glass", 519, "minecraft:air", 0);
        M3WorldCommitPersistentState.Snapshot javaFallback = linkedSnapshot(
                epoch, 5, 20, "minecraft:gold_block", 2091, "minecraft:air", 0);

        assertDoesNotThrow(() -> M3WorldCommitPersistentState.fromNbt(nbtV6(
                committed.encode(),
                javaFallback.encode(),
                javaFallback.encode(),
                "",
                "java",
                "java")));

        M3WorldCommitPersistentState.Snapshot nonFallback = linkedSnapshot(
                epoch, 5, 20, "minecraft:glass", 519, "minecraft:air", 0);
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(nbtV6(
                        committed.encode(),
                        nonFallback.encode(),
                        nonFallback.encode(),
                        "",
                        "java",
                        "java")));
    }

    @Test
    void journalAllowsSequenceResetOnlyAcrossEpochsWhileWorldRevisionContinues() {
        UUID priorEpoch = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID restartedEpoch = UUID.fromString("00000000-0000-0000-0000-000000000003");
        M3WorldCommitPersistentState.Snapshot committed = snapshot(
                priorEpoch, 240, 40, "minecraft:iron_block", "minecraft:gold_block");
        M3WorldCommitPersistentState.Snapshot pending = linkedSnapshot(
                restartedEpoch, 1, 41, "minecraft:gold_block", 840, "minecraft:iron_block", 601);

        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(
                nbtV3(committed.encode(), pending.encode(), ""));
        NbtCompound serialized = loaded.writeNbt(new NbtCompound());
        assertEquals(committed.encode(), serialized.getString("committed_receipt"));
        assertEquals(pending.encode(), serialized.getString("pending_receipt"));

        M3WorldCommitPersistentState.Snapshot rollback = snapshot(
                priorEpoch, 240, 40, "minecraft:air", "minecraft:gold_block");
        M3WorldCommitPersistentState firstPending = M3WorldCommitPersistentState.fromNbt(
                nbtV3("", pending.encode(), rollback.encode()));
        assertEquals(rollback.encode(), firstPending.writeNbt(new NbtCompound()).getString("rollback_receipt"));
    }

    @Test
    void journalStillRejectsSequenceRegressionWithinTheSameEpoch() {
        UUID epoch = UUID.fromString("00000000-0000-0000-0000-000000000004");
        M3WorldCommitPersistentState.Snapshot committed = snapshot(
                epoch, 240, 40, "minecraft:iron_block", "minecraft:gold_block");
        M3WorldCommitPersistentState.Snapshot regressedPending = linkedSnapshot(
                epoch, 1, 41, "minecraft:gold_block", 840, "minecraft:iron_block", 601);

        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(
                        nbtV3(committed.encode(), regressedPending.encode(), "")));
    }

    @Test
    void existingCorruptParticipantFileIsRejectedInsteadOfBecomingAnEmptyState(@TempDir Path directory)
            throws Exception {
        Path participant = directory.resolve("rsfabric_m3_world_commit.dat");
        Files.writeString(participant, "truncated compressed NBT");

        assertThrows(IllegalStateException.class, () -> M3WorldCommitPersistentState.readPersistedState(participant));
    }

    @Test
    void compressedParticipantCannotExpandBeyondTheNbtReadLimit(@TempDir Path directory) throws Exception {
        Path participant = directory.resolve("rsfabric_m3_world_commit.dat");
        NbtCompound root = new NbtCompound();
        root.put("data", nbtV3("", "", ""));
        root.putByteArray("oversized", new byte[2 * 1024 * 1024]);
        NbtIo.writeCompressed(root, participant.toFile());

        assertThrows(RuntimeException.class, () -> M3WorldCommitPersistentState.readPersistedState(participant));
    }

    @Test
    void startupRecoveryForcesAnAbsentRegionOnlyWhenDiscardingWithoutAPreviousCommit(@TempDir Path directory)
            throws Exception {
        Path missingRegion = directory.resolve("r.-1.2.mca");

        assertFalse(M3WorldCommitPersistentState.forceStartupRecoveryRegion(missingRegion, false, false));
        assertFalse(Files.exists(missingRegion));
        assertThrows(
                java.io.IOException.class,
                () -> M3WorldCommitPersistentState.forceStartupRecoveryRegion(missingRegion, true, false));
        assertThrows(
                java.io.IOException.class,
                () -> M3WorldCommitPersistentState.forceStartupRecoveryRegion(missingRegion, false, true));
    }

    private static NbtCompound nbtV1(String receipt) {
        NbtCompound nbt = new NbtCompound();
        nbt.putInt("schema", 1);
        nbt.putString("receipt", receipt);
        return nbt;
    }

    @Test
    void participantStateNeverReportsDirtyToVanillaSoVanillaCannotRewriteTheWal() {
        M3WorldCommitPersistentState.Snapshot committed = snapshot(4, 19, "minecraft:glass", "minecraft:air");
        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(nbtV3(
                committed.encode(), "", ""));

        loaded.markDirty();

        assertFalse(loaded.isDirty());
    }

    @Test
    void atomicParticipantWriteReplacesTheCanonicalFileWithoutResidue(@TempDir Path directory) throws Exception {
        Path canonical = directory.resolve("rsfabric_m3_world_commit.dat");
        M3WorldCommitPersistentState.writeParticipantFileAtomically(canonical, "previous".getBytes(StandardCharsets.UTF_8));
        M3WorldCommitPersistentState.writeParticipantFileAtomically(canonical, "candidate".getBytes(StandardCharsets.UTF_8));

        assertEquals("candidate", Files.readString(canonical));
        try (var entries = Files.list(directory)) {
            assertEquals(1L, entries.count(), "no staging file may remain beside the canonical WAL");
        }
    }

    @Test
    void failedAtomicParticipantWriteKeepsThePreviousCanonicalFile(@TempDir Path directory) throws Exception {
        Path canonical = directory.resolve("rsfabric_m3_world_commit.dat");
        M3WorldCommitPersistentState.writeParticipantFileAtomically(canonical, "previous".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            Assumptions.assumeFalse(Files.isWritable(directory), "read-only directory cannot be created in this environment");

            assertThrows(IllegalStateException.class, () -> M3WorldCommitPersistentState.writeParticipantFileAtomically(
                    canonical, "candidate".getBytes(StandardCharsets.UTF_8)));

            assertEquals("previous", Files.readString(canonical), "a failed publish must not touch the WAL");
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    private static NbtCompound nbtV3(String committedReceipt, String pendingReceipt, String rollbackReceipt) {
        NbtCompound nbt = new NbtCompound();
        nbt.putInt("schema", 3);
        nbt.putString("committed_receipt", committedReceipt);
        nbt.putString("pending_receipt", pendingReceipt);
        nbt.putString("rollback_receipt", rollbackReceipt);
        return nbt;
    }

    private static NbtCompound nbtV4(String committedReceipt, String pendingReceipt, String rollbackReceipt) {
        NbtCompound nbt = nbtV3(committedReceipt, pendingReceipt, rollbackReceipt);
        nbt.putInt("schema", 4);
        return nbt;
    }

    private static NbtCompound nbtV5(
            String committedReceipt,
            String pendingReceipt,
            String rollbackReceipt,
            String worldAuthorityCheckpoint) {
        NbtCompound nbt = nbtV4(committedReceipt, pendingReceipt, rollbackReceipt);
        nbt.putInt("schema", 5);
        nbt.putString("world_authority_checkpoint", worldAuthorityCheckpoint);
        return nbt;
    }

    private static NbtCompound nbtV6(
            String committedReceipt,
            String pendingReceipt,
            String rollbackReceipt,
            String worldAuthorityCheckpoint,
            String committedAuthorityOwner,
            String pendingAuthorityOwner) {
        NbtCompound nbt = nbtV5(committedReceipt, pendingReceipt, rollbackReceipt, worldAuthorityCheckpoint);
        nbt.putInt("schema", 6);
        nbt.putString("committed_authority_owner", committedAuthorityOwner);
        nbt.putString("pending_authority_owner", pendingAuthorityOwner);
        return nbt;
    }
}
