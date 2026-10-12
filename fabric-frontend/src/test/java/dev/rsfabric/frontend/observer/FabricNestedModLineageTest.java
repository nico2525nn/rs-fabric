package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FabricNestedModLineageTest {
    private static final String CHILD = "nested_child";
    private static final String PARENT = "parent_mod";
    private static final String ENTRY = "META-INF/jars/child.jar";

    @TempDir
    Path temporaryDirectory;

    @Test
    void acceptsOnlyTheExactLoaderOwnedParentAndNestedLocation() {
        Candidate parent = new Candidate();
        assertSame(parent, FabricNestedModLineage.requireExactParentCandidate(
                CHILD, PARENT, ENTRY, PARENT, ENTRY, List.of(parent), Candidate.class));
    }

    @Test
    void rejectsMissingAmbiguousUnrelatedAndMismatchedParentCandidates() {
        Candidate expected = new Candidate();
        Candidate unrelated = new Candidate();
        assertThrows(IllegalStateException.class, () -> require(List.of()));
        assertThrows(IllegalStateException.class, () -> require(List.of(expected, unrelated)));
        assertThrows(IllegalStateException.class, () ->
                FabricNestedModLineage.requireExactParentCandidate(
                        CHILD, PARENT, ENTRY, "other_parent", ENTRY, List.of(expected), Candidate.class));
        assertThrows(IllegalStateException.class, () ->
                FabricNestedModLineage.requireExactParentCandidate(
                        CHILD, PARENT, ENTRY, PARENT, "META-INF/jars/unrelated.jar",
                        List.of(expected), Candidate.class));
    }

    @Test
    void rejectsUnsafeNestedLocationsAndCandidatesFromAnotherLoaderIdentity() {
        Candidate expected = new Candidate();
        assertThrows(IllegalStateException.class, () ->
                FabricNestedModLineage.requireExactParentCandidate(
                        CHILD, PARENT, "../outside.jar", PARENT, "../outside.jar",
                        List.of(expected), Candidate.class));
        assertThrows(IllegalStateException.class, () ->
                FabricNestedModLineage.requireExactParentCandidate(
                        CHILD, PARENT, ENTRY, PARENT, ENTRY, List.of(expected), OtherCandidate.class));
    }

    @Test
    void capturesSha256FromTheExactLoaderCandidateParentEntry() throws Exception {
        byte[] nestedBytes = "authenticated nested Mod artifact".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CRC32 crc32 = new CRC32();
        crc32.update(nestedBytes);
        Path parent = temporaryDirectory.resolve("parent.jar");
        try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(parent))) {
            archive.putNextEntry(new ZipEntry(ENTRY));
            archive.write(nestedBytes);
            archive.closeEntry();
        }

        FabricNestedModLineage.SourceFingerprint fingerprint =
                FabricNestedModLineage.fingerprintNestedArtifact(
                        List.of(parent), ENTRY, crc32.getValue(), nestedBytes.length,
                        new FabricNestedModLineage.Budget(), CHILD);
        assertEquals(nestedBytes.length, fingerprint.size());
        assertEquals(crc32.getValue(), fingerprint.crc32());
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(nestedBytes), fingerprint.sha256());
    }

    @Test
    void fingerprintsTheExactBytesReturnedByLoaderCandidateRead() throws Exception {
        byte[] nestedBytes = "bytes returned to Fabric's nested candidate".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CRC32 crc32 = new CRC32();
        crc32.update(nestedBytes);
        // Fabric's RewindableInputStream#getBuffer returns ByteBuffer.wrap(buffer, 0, size),
        // so setData receives the exact archive entry with position zero and an exact limit.
        ByteBuffer loaderBuffer = ByteBuffer.wrap(nestedBytes);

        FabricNestedModLineage.SourceFingerprint fingerprint = FabricNestedModLineage.fingerprintCandidateBytes(
                loaderBuffer, crc32.getValue(), nestedBytes.length,
                new FabricNestedModLineage.Budget(), CHILD);

        assertEquals(0, loaderBuffer.position(), "fingerprinting leaves Loader's buffer position unchanged");
        assertEquals(nestedBytes.length, loaderBuffer.limit());
        assertEquals(nestedBytes.length, fingerprint.size());
        assertEquals(crc32.getValue(), fingerprint.crc32());
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(nestedBytes), fingerprint.sha256());
        ByteBuffer incompleteLoaderBuffer = loaderBuffer.duplicate();
        incompleteLoaderBuffer.position(1);
        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintCandidateBytes(
                incompleteLoaderBuffer, crc32.getValue(), nestedBytes.length,
                new FabricNestedModLineage.Budget(), CHILD));
        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintCandidateBytes(
                loaderBuffer, crc32.getValue() ^ 1, nestedBytes.length,
                new FabricNestedModLineage.Budget(), CHILD));
        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintCandidateBytes(
                loaderBuffer, crc32.getValue(), nestedBytes.length,
                new FabricNestedModLineage.Budget(0, nestedBytes.length - 1), CHILD));
    }

    @Test
    void deletesRejectedRemapInputsWhenOwnedAndPreservesCleanupFailures() throws Exception {
        byte[] expectedBytes = "expected nested Mod bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] rejectedBytes = "rejected nested Mod bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        FabricNestedModLineage.SourceFingerprint expected = fingerprint(expectedBytes);

        Path rejectedTemporaryInput = temporaryDirectory.resolve("rejected-temp.jar");
        Files.write(rejectedTemporaryInput, rejectedBytes);
        IllegalStateException mismatch = assertThrows(IllegalStateException.class,
                () -> FabricNestedModLineage.verifyCandidateMaterialization(
                        rejectedTemporaryInput, expected, new FabricNestedModLineage.Budget(), CHILD, true));
        assertFalse(Files.exists(rejectedTemporaryInput), "rejected Loader temp input is removed before remap aborts");
        assertEquals(0, mismatch.getSuppressed().length);

        Path retainedNonTemporaryInput = temporaryDirectory.resolve("rejected-cache.jar");
        Files.write(retainedNonTemporaryInput, rejectedBytes);
        assertThrows(IllegalStateException.class,
                () -> FabricNestedModLineage.verifyCandidateMaterialization(
                        retainedNonTemporaryInput, expected, new FabricNestedModLineage.Budget(), CHILD, false));
        assertTrue(Files.exists(retainedNonTemporaryInput), "Loader-owned non-temporary cache entries are preserved");

        Path rejectedPersistentCache = temporaryDirectory.resolve("rejected-persistent-cache.jar");
        Files.write(rejectedPersistentCache, rejectedBytes);
        assertThrows(IllegalStateException.class,
                () -> FabricNestedModLineage.verifyCandidateMaterialization(
                        rejectedPersistentCache, expected, new FabricNestedModLineage.Budget(), CHILD, true));
        assertFalse(Files.exists(rejectedPersistentCache),
                "a tracked pre-snapshot nested candidate cache is removed so Loader can recopy it on retry");

        Path nonEmptyTemporaryDirectory = temporaryDirectory.resolve("non-empty-temp");
        Files.createDirectory(nonEmptyTemporaryDirectory);
        Files.writeString(nonEmptyTemporaryDirectory.resolve("keep.bin"), "cleanup must not hide this failure");
        IllegalStateException cleanupFailure = assertThrows(IllegalStateException.class,
                () -> FabricNestedModLineage.verifyCandidateMaterialization(
                        nonEmptyTemporaryDirectory, expected, new FabricNestedModLineage.Budget(), CHILD, true));
        assertEquals(1, cleanupFailure.getSuppressed().length,
                "a failed cleanup is retained as suppressed evidence on the verification error");
        assertTrue(Files.exists(nonEmptyTemporaryDirectory.resolve("keep.bin")));
    }

    private static FabricNestedModLineage.SourceFingerprint fingerprint(byte[] bytes) throws Exception {
        CRC32 crc32 = new CRC32();
        crc32.update(bytes);
        return new FabricNestedModLineage.SourceFingerprint(
                crc32.getValue(), bytes.length, MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    @Test
    void rejectsNestedSourceHashBoundsAndAmbiguousParentReferences() throws Exception {
        byte[] nestedBytes = "bounded nested Mod".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        CRC32 crc32 = new CRC32();
        crc32.update(nestedBytes);
        Path parent = temporaryDirectory.resolve("parent.jar");
        try (ZipOutputStream archive = new ZipOutputStream(Files.newOutputStream(parent))) {
            archive.putNextEntry(new ZipEntry(ENTRY));
            archive.write(nestedBytes);
            archive.closeEntry();
        }

        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintNestedArtifact(
                List.of(parent), ENTRY, crc32.getValue() ^ 1, nestedBytes.length,
                new FabricNestedModLineage.Budget(), CHILD));
        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintNestedArtifact(
                List.of(parent), ENTRY, crc32.getValue(), nestedBytes.length,
                new FabricNestedModLineage.Budget(10, nestedBytes.length - 1), CHILD));
        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintNestedArtifact(
                List.of(parent, parent), ENTRY, crc32.getValue(), nestedBytes.length,
                new FabricNestedModLineage.Budget(), CHILD));
        assertThrows(IllegalStateException.class, () -> FabricNestedModLineage.fingerprintNestedArtifact(
                List.of(parent), ENTRY, crc32.getValue(), nestedBytes.length,
                new FabricNestedModLineage.Budget(0, nestedBytes.length), CHILD));
    }

    private static Object require(List<?> parents) {
        return FabricNestedModLineage.requireExactParentCandidate(
                CHILD, PARENT, ENTRY, PARENT, ENTRY, parents, Candidate.class);
    }

    private static final class Candidate {}

    private static final class OtherCandidate {}
}
