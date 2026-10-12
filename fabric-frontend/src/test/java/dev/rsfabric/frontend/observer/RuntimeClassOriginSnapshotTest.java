package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.jar.Attributes;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeClassOriginSnapshotTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void capturesDirectoryAndArchiveDigestsAndPreservesTargetLoaderIdentity() throws Exception {
        Path directory = temporaryDirectory.resolve("frontend-classes");
        Path directoryClass = directory.resolve("dev/rsfabric/Frontend.class");
        Files.createDirectories(directoryClass.getParent());
        byte[] directoryBytes = {1, 2, 3, 4};
        Files.write(directoryClass, directoryBytes);

        Path archive = temporaryDirectory.resolve("probe.jar");
        byte[] archiveBytes = {5, 6, 7};
        writeJar(archive, "dev/rsfabric/Probe.class", archiveBytes);
        ClassLoader targetLoader = new ClassLoader() {};
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(
                        new RuntimeClassOriginSnapshot.ArtifactRoot("frontend", directory),
                        new RuntimeClassOriginSnapshot.ArtifactRoot("probe", archive)),
                targetLoader,
                limits(8, 8, 16, 32));

        Path canonicalDirectory = directory.toRealPath();
        Path canonicalArchive = archive.toRealPath();
        assertSameIdentity(targetLoader, snapshot.targetClassLoader());
        assertEquals(2, snapshot.modIds().size());
        assertEquals(2, snapshot.origins().size());
        assertEquals(List.of(canonicalDirectory, canonicalArchive), snapshot.targetClassPath());
        assertEquals(2, snapshot.classEntryCount());
        assertEquals(directoryBytes.length + archiveBytes.length, snapshot.classByteCount());
        assertArrayEquals(sha256(directoryBytes), snapshot.classDigest(canonicalDirectory, "dev/rsfabric/Frontend"));
        assertArrayEquals(sha256(archiveBytes), snapshot.classDigest(canonicalArchive, "dev/rsfabric/Probe"));
        assertEquals("frontend", snapshot.modIdsForOrigin(canonicalDirectory).iterator().next());
        assertEquals(1, snapshot.originsForMod("probe").size());
    }

    @Test
    void rejectsOnePhysicalArtifactBeingAttributedToDifferentMods() throws Exception {
        Path archive = temporaryDirectory.resolve("shared.jar");
        byte[] bytes = {9, 8, 7, 6};
        writeJar(archive, "example/Shared.class", bytes);
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(
                                new RuntimeClassOriginSnapshot.ArtifactRoot("parent", archive),
                                new RuntimeClassOriginSnapshot.ArtifactRoot("nested", archive)),
                        ClassLoader.getPlatformClassLoader(),
                        limits(4, 4, 8, 16)));
    }

    @Test
    void enforcesPerClassAggregateAndEntryCountBudgets() throws Exception {
        Path first = temporaryDirectory.resolve("first");
        Path second = temporaryDirectory.resolve("second");
        writeDirectoryClass(first, "sample/First.class", new byte[] {1, 2, 3});
        writeDirectoryClass(second, "sample/Second.class", new byte[] {4, 5, 6});
        List<RuntimeClassOriginSnapshot.ArtifactRoot> roots = List.of(
                new RuntimeClassOriginSnapshot.ArtifactRoot("first", first),
                new RuntimeClassOriginSnapshot.ArtifactRoot("second", second));

        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(roots, getClassLoader(), limits(4, 8, 2, 32)));
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(roots, getClassLoader(), limits(4, 8, 8, 5)));
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(roots, getClassLoader(), limits(4, 1, 8, 32)));
    }

    @Test
    void rejectsAmbiguousClassNamesAcrossDistinctRuntimeOrigins() throws Exception {
        Path first = temporaryDirectory.resolve("ambiguous-first");
        Path second = temporaryDirectory.resolve("ambiguous-second");
        writeDirectoryClass(first, "sample/Duplicate.class", new byte[] {1, 2});
        writeDirectoryClass(second, "sample/Duplicate.class", new byte[] {1, 2});

        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(
                                new RuntimeClassOriginSnapshot.ArtifactRoot("first", first),
                                new RuntimeClassOriginSnapshot.ArtifactRoot("second", second)),
                        getClassLoader(),
                        limits(4, 8, 8, 32)));
    }

    @Test
    void boundsNonClassDirectoryAndArchiveEntriesAndArchiveBytes() throws Exception {
        Path directory = temporaryDirectory.resolve("resource-heavy");
        Files.createDirectories(directory);
        for (int index = 0; index < 12; index++) {
            Files.writeString(directory.resolve("resource-" + index + ".txt"), "resource");
        }
        writeDirectoryClass(directory, "sample/Bounded.class", new byte[] {1});
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("directory", directory)),
                        getClassLoader(),
                        new RuntimeClassOriginSnapshot.Limits(4, 8, 4, 8, 64, 1024)));

        Path archive = temporaryDirectory.resolve("resource-heavy.jar");
        try (OutputStream output = Files.newOutputStream(archive); JarOutputStream jar = new JarOutputStream(output)) {
            for (int index = 0; index < 12; index++) {
                addEntry(jar, "resource-" + index + ".txt", new byte[] {1});
            }
            addEntry(jar, "sample/Bounded.class", new byte[] {2});
        }
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("archive", archive)),
                        getClassLoader(),
                        new RuntimeClassOriginSnapshot.Limits(4, 8, 4, 8, 64, 1024)));
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("archive", archive)),
                        getClassLoader(),
                        new RuntimeClassOriginSnapshot.Limits(4, 64, 8, 8, 64, 8)));
    }

    @Test
    void boundsIndividualAndAggregateClassEntryNameBytesBeforeRetainingNames() throws Exception {
        Path longNameArchive = temporaryDirectory.resolve("long-class-name.jar");
        writeJar(longNameArchive, "a/" + "x".repeat(32) + ".class", new byte[] {1});
        RuntimeClassOriginSnapshot.Limits shortNameLimit = new RuntimeClassOriginSnapshot.Limits(
                4, 64, 8, 32, 64, 1024, 12, 64);
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("long-name", longNameArchive)),
                        getClassLoader(), shortNameLimit));

        Path aggregateArchive = temporaryDirectory.resolve("aggregate-class-names.jar");
        try (OutputStream output = Files.newOutputStream(aggregateArchive);
                JarOutputStream jar = new JarOutputStream(output)) {
            addEntry(jar, "a/One.class", new byte[] {1});
            addEntry(jar, "a/Two.class", new byte[] {2});
        }
        RuntimeClassOriginSnapshot.Limits aggregateNameLimit = new RuntimeClassOriginSnapshot.Limits(
                4, 64, 8, 32, 64, 1024, 12, 20);
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("aggregate-names", aggregateArchive)),
                        getClassLoader(), aggregateNameLimit));
    }

    @Test
    void choosesTheActiveMultiReleaseClassBytes() throws Exception {
        Path archive = temporaryDirectory.resolve("multi-release.jar");
        byte[] baseBytes = {1};
        byte[] versionedBytes = {17, 17};
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Multi-Release", "true");
        try (OutputStream output = Files.newOutputStream(archive);
                JarOutputStream jar = new JarOutputStream(output, manifest)) {
            addEntry(jar, "sample/Versioned.class", baseBytes);
            addEntry(jar, "META-INF/versions/17/sample/Versioned.class", versionedBytes);
        }
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("multi", archive)),
                getClassLoader(),
                limits(4, 4, 8, 16));

        assertArrayEquals(
                sha256(versionedBytes),
                snapshot.classDigest(archive.toRealPath(), "sample/Versioned"));
        assertEquals(versionedBytes.length, snapshot.classByteCount());
    }

    @Test
    void snapshotAndDigestAccessorsAreImmutable() throws Exception {
        Path directory = temporaryDirectory.resolve("immutable");
        byte[] bytes = {3, 1, 4};
        writeDirectoryClass(directory, "sample/Immutable.class", bytes);
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("immutable", directory)),
                getClassLoader(),
                limits(4, 4, 8, 16));
        Path origin = directory.toRealPath();
        byte[] firstRead = snapshot.classDigest(origin, "sample/Immutable");
        firstRead[0] = 0;
        byte[] secondRead = snapshot.classDigest(origin, "sample/Immutable");

        assertNotSame(firstRead, secondRead);
        assertArrayEquals(sha256(bytes), secondRead);
        assertThrows(UnsupportedOperationException.class, () -> snapshot.modIds().add("forged"));
        assertTrue(snapshot.origins().contains(origin));
    }

    @Test
    void rejectsEmptyOrIncompleteOrigins() {
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(), getClassLoader(), limits(2, 2, 4, 8)));
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("missing", null)),
                        getClassLoader(),
                        limits(2, 2, 4, 8)));
    }

    @Test
    void rejectsModArtifactsThatAreNotPresentInTheExactTargetClassPath() throws Exception {
        Path modOrigin = temporaryDirectory.resolve("mod-origin");
        Path unrelatedClassPath = temporaryDirectory.resolve("unrelated-classpath");
        writeDirectoryClass(modOrigin, "sample/ModType.class", new byte[] {1});
        writeDirectoryClass(unrelatedClassPath, "sample/OtherType.class", new byte[] {2});

        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mod", modOrigin)),
                        getClassLoader(),
                        List.of(unrelatedClassPath),
                        limits(4, 4, 8, 16)));
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mod", modOrigin)),
                        getClassLoader(),
                        List.of(modOrigin, modOrigin),
                        limits(4, 4, 8, 16)));
    }

    @Test
    void rejectsOversizedRootAndClasspathInventoriesBeforeResolvingTheirPaths() throws IOException {
        RuntimeClassOriginSnapshot.Limits boundedInventories = new RuntimeClassOriginSnapshot.Limits(
                4, 64, 8, 32, 64, 1024, 65_535, 64L * 1024 * 1024, 2, 2);
        Path unresolved = temporaryDirectory.resolve("not-created");
        IllegalStateException associationsExceeded = assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(
                                new RuntimeClassOriginSnapshot.ArtifactRoot("same", unresolved),
                                new RuntimeClassOriginSnapshot.ArtifactRoot("same", unresolved),
                                new RuntimeClassOriginSnapshot.ArtifactRoot("same", unresolved)),
                        getClassLoader(),
                        boundedInventories));
        assertTrue(associationsExceeded.getMessage().contains("association capacity"));

        IllegalStateException classPathExceeded = assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("same", unresolved)),
                        getClassLoader(),
                        List.of(unresolved, unresolved.resolveSibling("second"), unresolved.resolveSibling("third")),
                        boundedInventories));
        assertTrue(classPathExceeded.getMessage().contains("class path exceeded its bounded entry capacity"));

        RuntimeClassOriginSnapshot.Limits boundedClassPath = new RuntimeClassOriginSnapshot.Limits(
                4, 64, 8, 32, 64, 1024, 65_535, 64L * 1024 * 1024, 4, 2);
        Path first = temporaryDirectory.resolve("first-root");
        Path second = temporaryDirectory.resolve("second-root");
        Path third = temporaryDirectory.resolve("third-root");
        Files.createDirectories(first);
        Files.createDirectories(second);
        Files.createDirectories(third);
        IllegalStateException testHelperClassPathExceeded = assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(
                                new RuntimeClassOriginSnapshot.ArtifactRoot("first", first),
                                new RuntimeClassOriginSnapshot.ArtifactRoot("second", second),
                                new RuntimeClassOriginSnapshot.ArtifactRoot("third", third)),
                        getClassLoader(),
                        boundedClassPath));
        assertTrue(testHelperClassPathExceeded.getMessage().contains("class path exceeded its bounded entry capacity"));
    }

    @Test
    void rejectsArchiveInternalRootsInsteadOfHashingTheWholeArchive() throws Exception {
        Path archive = temporaryDirectory.resolve("archive-with-root.jar");
        writeJar(archive, "nested/sample/Type.class", new byte[] {1, 2, 3});

        try (var archiveFileSystem = FileSystems.newFileSystem(archive, java.util.Map.of())) {
            assertEquals(
                    archive.toRealPath(),
                    RuntimeClassOriginSnapshot.normalizeOrigin(archiveFileSystem.getPath("/")));
            IllegalStateException rejectedInternalRoot = assertThrows(
                    IllegalStateException.class,
                    () -> RuntimeClassOriginSnapshot.normalizeOrigin(archiveFileSystem.getPath("/nested")));
            assertTrue(rejectedInternalRoot.getMessage().contains("archive-internal class origin"));
        }
    }

    @Test
    void ignoresUnrelatedMetadataLinksButRejectsLinkedClassPaths() throws Exception {
        Path directory = temporaryDirectory.resolve("linked");
        Files.createDirectories(directory);
        Path externalMetadata = temporaryDirectory.resolve("license-text");
        Files.writeString(externalMetadata, "license");
        Files.createSymbolicLink(directory.resolve("LICENSE"), externalMetadata);
        writeDirectoryClass(directory, "sample/Regular.class", new byte[] {7});
        RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("linked", directory)),
                getClassLoader(),
                limits(4, 4, 8, 16));

        Path linkedClassOrigin = temporaryDirectory.resolve("linked-class");
        Files.createDirectories(linkedClassOrigin.resolve("sample"));
        Path externalClass = temporaryDirectory.resolve("External.class");
        Files.write(externalClass, new byte[] {8});
        Files.createSymbolicLink(linkedClassOrigin.resolve("sample/External.class"), externalClass);
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.captureForTesting(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("linked", linkedClassOrigin)),
                        getClassLoader(),
                        limits(4, 4, 8, 16)));
    }

    private void writeDirectoryClass(Path root, String entryName, byte[] bytes) throws IOException {
        Path classFile = root.resolve(entryName);
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, bytes);
    }

    private static void writeJar(Path archive, String entryName, byte[] bytes) throws IOException {
        try (OutputStream output = Files.newOutputStream(archive); JarOutputStream jar = new JarOutputStream(output)) {
            addEntry(jar, entryName, bytes);
        }
    }

    private static void addEntry(JarOutputStream jar, String entryName, byte[] bytes) throws IOException {
        jar.putNextEntry(new JarEntry(entryName));
        jar.write(bytes);
        jar.closeEntry();
    }

    private static RuntimeClassOriginSnapshot.Limits limits(
            int maximumOrigins, int maximumEntries, long maximumClassBytes, long maximumTotalBytes) {
        return new RuntimeClassOriginSnapshot.Limits(
                maximumOrigins,
                Math.max(64, maximumEntries * 8),
                maximumEntries,
                maximumClassBytes,
                maximumTotalBytes,
                256L * 1024 * 1024);
    }

    private static byte[] sha256(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static ClassLoader getClassLoader() {
        return RuntimeClassOriginSnapshotTest.class.getClassLoader();
    }

    private static void assertSameIdentity(Object expected, Object actual) {
        assertTrue(expected == actual);
    }
}
