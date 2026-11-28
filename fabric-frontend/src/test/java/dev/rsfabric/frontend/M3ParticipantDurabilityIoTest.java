package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3ParticipantDurabilityIoTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void candidateWriteForceReadbackAndPublicationRunOnTheBoundedDurabilityWorker() throws Exception {
        M3WorldCommitPersistentState.Snapshot previous = snapshot(1);
        M3WorldCommitPersistentState.Snapshot expected = snapshot(2);
        Path participantFile = writeParticipant(previous);

        M3WorldCommitPersistentState.ParticipantReadback readback = M3ParticipantDurabilityIo.submit(
                        () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                                participantFile, encodeCandidate(expected), expectedReadback(expected), null))
                .get(5, TimeUnit.SECONDS);

        assertEquals("rsfabric-m3-participant-durability", readback.workerThreadName());
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(readback, expected));
        assertEquals("", readback.worldAuthorityCheckpoint());
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(
                M3WorldCommitPersistentState.readParticipantForReceipt(participantFile), expected));
    }

    @Test
    void injectedParticipantFileForceFailurePreservesTheCanonicalWalFile() throws Exception {
        M3WorldCommitPersistentState.Snapshot previous = snapshot(1);
        M3WorldCommitPersistentState.Snapshot candidate = snapshot(2);
        Path participantFile = writeParticipant(previous);
        byte[] originalCanonical = Files.readAllBytes(participantFile);

        IOException failure = assertThrows(
                IOException.class,
                () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                        participantFile,
                        encodeCandidate(candidate),
                        expectedReadback(candidate),
                        "participant-file"));

        assertEquals("injected M3 durability force failure at participant-file", failure.getMessage());
        assertArrayEquals(originalCanonical, Files.readAllBytes(participantFile));
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(
                M3WorldCommitPersistentState.readParticipantForReceipt(participantFile), previous));
        assertNoStagedCandidates();
    }

    @Test
    void injectedParticipantDirectoryForceFailurePreservesTheCanonicalWalFile() throws Exception {
        M3WorldCommitPersistentState.Snapshot previous = snapshot(1);
        M3WorldCommitPersistentState.Snapshot candidate = snapshot(2);
        Path participantFile = writeParticipant(previous);
        byte[] originalCanonical = Files.readAllBytes(participantFile);

        IOException failure = assertThrows(
                IOException.class,
                () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                        participantFile,
                        encodeCandidate(candidate),
                        expectedReadback(candidate),
                        "participant-directory"));

        assertEquals("injected M3 durability force failure at participant-directory", failure.getMessage());
        assertArrayEquals(originalCanonical, Files.readAllBytes(participantFile));
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(
                M3WorldCommitPersistentState.readParticipantForReceipt(participantFile), previous));
        assertNoStagedCandidates();
    }

    @Test
    void injectedPublishedDirectoryForceFailureLeavesTheExactCommittedCandidateForRestartRecovery()
            throws Exception {
        M3WorldCommitPersistentState.Snapshot previous = snapshot(1);
        M3WorldCommitPersistentState.Snapshot candidate = snapshot(2);
        Path participantFile = writeParticipant(previous);

        IOException failure = assertThrows(
                IOException.class,
                () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                        participantFile,
                        encodeCandidate(candidate),
                        expectedReadback(candidate),
                        "participant-published-directory"));

        assertEquals(
                "injected M3 durability force failure at participant-published-directory", failure.getMessage());
        M3WorldCommitPersistentState.ParticipantReadback persisted =
                M3WorldCommitPersistentState.readParticipantForReceipt(participantFile);
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(persisted, candidate));
        assertEquals("", persisted.pendingReceipt());
        assertEquals("", persisted.rollbackReceipt());
        assertNoStagedCandidates();
    }

    @Test
    void javaOwnerRecoveryRetryForcesTheCanonicalPublicationAndVerifiesTheSameReceipt() throws Exception {
        M3WorldCommitPersistentState.Snapshot committed = snapshot(2);
        Path participantFile = writeParticipant(committed);
        Files.write(participantFile, encodeCandidate(committed, "rust", "unknown"));

        assertThrows(IOException.class, () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                participantFile, encodeCandidate(committed), expectedReadback(committed),
                "participant-published-directory"));

        byte[] published = Files.readAllBytes(participantFile);
        M3ParticipantDurabilityIo.forceCanonicalAndVerify(participantFile, expectedReadback(committed));
        assertArrayEquals(published, Files.readAllBytes(participantFile));
        assertThrows(IOException.class,
                () -> M3ParticipantDurabilityIo.forceCanonicalAndVerify(participantFile, expectedReadback(snapshot(1))));
        assertNoStagedCandidates();
    }

    @Test
    void changedCommittedAuthorityOwnerFailsBeforeCanonicalPublication() throws Exception {
        M3WorldCommitPersistentState.Snapshot previous = snapshot(1);
        M3WorldCommitPersistentState.Snapshot candidate = snapshot(2);
        Path participantFile = writeParticipant(previous);
        byte[] originalCanonical = Files.readAllBytes(participantFile);

        IOException failure = assertThrows(
                IOException.class,
                () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                        participantFile,
                        encodeCandidate(candidate, "rust", "unknown"),
                        expectedReadback(candidate),
                        null));

        assertTrue(failure.getMessage().contains("differs from its exact persisted state"));
        assertArrayEquals(originalCanonical, Files.readAllBytes(participantFile));
        assertTrue(M3WorldCommitPersistentState.hasExactCommittedReceipt(
                M3WorldCommitPersistentState.readParticipantForReceipt(participantFile), previous));
        assertNoStagedCandidates();
    }

    @Test
    void exactPersistedStateComparisonIncludesBothAuthorityOwners() {
        M3WorldCommitPersistentState.ParticipantReadback expected = expectedReadback(snapshot(2));
        M3WorldCommitPersistentState.ParticipantReadback changedCommittedOwner = new M3WorldCommitPersistentState
                .ParticipantReadback(
                        expected.committedReceipt(),
                        expected.pendingReceipt(),
                        expected.rollbackReceipt(),
                        expected.worldAuthorityCheckpoint(),
                        "rust",
                        expected.pendingAuthorityOwner(),
                        "test-worker");
        M3WorldCommitPersistentState.ParticipantReadback changedPendingOwner = new M3WorldCommitPersistentState
                .ParticipantReadback(
                        expected.committedReceipt(),
                        expected.pendingReceipt(),
                        expected.rollbackReceipt(),
                        expected.worldAuthorityCheckpoint(),
                        expected.committedAuthorityOwner(),
                        "java",
                        "test-worker");

        assertTrue(expected.matchesPersistedState(expected));
        assertFalse(expected.matchesPersistedState(changedCommittedOwner));
        assertFalse(expected.matchesPersistedState(changedPendingOwner));
    }

    @Test
    void participantTargetMustBeAnExactRegularFile() throws Exception {
        Path participantFile = temporaryDirectory.resolve("missing.dat");

        IOException failure = assertThrows(
                IOException.class,
                () -> M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                        participantFile,
                        encodeCandidate(snapshot(2)),
                        expectedReadback(snapshot(2)),
                        null));

        assertTrue(failure.getMessage().contains("exact regular participant file"));
    }

    @Test
    void aSecondInFlightParticipantOperationFailsClosedInsteadOfGrowingAQueue() throws Exception {
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        CompletableFuture<String> first = M3ParticipantDurabilityIo.submit(() -> {
            workerStarted.countDown();
            if (!releaseWorker.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release the M3 participant worker");
            }
            return "completed";
        });
        try {
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS));
            CompletableFuture<String> second = M3ParticipantDurabilityIo.submit(() -> "must-not-run");

            ExecutionException failure = assertThrows(
                    ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class, failure.getCause());
            assertFalse(second.isCancelled());
        } finally {
            releaseWorker.countDown();
        }

        assertEquals("completed", first.get(5, TimeUnit.SECONDS));
    }

    private Path writeParticipant(M3WorldCommitPersistentState.Snapshot committed) throws IOException {
        Path dataDirectory = Files.createDirectories(temporaryDirectory.resolve("data"));
        Path participantFile = dataDirectory.resolve("rsfabric_m3_world_commit.dat");
        byte[] encoded = encodeCandidate(committed);
        Files.write(participantFile, encoded);
        return participantFile;
    }

    private byte[] encodeCandidate(M3WorldCommitPersistentState.Snapshot committed) throws IOException {
        return encodeCandidate(committed, "java", "unknown");
    }

    private byte[] encodeCandidate(
            M3WorldCommitPersistentState.Snapshot committed, String committedOwner, String pendingOwner)
            throws IOException {
        NbtCompound data = new NbtCompound();
        data.putInt("schema", 6);
        data.putString("committed_receipt", committed.encode());
        data.putString("pending_receipt", "");
        data.putString("rollback_receipt", "");
        data.putString("world_authority_checkpoint", "");
        data.putString("committed_authority_owner", committedOwner);
        data.putString("pending_authority_owner", pendingOwner);
        NbtCompound root = new NbtCompound();
        root.put("data", data);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        NbtIo.writeCompressed(root, encoded);
        return encoded.toByteArray();
    }

    private static M3WorldCommitPersistentState.ParticipantReadback expectedReadback(
            M3WorldCommitPersistentState.Snapshot snapshot) {
        return new M3WorldCommitPersistentState.ParticipantReadback(
                snapshot.encode(), "", "", "", "java", "unknown", "");
    }

    private void assertNoStagedCandidates() throws IOException {
        try (var entries = Files.list(temporaryDirectory.resolve("data"))) {
            assertFalse(entries.anyMatch(path -> path.getFileName().toString().contains(".pending-")));
        }
    }

    private static M3WorldCommitPersistentState.Snapshot snapshot(long revision) {
        return M3WorldCommitPersistentState.Snapshot.create(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                UUID.nameUUIDFromBytes(("m3-participant-" + revision).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                revision,
                revision,
                "minecraft:overworld",
                -16,
                72,
                32,
                "minecraft:glass",
                500,
                "minecraft:air",
                0);
    }
}
