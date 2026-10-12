package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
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
