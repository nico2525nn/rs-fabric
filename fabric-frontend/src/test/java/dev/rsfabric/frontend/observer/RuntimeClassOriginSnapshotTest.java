package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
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
        String oversizedInternalName = "A".repeat(65_530);
        assertNull(snapshot.uniqueClassOrigin(oversizedInternalName));
        assertNull(snapshot.classDigest(canonicalDirectory, oversizedInternalName));
        assertFalse(snapshot.matchesClassDigest(canonicalDirectory, oversizedInternalName, new byte[32]));
        assertFalse(snapshot.matchesClassDigest(canonicalDirectory, "dev/rsfabric/Frontend", new byte[33]));
        assertEquals("frontend", snapshot.modIdsForOrigin(canonicalDirectory).iterator().next());
        assertEquals(1, snapshot.originsForMod("probe").size());
    }

    @Test
    void freezesTheValidatedParentClasspathIndependentlyOfTheTargetClasspath() throws Exception {
        Path mod = temporaryDirectory.resolve("parent-policy-mod.jar");
        Path parentSource = temporaryDirectory.resolve("parent-policy-source.jar");
        writeJar(mod, "probe/Mod.class", new byte[] {1, 2, 3});
        writeJar(parentSource, "parent/Loader.class", new byte[] {4, 5, 6});
        List<Path> mutableParentClassPath = new java.util.ArrayList<>(List.of(parentSource));

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(),
                RuntimeClassPathExpansionPlan.empty(),
                mutableParentClassPath,
                limits(4, 8, 8, 32));
        mutableParentClassPath.clear();

        assertEquals(List.of(parentSource.toRealPath()), snapshot.parentClassPath());
        assertEquals(parentSource.toRealPath(), snapshot.parentOriginForLocation(parentSource.toUri().toURL()));
        assertEquals(parentSource.toRealPath(), snapshot.uniqueParentClassOrigin("parent/Loader"));
        assertTrue(snapshot.isParentRuntimeArtifact(parentSource.toRealPath()));
        assertTrue(snapshot.matchesParentClassDigest(
                parentSource.toRealPath(), "parent/Loader", sha256(new byte[] {4, 5, 6})));
        assertNull(snapshot.uniqueClassOrigin("parent/Loader"),
                "parent source identity remains separate from Knot target-loader source identity");
        assertTrue(snapshot.readyMarker().contains("parent_classpath_entries=1"));
        assertTrue(snapshot.readyMarker().contains("parent_class_entries=1"));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.parentClassPath().clear());
    }

    @Test
    void rejectsBlankAndMalformedInternalNamesAcrossAllOriginLookups() throws Exception {
        Path archive = temporaryDirectory.resolve("malformed-class-names.jar");
        byte[] classBytes = {1, 2, 3};
        List<String> invalidEntries = List.of(
                ".class",
                " .class",
                "/Absolute.class",
                "sample//DoubleSeparator.class",
                "../ParentTraversal.class",
                "sample/Trailing/.class",
                "sample/Dotted.Name.class",
                "sample/Bad;Name.class",
                "sample/Bad[Name.class");
        try (OutputStream output = Files.newOutputStream(archive);
                JarOutputStream jar = new JarOutputStream(output)) {
            addEntry(jar, "probe/Mod.class", classBytes);
            for (String invalidEntry : invalidEntries) addEntry(jar, invalidEntry, classBytes);
            addEntry(jar, "module-info.class", classBytes);
        }
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", archive)),
                getClassLoader(),
                limits(4, 16, 16, 64));
        Path origin = archive.toRealPath();
        byte[] digest = sha256(classBytes);
        assertEquals(2, snapshot.classEntryCount(), "malformed names are excluded while module descriptors remain inventoried");
        assertFalse(snapshot.matchesClassDigest(origin, "module-info", digest));

        for (String invalidEntry : invalidEntries) {
            String internalName = invalidEntry.substring(0, invalidEntry.length() - ".class".length());
            assertNull(snapshot.uniqueClassOrigin(internalName), invalidEntry);
            assertNull(snapshot.classDigest(origin, internalName), invalidEntry);
            assertFalse(snapshot.matchesClassDigest(origin, internalName, digest), invalidEntry);
        }
    }

    @Test
    void committedRuntimeOriginLookupsUseFrozenInventoryWithoutFilesystemOrPlanLock() throws Exception {
        Path mod = temporaryDirectory.resolve("probe-mod.jar");
        Path game = temporaryDirectory.resolve("minecraft-game.jar");
        byte[] gameBytes = {7, 8, 9};
        writeJar(mod, "probe/Mod.class", new byte[] {1, 2, 3});
        writeJar(game, "net/minecraft/server/Main.class", gameBytes);
        Path canonicalGame = game.toRealPath();
        RuntimeClassPathExpansionPlan plan = expansionPlanForTesting(canonicalGame);
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME, "1.20.1", game)),
                plan,
                limits(4, 8, 8, 32));

        plan.open();
        addExpectedOperationsBeforeUrl(plan, game);
        URL gameUrl = canonicalGame.toUri().toURL();
        assertTrue(plan.authorizeDynamicUrl(gameUrl));
        assertTrue(plan.completeDynamicUrl(gameUrl));
        plan.close();
        Files.delete(game);

        FutureTask<Path> lookup = new FutureTask<>(() -> snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        Thread lookupThread = new Thread(lookup, "runtime-origin-lock-free-lookup");
        lookupThread.setDaemon(true);
        synchronized (plan) {
            lookupThread.start();
            assertEquals(canonicalGame, lookup.get(2, TimeUnit.SECONDS));
        }
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                snapshot.runtimeArtifactForOrigin(canonicalGame).kind());
        assertArrayEquals(sha256(gameBytes), snapshot.classDigest(canonicalGame, "net/minecraft/server/Main"));
        assertEquals(canonicalGame, snapshot.originForLocation(gameUrl));
    }

    @Test
    void capturesMinecraftGameJarAsASeparateNonModRuntimeOrigin() throws Exception {
        Path mod = temporaryDirectory.resolve("probe-mod.jar");
        Path game = temporaryDirectory.resolve("minecraft-game.jar");
        byte[] modBytes = {3, 2, 1};
        byte[] gameBytes = {7, 8, 9, 10};
        writeJar(mod, "probe/Mod.class", modBytes);
        writeJar(game, "net/minecraft/server/Main.class", gameBytes);

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                        "1.20.1",
                        game)),
                expansionPlanFor(game),
                limits(4, 8, 8, 32));

        Path canonicalGame = game.toRealPath();
        assertEquals(1, snapshot.runtimeArtifactCount());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                snapshot.runtimeArtifactForOrigin(canonicalGame).kind());
        assertEquals("1.20.1", snapshot.runtimeArtifactForOrigin(canonicalGame).version());
        assertEquals(Set.of(), snapshot.modIdsForOrigin(canonicalGame));
        assertTrue(snapshot.originsForMod("minecraft").isEmpty());
        assertEquals(canonicalGame, snapshot.originForLocation(canonicalGame.toUri().toURL()));
        assertEquals(canonicalGame, snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertArrayEquals(sha256(gameBytes), snapshot.classDigest(canonicalGame, "net/minecraft/server/Main"));
        assertTrue(snapshot.readyMarker().contains("runtime_artifacts=1"));
    }

    @Test
    void capturesProviderRuntimeLibraryBeforeItAppearsOnTheKnotClasspath() throws Exception {
        Path mod = temporaryDirectory.resolve("probe-mod.jar");
        Path game = temporaryDirectory.resolve("minecraft-game.jar");
        Path library = temporaryDirectory.resolve("datafixerupper.jar");
        byte[] modBytes = {3, 2, 1};
        byte[] gameBytes = {7, 8, 9};
        byte[] libraryBytes = {5, 4, 3, 2};
        writeJar(mod, "probe/Mod.class", modBytes);
        writeJar(game, "net/minecraft/server/Main.class", gameBytes);
        writeJar(library, "com/mojang/serialization/DynamicOps.class", libraryBytes);

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(
                        new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                                "1.20.1",
                                game),
                        new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                                "1.20.1",
                                library)),
                expansionPlanFor(game, library),
                limits(8, 16, 16, 64));

        Path canonicalLibrary = library.toRealPath();
        assertEquals(2, snapshot.runtimeArtifactCount());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                snapshot.runtimeArtifactForOrigin(canonicalLibrary).kind());
        assertEquals(Set.of(), snapshot.modIdsForOrigin(canonicalLibrary));
        assertEquals(canonicalLibrary, snapshot.originForLocation(canonicalLibrary.toUri().toURL()));
        assertEquals(canonicalLibrary, snapshot.uniqueClassOrigin("com/mojang/serialization/DynamicOps"));
        assertArrayEquals(
                sha256(libraryBytes),
                snapshot.classDigest(canonicalLibrary, "com/mojang/serialization/DynamicOps"));
        assertTrue(snapshot.readyMarker().contains("runtime_artifacts=2"));
    }

    @Test
    void hidesPlannedRuntimeOriginUntilUrlAdditionCompletesAndAfterPlanFailure() throws Exception {
        Path mod = temporaryDirectory.resolve("probe-mod.jar");
        Path game = temporaryDirectory.resolve("minecraft-game.jar");
        Path wrong = temporaryDirectory.resolve("other-runtime.jar");
        byte[] gameBytes = {7, 8, 9};
        writeJar(mod, "probe/Mod.class", new byte[] {3, 2, 1});
        writeJar(game, "net/minecraft/server/Main.class", gameBytes);
        writeJar(wrong, "other/RuntimeType.class", new byte[] {1, 1, 1});
        Path canonicalGame = game.toRealPath();

        RuntimeClassPathExpansionPlan plan = expansionPlanForTesting(canonicalGame);
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME, "1.20.1", game)),
                plan,
                limits(4, 8, 8, 32));

        assertNull(snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertNull(snapshot.classDigest(canonicalGame, "net/minecraft/server/Main"));
        assertNull(snapshot.originForLocation(canonicalGame.toUri().toURL()));

        plan.open();
        addExpectedOperationsBeforeUrl(plan, game);
        assertNull(snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        URL gameUrl = canonicalGame.toUri().toURL();
        assertTrue(plan.authorizeDynamicUrl(gameUrl));
        assertNull(snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertTrue(plan.completeDynamicUrl(gameUrl));
        assertEquals(canonicalGame, snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertArrayEquals(sha256(gameBytes), snapshot.classDigest(canonicalGame, "net/minecraft/server/Main"));
        plan.close();

        RuntimeClassPathExpansionPlan failedPlan = expansionPlanForTesting(canonicalGame);
        RuntimeClassOriginSnapshot failedSnapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME, "1.20.1", game)),
                failedPlan,
                limits(4, 8, 8, 32));
        failedPlan.open();
        addExpectedOperationsBeforeUrl(failedPlan, game);
        assertFalse(failedPlan.authorizeDynamicUrl(wrong.toUri().toURL()));
        assertNull(failedSnapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertFalse(failedPlan.canCaptureSnapshot());
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                        getClassLoader(),
                        List.of(mod),
                        List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                                "1.20.1",
                                game)),
                        failedPlan,
                        limits(4, 8, 8, 32)));

        RuntimeClassPathExpansionPlan abortedPlan = expansionPlanForTesting(canonicalGame);
        RuntimeClassOriginSnapshot abortedSnapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME, "1.20.1", game)),
                abortedPlan,
                limits(4, 8, 8, 32));
        abortedPlan.open();
        addExpectedOperationsBeforeUrl(abortedPlan, game);
        assertTrue(abortedPlan.authorizeDynamicUrl(canonicalGame.toUri().toURL()));
        abortedPlan.abort();
        assertNull(abortedSnapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertFalse(abortedPlan.canCaptureSnapshot());

        RuntimeClassPathExpansionPlan missingUrlPlan = expansionPlanForTesting(canonicalGame);
        RuntimeClassOriginSnapshot missingUrlSnapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME, "1.20.1", game)),
                missingUrlPlan,
                limits(4, 8, 8, 32));
        missingUrlPlan.open();
        addExpectedOperationsBeforeUrl(missingUrlPlan, game);
        assertThrows(SecurityException.class, missingUrlPlan::close);
        assertNull(missingUrlSnapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertFalse(missingUrlPlan.canCaptureSnapshot());
    }

    @Test
    void refusesMinecraftGameArtifactToBeAttributedAsModOrAmbiguousWithAModClass() throws Exception {
        Path game = temporaryDirectory.resolve("minecraft-conflicting.jar");
        Path mod = temporaryDirectory.resolve("mod-conflicting.jar");
        byte[] bytes = {1, 9, 8};
        writeJar(game, "shared/RuntimeClass.class", bytes);
        writeJar(mod, "shared/RuntimeClass.class", bytes);
        RuntimeClassOriginSnapshot.RuntimeArtifactRoot gameRoot =
                new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                        "1.20.1",
                        game);

        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", game)),
                        getClassLoader(),
                        List.of(game),
                        List.of(gameRoot),
                        limits(4, 8, 8, 32)));
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                        getClassLoader(),
                        List.of(mod),
                        List.of(gameRoot),
                        expansionPlanFor(game),
                        limits(4, 8, 8, 32)));
    }

    @Test
    void rejectsRuntimeArtifactsThatAreNeitherOnNorScheduledForTheTargetClasspath() throws Exception {
        Path mod = temporaryDirectory.resolve("probe-mod.jar");
        Path game = temporaryDirectory.resolve("minecraft-game.jar");
        writeJar(mod, "probe/Mod.class", new byte[] {3, 2, 1});
        writeJar(game, "net/minecraft/server/Main.class", new byte[] {7, 8, 9});

        assertThrows(
                IllegalStateException.class,
                () -> RuntimeClassOriginSnapshot.capture(
                        List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                        getClassLoader(),
                        List.of(mod),
                        List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                                "1.20.1",
                                game)),
                        RuntimeClassPathExpansionPlan.empty(),
                        limits(4, 8, 8, 32)));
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
    void hashesModuleDescriptorsWithoutTreatingThemAsLoadableClassOrigins() throws Exception {
        Path first = temporaryDirectory.resolve("module-first.jar");
        Path second = temporaryDirectory.resolve("module-second.jar");
        byte[] firstModule = {1, 2, 3};
        byte[] secondModule = {4, 5, 6};
        byte[] firstClass = {7, 8};
        byte[] secondClass = {9, 10};
        try (OutputStream output = Files.newOutputStream(first); JarOutputStream jar = new JarOutputStream(output)) {
            addEntry(jar, "module-info.class", firstModule);
            addEntry(jar, "sample/First.class", firstClass);
        }
        try (OutputStream output = Files.newOutputStream(second); JarOutputStream jar = new JarOutputStream(output)) {
            addEntry(jar, "module-info.class", secondModule);
            addEntry(jar, "sample/Second.class", secondClass);
        }

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(
                        new RuntimeClassOriginSnapshot.ArtifactRoot("first", first),
                        new RuntimeClassOriginSnapshot.ArtifactRoot("second", second)),
                getClassLoader(),
                limits(4, 16, 16, 64));

        assertEquals(4, snapshot.classEntryCount());
        assertNull(snapshot.uniqueClassOrigin("module-info"));
        assertEquals(first.toRealPath(), snapshot.uniqueClassOrigin("sample/First"));
        assertEquals(second.toRealPath(), snapshot.uniqueClassOrigin("sample/Second"));
        assertArrayEquals(sha256(firstModule), snapshot.classDigest(first.toRealPath(), "module-info"));
        assertArrayEquals(sha256(secondModule), snapshot.classDigest(second.toRealPath(), "module-info"));
    }

    @Test
    void keepsUnclassifiedKnotClasspathDependenciesOutOfTheModOriginInventory() throws Exception {
        Path mod = temporaryDirectory.resolve("mod.jar");
        Path firstLibrary = temporaryDirectory.resolve("library-one.jar");
        Path secondLibrary = temporaryDirectory.resolve("library-two.jar");
        byte[] modBytes = {11, 12};
        byte[] libraryBytes = {21, 22, 23};
        writeJar(mod, "mods/Probe.class", modBytes);
        writeJar(firstLibrary, "shared/LibraryType.class", libraryBytes);
        writeJar(secondLibrary, "shared/LibraryType.class", libraryBytes);

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", mod)),
                getClassLoader(),
                List.of(mod, firstLibrary, secondLibrary),
                limits(8, 16, 64, 128));

        Path canonicalMod = mod.toRealPath();
        assertEquals(Set.of(canonicalMod), snapshot.origins());
        assertEquals(1, snapshot.classEntryCount());
        assertNull(snapshot.classDigest(firstLibrary.toRealPath(), "shared/LibraryType"));
        assertFalse(snapshot.matchesClassDigest(
                firstLibrary.toRealPath(), "shared/LibraryType", sha256(libraryBytes)));
        assertNull(snapshot.originForLocation(firstLibrary.toUri().toURL()));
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
    void capturedDigestDoesNotChangeWhenItsSourceFileChanges() throws Exception {
        Path directory = temporaryDirectory.resolve("changed-after-capture");
        Path classFile = directory.resolve("sample/Stable.class");
        byte[] capturedBytes = {4, 2, 4, 2};
        byte[] changedBytes = {9, 7, 9, 7};
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, capturedBytes);

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("stable", directory)),
                getClassLoader(),
                limits(4, 4, 8, 16));
        Path origin = directory.toRealPath();
        Files.write(classFile, changedBytes);

        assertArrayEquals(sha256(capturedBytes), snapshot.classDigest(origin, "sample/Stable"));
        assertArrayEquals(sha256(changedBytes), MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(classFile)));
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

    private static RuntimeClassPathExpansionPlan expansionPlanFor(Path... paths) throws Exception {
        java.util.ArrayList<RuntimeClassPathExpansionPlan.Operation> operations = new java.util.ArrayList<>();
        for (Path path : paths) {
            Path origin = path.toRealPath();
            operations.add(new RuntimeClassPathExpansionPlan.Operation(
                    origin,
                    RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                    RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                    false));
            operations.add(new RuntimeClassPathExpansionPlan.Operation(
                    origin,
                    RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                    RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                    true));
        }
        RuntimeClassPathExpansionPlan plan = new RuntimeClassPathExpansionPlan(operations);
        plan.open();
        for (Path path : paths) {
            addUrl(plan, path);
        }
        plan.close();
        return plan;
    }

    private static RuntimeClassPathExpansionPlan expansionPlanForTesting(Path path) {
        return new RuntimeClassPathExpansionPlan(List.of(
                new RuntimeClassPathExpansionPlan.Operation(
                        path,
                        RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                        RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                        false),
                new RuntimeClassPathExpansionPlan.Operation(
                        path,
                        RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                        RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                        true)));
    }

    private static void addUrl(RuntimeClassPathExpansionPlan plan, Path path) throws Exception {
        addExpectedOperationsBeforeUrl(plan, path);
        URL url = path.toRealPath().toUri().toURL();
        assertTrue(plan.authorizeDynamicUrl(url));
        assertTrue(plan.completeDynamicUrl(url));
    }

    private static void addExpectedOperationsBeforeUrl(RuntimeClassPathExpansionPlan plan, Path path) throws Exception {
        Path origin = path.toRealPath();
        plan.requireKnotAddToClassPath(origin, new String[0]);
        plan.authorizeDelegateMutation(
                origin,
                new String[0],
                RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                origin,
                null,
                RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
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
