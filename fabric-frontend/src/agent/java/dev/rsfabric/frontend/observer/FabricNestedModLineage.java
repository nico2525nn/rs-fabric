package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Validates Loader's exact nested candidate relation before trusting a remapped runtime artifact. */
final class FabricNestedModLineage {
    private static final int MAX_PARENT_PATHS = 4096;
    private static final int MAX_ARCHIVE_ENTRIES = 100_000;
    private static final long MAX_PARENT_ARCHIVE_BYTES = 512L * 1024 * 1024;
    private static final long MAX_NESTED_ARTIFACT_BYTES = 256L * 1024 * 1024;
    private static final long MAX_TOTAL_PARENT_ARCHIVE_ENTRIES = 500_000;
    private static final long MAX_TOTAL_NESTED_SOURCE_BYTES = 1024L * 1024 * 1024;

    private FabricNestedModLineage() {}

    static Object requireExactParentCandidate(
            String childModId,
            String originParentModId,
            String originSubLocation,
            String candidateParentModId,
            String candidateLocalPath,
            List<?> parentCandidates,
            Class<?> trustedCandidateType) {
        if (childModId == null || childModId.isBlank()
                || originParentModId == null || originParentModId.isBlank()
                || !hasSafeNestedPath(originSubLocation)
                || !originSubLocation.equals(candidateLocalPath)
                || !originParentModId.equals(candidateParentModId)
                || parentCandidates == null || parentCandidates.size() != 1
                || trustedCandidateType == null) {
            throw new IllegalStateException("nested Mod origin does not match one exact loader parent: " + childModId);
        }
        Object parentCandidate = parentCandidates.get(0);
        if (parentCandidate == null || parentCandidate.getClass() != trustedCandidateType) {
            throw new IllegalStateException("nested Mod parent is not the authenticated loader candidate: " + childModId);
        }
        return parentCandidate;
    }

    static SourceFingerprint fingerprintNestedArtifact(
            List<Path> parentSources,
            String subLocation,
            long expectedCrc32,
            long expectedSize,
            Budget budget,
            String childModId) {
        if (parentSources == null || parentSources.isEmpty() || parentSources.size() > MAX_PARENT_PATHS
                || !hasSafeNestedPath(subLocation)
                || expectedCrc32 < 0 || expectedCrc32 > 0xffff_ffffL
                || expectedSize <= 0 || expectedSize > MAX_NESTED_ARTIFACT_BYTES
                || budget == null || expectedSize > budget.remainingSourceBytes()) {
            throw new IllegalStateException("nested Mod candidate exceeds its bounded source lineage: " + childModId);
        }
        Set<Path> uniqueSources = new HashSet<>();
        SourceFingerprint matched = null;
        int matches = 0;
        for (Path rawSource : parentSources) {
            Path parent = RuntimeClassOriginSnapshot.normalizeOrigin(rawSource);
            if (!uniqueSources.add(parent)) {
                throw new IllegalStateException("nested Mod candidate has duplicate parent source paths: " + childModId);
            }
            if (Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                Path candidate = parent.resolve(subLocation).normalize();
                if (!candidate.startsWith(parent)) {
                    throw new IllegalStateException("nested Mod path escapes its parent source: " + childModId);
                }
                if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) continue;
                Path normalizedCandidate = RuntimeClassOriginSnapshot.normalizeOrigin(candidate);
                if (!normalizedCandidate.startsWith(parent)
                        || !Files.isRegularFile(normalizedCandidate, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("nested Mod source is not a regular parent file: " + childModId);
                }
                long sourceSize;
                try {
                    sourceSize = Files.size(normalizedCandidate);
                } catch (IOException error) {
                    throw new IllegalStateException("could not inspect nested Mod directory source: " + childModId, error);
                }
                if (sourceSize != expectedSize) continue;
                try (InputStream input = Files.newInputStream(normalizedCandidate, LinkOption.NOFOLLOW_LINKS)) {
                    SourceFingerprint actual = fingerprint(input, expectedSize, budget, childModId);
                    if (actual.size() == expectedSize && actual.crc32() == expectedCrc32) {
                        matched = actual;
                        matches++;
                    }
                } catch (IOException error) {
                    throw new IllegalStateException("could not hash nested Mod directory source: " + childModId, error);
                }
            } else {
                long parentSize;
                try {
                    parentSize = Files.size(parent);
                } catch (IOException error) {
                    throw new IllegalStateException("could not inspect nested Mod parent archive: " + childModId, error);
                }
                if (parentSize <= 0 || parentSize > MAX_PARENT_ARCHIVE_BYTES) {
                    throw new IllegalStateException("nested Mod parent archive exceeded its byte budget: " + childModId);
                }
                try (ZipFile archive = new ZipFile(parent.toFile())) {
                    ZipEntry candidate = null;
                    int entriesVisited = 0;
                    int pathMatches = 0;
                    Enumeration<? extends ZipEntry> entries = archive.entries();
                    while (entries.hasMoreElements()) {
                        if (++entriesVisited > MAX_ARCHIVE_ENTRIES) {
                            throw new IllegalStateException("nested Mod parent archive exceeded its entry budget: " + childModId);
                        }
                        budget.visitArchiveEntry(childModId);
                        ZipEntry entry = entries.nextElement();
                        if (entry.getName().equals(subLocation)) {
                            candidate = entry;
                            pathMatches++;
                        }
                    }
                    if (pathMatches > 1) {
                        throw new IllegalStateException("nested Mod parent archive contains a duplicate path: " + childModId);
                    }
                    if (candidate == null || candidate.isDirectory()
                            || candidate.getSize() != expectedSize || candidate.getCrc() != expectedCrc32) {
                        continue;
                    }
                    try (InputStream input = archive.getInputStream(candidate)) {
                        matched = fingerprint(input, expectedSize, budget, childModId);
                    }
                    if (matched.size() == expectedSize && matched.crc32() == expectedCrc32) matches++;
                    else matched = null;
                } catch (IOException error) {
                    throw new IllegalStateException("could not hash nested Mod archive source: " + childModId, error);
                }
            }
            if (matches > 1) {
                throw new IllegalStateException("nested Mod candidate has multiple matching parent sources: " + childModId);
            }
        }
        if (matches != 1 || matched == null) {
            throw new IllegalStateException("nested Mod candidate has no exact parent source: " + childModId);
        }
        return matched;
    }

    static SourceFingerprint fingerprintCandidateBytes(
            ByteBuffer rawCandidateBytes,
            long expectedCrc32,
            long expectedSize,
            Budget budget,
            String childModId) {
        if (rawCandidateBytes == null || expectedCrc32 < 0 || expectedCrc32 > 0xffff_ffffL
                || expectedSize <= 0 || expectedSize > MAX_NESTED_ARTIFACT_BYTES
                || budget == null || expectedSize > budget.remainingSourceBytes()) {
            throw new IllegalStateException("nested Mod candidate exceeds its bounded source lineage: " + childModId);
        }
        ByteBuffer bytes = rawCandidateBytes.duplicate();
        if (bytes.remaining() != expectedSize) {
            throw new IllegalStateException("nested Mod bytes differ from the Loader candidate length: " + childModId);
        }
        CRC32 crc32 = new CRC32();
        MessageDigest sha256 = sha256();
        byte[] buffer = new byte[8192];
        long size = 0;
        while (bytes.hasRemaining()) {
            int count = Math.min(bytes.remaining(), buffer.length);
            bytes.get(buffer, 0, count);
            budget.consumeSourceBytes(count, childModId);
            crc32.update(buffer, 0, count);
            sha256.update(buffer, 0, count);
            size += count;
        }
        if (size != expectedSize || crc32.getValue() != expectedCrc32) {
            throw new IllegalStateException("nested Mod bytes differ from the Loader candidate fingerprint: " + childModId);
        }
        return new SourceFingerprint(crc32.getValue(), size, sha256.digest());
    }

    static SourceFingerprint verifyCandidateMaterialization(
            Path rawMaterializedInput,
            SourceFingerprint expectedSource,
            Budget budget,
            String childModId,
            boolean cleanupOnFailure) {
        try {
            if (rawMaterializedInput == null || expectedSource == null || budget == null
                    || expectedSource.size() <= 0 || expectedSource.size() > MAX_NESTED_ARTIFACT_BYTES) {
                throw new IllegalStateException(
                        "nested Mod remap input is missing or exceeds its byte budget: " + childModId);
            }
            Path materializedInput = rawMaterializedInput.toAbsolutePath().normalize();
            BasicFileAttributes before = Files.readAttributes(
                    materializedInput, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || Files.isSymbolicLink(materializedInput)
                    || before.size() != expectedSource.size()) {
                throw new IllegalStateException("nested Mod remap input is not the captured regular artifact: " + childModId);
            }
            SourceFingerprint actual;
            try (InputStream input = Files.newInputStream(materializedInput, LinkOption.NOFOLLOW_LINKS)) {
                actual = fingerprint(input, expectedSource.size(), budget, childModId);
            }
            BasicFileAttributes after = Files.readAttributes(
                    materializedInput, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || Files.isSymbolicLink(materializedInput)
                    || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !java.util.Objects.equals(before.fileKey(), after.fileKey())) {
                throw new IllegalStateException("nested Mod remap input changed while it was fingerprinted: " + childModId);
            }
            if (actual.size() != expectedSource.size() || actual.crc32() != expectedSource.crc32()
                    || !java.util.Arrays.equals(actual.sha256(), expectedSource.sha256())) {
                throw new IllegalStateException("nested Mod remap input differs from the captured source bytes: " + childModId);
            }
            return actual;
        } catch (IOException | RuntimeException | Error failure) {
            deleteMaterializationAfterFailure(rawMaterializedInput, cleanupOnFailure, failure);
            if (failure instanceof IOException error) {
                throw new IllegalStateException("could not verify the nested Mod remap input: " + childModId, error);
            }
            if (failure instanceof RuntimeException error) throw error;
            throw (Error) failure;
        }
    }

    static void deleteMaterializationAfterFailure(
            Path rawMaterializedInput, boolean cleanupOnFailure, Throwable failure) {
        if (!cleanupOnFailure || rawMaterializedInput == null || failure == null) return;
        try {
            Files.deleteIfExists(rawMaterializedInput.toAbsolutePath().normalize());
        } catch (IOException | RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private static SourceFingerprint fingerprint(
            InputStream input, long expectedSize, Budget budget, String childModId) throws IOException {
        CRC32 crc32 = new CRC32();
        MessageDigest sha256 = sha256();
        byte[] buffer = new byte[8192];
        long size = 0;
        try (input) {
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count == 0) continue;
                if (count > expectedSize - size || count > budget.remainingSourceBytes()) {
                    throw new IllegalStateException("nested Mod source exceeded its declared byte budget: " + childModId);
                }
                size += count;
                budget.consumeSourceBytes(count, childModId);
                crc32.update(buffer, 0, count);
                sha256.update(buffer, 0, count);
            }
        }
        if (size != expectedSize) {
            throw new IllegalStateException("nested Mod source changed size during SHA-256 capture: " + childModId);
        }
        return new SourceFingerprint(crc32.getValue(), size, sha256.digest());
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is unavailable", impossible);
        }
    }

    static boolean hasSafeNestedPath(String subLocation) {
        if (subLocation == null || subLocation.isBlank() || subLocation.indexOf('\\') >= 0
                || subLocation.startsWith("/")) {
            return false;
        }
        String[] segments = subLocation.split("/", -1);
        for (String segment : segments) {
            if (segment.isBlank() || segment.equals(".") || segment.equals("..")) return false;
        }
        try {
            Path path = Path.of(subLocation);
            return !path.isAbsolute() && path.getNameCount() == segments.length
                    && path.normalize().equals(path);
        } catch (RuntimeException malformedPath) {
            return false;
        }
    }

    record SourceFingerprint(long crc32, long size, byte[] sha256) {
        SourceFingerprint {
            sha256 = sha256.clone();
        }

        @Override
        public byte[] sha256() {
            return sha256.clone();
        }
    }

    static final class Budget {
        private final long maximumArchiveEntries;
        private final long maximumSourceBytes;
        private long archiveEntries;
        private long sourceBytes;

        Budget() {
            this(MAX_TOTAL_PARENT_ARCHIVE_ENTRIES, MAX_TOTAL_NESTED_SOURCE_BYTES);
        }

        Budget(long maximumArchiveEntries, long maximumSourceBytes) {
            if (maximumArchiveEntries < 0 || maximumSourceBytes < 0) {
                throw new IllegalArgumentException("nested Mod source budgets cannot be negative");
            }
            this.maximumArchiveEntries = maximumArchiveEntries;
            this.maximumSourceBytes = maximumSourceBytes;
        }

        private void visitArchiveEntry(String modId) {
            if (archiveEntries >= maximumArchiveEntries) {
                throw new IllegalStateException("nested Mod source hashing exceeded its aggregate archive-entry budget: " + modId);
            }
            archiveEntries++;
        }

        private long remainingSourceBytes() {
            return maximumSourceBytes - sourceBytes;
        }

        private void consumeSourceBytes(int bytes, String modId) {
            if (bytes > remainingSourceBytes()) {
                throw new IllegalStateException("nested Mod source hashing exceeded its aggregate byte budget: " + modId);
            }
            sourceBytes += bytes;
        }
    }
}
