package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class MinecraftGameProviderRuntimeArtifactsTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void capturesEveryPinnedProviderRootAndItsExactUnlockOperations() throws Exception {
        Path gameJar = file("minecraft.jar");
        Path commonGameJar = file("minecraft-common.jar");
        Path loggingJar = file("log4j-api.jar");
        Path realmsJar = file("realms.jar");
        Path libraryJar = file("datafixerupper.jar");
        ProviderFixture provider = new ProviderFixture(
                List.of(gameJar, commonGameJar), realmsJar, Set.of(loggingJar), List.of(libraryJar), gameJar);

        MinecraftGameProviderRuntimeArtifacts.Capture capture =
                MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class, provider, "1.20.1", List.of(loggingJar.toRealPath()));

        assertEquals(gameJar.toRealPath(), capture.gameJar());
        assertEquals(5, capture.runtimeRoots().size());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                root(capture, gameJar).kind());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                root(capture, commonGameJar).kind());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                root(capture, loggingJar).kind());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                root(capture, realmsJar).kind());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                root(capture, libraryJar).kind());
        assertEquals(
                List.of(gameJar.toRealPath(), commonGameJar.toRealPath(), realmsJar.toRealPath()),
                capture.runtimeRootsForSnapshot(Set.of(loggingJar.toRealPath(), libraryJar.toRealPath())).stream()
                        .map(RuntimeClassOriginSnapshot.RuntimeArtifactRoot::path)
                        .toList());

        RuntimeClassPathExpansionPlan plan = capture.expansionPlan();
        plan.open();
        appendAddPath(plan, gameJar);
        appendAddPath(plan, commonGameJar);
        org.junit.jupiter.api.Assertions.assertThrows(
                SecurityException.class,
                () -> plan.requireKnotAddToClassPath(loggingJar, new String[0]));
        appendAddPath(plan, realmsJar);
        appendAddPath(plan, libraryJar);
        plan.close();
    }

    @Test
    void capturesTheProviderParentAllowlistAndRequiresTheDelegateToMatchIt() throws Exception {
        Path gameJar = file("minecraft-parent-policy.jar");
        Path firstParentSource = file("parent-first.jar");
        Path otherParentSource = file("parent-other.jar");
        Path secondParentSource = directory("parent-second");
        ProviderFixture provider = new ProviderFixture(
                List.of(gameJar), null, Set.of(), List.of(), gameJar,
                List.of(secondParentSource, firstParentSource));

        MinecraftGameProviderRuntimeArtifacts.Capture capture =
                MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class, provider, "1.20.1", List.of(gameJar.toRealPath()));

        assertEquals(
                List.of(firstParentSource.toRealPath(), secondParentSource.toRealPath()),
                capture.validParentClassPath());
        MinecraftGameProviderRuntimeArtifacts.requireParentClassPathMatch(
                capture.validParentClassPath(), List.of(secondParentSource.toRealPath(), firstParentSource.toRealPath()));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> MinecraftGameProviderRuntimeArtifacts.requireParentClassPathMatch(
                        capture.validParentClassPath(), List.of(firstParentSource.toRealPath())));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> MinecraftGameProviderRuntimeArtifacts.requireParentClassPathMatch(
                        List.of(firstParentSource.toRealPath(), secondParentSource.toRealPath()),
                        List.of(firstParentSource.toRealPath(), otherParentSource.toRealPath())));
        org.junit.jupiter.api.Assertions.assertThrows(
                UnsupportedOperationException.class,
                () -> capture.validParentClassPath().add(gameJar));
    }

    @Test
    void rejectsProviderRootsThatOverlapOrDoNotContainTheSelectedGameJar() throws Exception {
        Path first = file("first.jar");
        Path second = file("second.jar");
        ProviderFixture repeated = new ProviderFixture(
                List.of(first), second, Set.of(), List.of(second), first);
        ProviderFixture missingGame = new ProviderFixture(
                List.of(first), null, Set.of(), List.of(), second);

        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class, repeated, "1.20.1", List.of()));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class, missingGame, "1.20.1", List.of()));

        ProviderFixture standaloneLoggingJar =
                new ProviderFixture(List.of(first), null, Set.of(second), List.of(), first);
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class, standaloneLoggingJar, "1.20.1", List.of()));
        MinecraftGameProviderRuntimeArtifacts.Capture capture =
                MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class,
                        standaloneLoggingJar,
                        "1.20.1",
                        List.of(second));
        org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class,
                () -> capture.runtimeRootsForSnapshot(Set.of(first.toRealPath())));
    }

    @Test
    void capturesLoggingGameJarAsDirectAllowedPrefixesMutationWithoutAddingItsCodeSource() throws Exception {
        Path gameJar = file("minecraft.jar");
        Path loggingGameJar = file("minecraft-logging.jar");
        ProviderFixture provider = new ProviderFixture(
                List.of(gameJar, loggingGameJar), null, Set.of(loggingGameJar), List.of(), gameJar);

        MinecraftGameProviderRuntimeArtifacts.Capture capture =
                MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class, provider, "1.20.1", List.of(loggingGameJar.toRealPath()));

        assertEquals(2, capture.runtimeRoots().size());
        assertEquals(
                RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME,
                root(capture, loggingGameJar).kind());

        RuntimeClassPathExpansionPlan plan = capture.expansionPlan();
        plan.open();
        appendAddPath(plan, gameJar);
        org.junit.jupiter.api.Assertions.assertThrows(
                SecurityException.class,
                () -> plan.requireKnotAddToClassPath(loggingGameJar, new String[0]));
        plan.authorizeDelegateMutation(
                loggingGameJar.toRealPath(), new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.DIRECT_PROVIDER_PREFIX);
        plan.close();
    }

    @Test
    void composesUnfilteredProviderRootsWithTheActualTargetClasspathAndExpansionPlan() throws Exception {
        Path modOrigin = directory("mod-origin");
        Path gameJar = directory("minecraft-game");
        Path loggingJar = directory("log4j-api");
        writeClass(modOrigin, "probe/Mod.class", new byte[] {1, 2, 3});
        writeClass(gameJar, "net/minecraft/server/Main.class", new byte[] {4, 5, 6});
        writeClass(loggingJar, "org/apache/logging/log4j/Logger.class", new byte[] {7, 8, 9});

        ProviderFixture provider = new ProviderFixture(List.of(gameJar), null, Set.of(loggingJar), List.of(), gameJar);
        MinecraftGameProviderRuntimeArtifacts.Capture providerCapture =
                MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class,
                        provider,
                        "1.20.1",
                        List.of(modOrigin.toRealPath(), loggingJar.toRealPath()));
        List<RuntimeClassOriginSnapshot.RuntimeArtifactRoot> providerRoots =
                providerCapture.runtimeRootsForSnapshot(Set.of(modOrigin.toRealPath()));

        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("probe", modOrigin)),
                getClass().getClassLoader(),
                List.of(modOrigin, loggingJar),
                providerRoots,
                providerCapture.expansionPlan(),
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);

        assertNull(snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
        assertNull(snapshot.classDigest(gameJar.toRealPath(), "net/minecraft/server/Main"));
        assertEquals(loggingJar.toRealPath(), snapshot.uniqueClassOrigin("org/apache/logging/log4j/Logger"));
        assertTrue(snapshot.modIdsForOrigin(loggingJar.toRealPath()).isEmpty());
        assertTrue(providerCapture.expansionPlan().willAddUrl(gameJar));
        assertFalse(providerCapture.expansionPlan().willAddUrl(loggingJar));

        RuntimeClassPathExpansionPlan plan = providerCapture.expansionPlan();
        plan.open();
        appendAddPath(plan, gameJar);
        plan.close();
        assertEquals(gameJar.toRealPath(), snapshot.uniqueClassOrigin("net/minecraft/server/Main"));
    }

    @Test
    void capturesKnotAddToClassPathDeduplicationForExistingGameRealmsAndLibraryOrigins() throws Exception {
        Path newGameJar = file("minecraft-new.jar");
        Path existingGameJar = file("minecraft-existing.jar");
        Path existingRealmsJar = file("realms-existing.jar");
        Path existingLibraryJar = file("library-existing.jar");
        ProviderFixture provider = new ProviderFixture(
                List.of(newGameJar, existingGameJar), existingRealmsJar, Set.of(),
                List.of(existingLibraryJar), newGameJar);

        MinecraftGameProviderRuntimeArtifacts.Capture capture =
                MinecraftGameProviderRuntimeArtifacts.capture(
                        ProviderFixture.class,
                        provider,
                        "1.20.1",
                        List.of(existingGameJar, existingRealmsJar, existingLibraryJar));

        RuntimeClassPathExpansionPlan plan = capture.expansionPlan();
        plan.open();
        appendAddPath(plan, newGameJar);
        appendExistingPath(plan, existingGameJar);
        appendExistingPath(plan, existingRealmsJar);
        appendExistingPath(plan, existingLibraryJar);
        plan.close();
    }

    private Path file(String name) throws Exception {
        return Files.write(temporaryDirectory.resolve(name), new byte[] {1, 2, 3});
    }

    private Path directory(String name) throws Exception {
        return Files.createDirectories(temporaryDirectory.resolve(name));
    }

    private static void writeClass(Path root, String internalName, byte[] bytes) throws Exception {
        Path classFile = root.resolve(internalName);
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, bytes);
    }

    private static RuntimeClassOriginSnapshot.RuntimeArtifactRoot root(
            MinecraftGameProviderRuntimeArtifacts.Capture capture, Path path) throws Exception {
        Path canonical = path.toRealPath();
        return capture.runtimeRoots().stream()
                .filter(candidate -> candidate.path().equals(canonical))
                .findFirst()
                .orElseThrow();
    }

    private static void appendAddPath(RuntimeClassPathExpansionPlan plan, Path path) throws Exception {
        plan.requireKnotAddToClassPath(path, new String[0]);
        plan.authorizeDelegateMutation(
                path, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                path, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        java.net.URL url = path.toRealPath().toUri().toURL();
        org.junit.jupiter.api.Assertions.assertTrue(plan.authorizeDynamicUrl(url));
        org.junit.jupiter.api.Assertions.assertTrue(plan.completeDynamicUrl(url));
    }

    private static void appendExistingPath(RuntimeClassPathExpansionPlan plan, Path path) throws Exception {
        plan.requireKnotAddToClassPath(path, new String[0]);
        plan.authorizeDelegateMutation(
                path, new String[0], RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
        plan.authorizeDelegateMutation(
                path, null, RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH);
    }

    private static final class ProviderFixture {
        private final List<Path> gameJars;
        private final Path realmsJar;
        private final Set<Path> logJars;
        private final List<Path> miscGameLibraries;
        private final Path selectedGameJar;
        private final Collection<Path> validParentClassPath;

        private ProviderFixture(
                List<Path> gameJars, Path realmsJar, Set<Path> logJars,
                List<Path> miscGameLibraries, Path selectedGameJar) {
            this(gameJars, realmsJar, logJars, miscGameLibraries, selectedGameJar, List.of());
        }

        private ProviderFixture(
                List<Path> gameJars, Path realmsJar, Set<Path> logJars,
                List<Path> miscGameLibraries, Path selectedGameJar, Collection<Path> validParentClassPath) {
            this.gameJars = gameJars;
            this.realmsJar = realmsJar;
            this.logJars = logJars;
            this.miscGameLibraries = miscGameLibraries;
            this.selectedGameJar = selectedGameJar;
            this.validParentClassPath = validParentClassPath;
        }

        public Path getGameJar() {
            return selectedGameJar;
        }
    }
}
