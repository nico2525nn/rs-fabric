package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeClassOriginIndexTest {
    private static final String CLASS_NAME = "dev/rsfabric/test/PackagedRuntimeClass";
    private static final AtomicInteger ARCHIVE_SEQUENCE = new AtomicInteger();

    @TempDir
    Path temporaryDirectory;

    @Test
    void runtimeMixinAllowlistAcceptsOnlyPinnedFabricModules() {
        assertTrue(RuntimeClassOriginIndex.isPinnedRuntimeModId("fabric-lifecycle-events-v1"));
        assertTrue(RuntimeClassOriginIndex.isPinnedRuntimeModId("rs_fabric_frontend_probe"));
        assertTrue(RuntimeClassOriginIndex.isPinnedRuntimeModId("rs_fabric_phase8_probe"));
        assertFalse(RuntimeClassOriginIndex.isPinnedRuntimeModId("fabric-untrusted-module"));
        assertFalse(RuntimeClassOriginIndex.isPinnedRuntimeModId("fabric-malicious"));
    }

    @Test
    void dynamicallyAppendedFabricAndBootstrapLoggerArchivesMustMatchTheirExactPins() throws Exception {
        ClassLoader loader = RuntimeClassOriginIndexTest.class.getClassLoader();
        Class<?> knotServer = Class.forName(
                "net.fabricmc.loader.impl.launch.knot.KnotServer", false, loader);
        Path loaderArchive = Path.of(knotServer.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI())
                .toRealPath();
        Class<?> log4jApi = Class.forName("org.apache.logging.log4j.util.ServiceLoaderUtil", false, loader);
        Path log4jApiArchive = Path.of(log4jApi.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI())
                .toRealPath();
        Class<?> log4jCore = Class.forName("org.apache.logging.log4j.core.util.WatchManager", false, loader);
        Path log4jCoreArchive = Path.of(log4jCore.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI())
                .toRealPath();
        Class<?> mojangLogQueues = Class.forName("com.mojang.logging.LogQueues", false, loader);
        Path mojangLoggingArchive = Path.of(mojangLogQueues.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI())
                .toRealPath();

        assertTrue(RuntimeClassOriginIndex.isPinnedFabricLoaderArchive(loaderArchive));
        assertFalse(RuntimeClassOriginIndex.isPinnedFabricLoaderArchive(log4jApiArchive));
        assertTrue(RuntimeClassOriginIndex.isPinnedBootstrapLoggerArtifact(log4jApiArchive));
        assertTrue(RuntimeClassOriginIndex.isPinnedBootstrapLoggerArtifact(log4jCoreArchive));
        assertTrue(RuntimeClassOriginIndex.isPinnedBootstrapLoggerArtifact(mojangLoggingArchive));
        assertFalse(RuntimeClassOriginIndex.isPinnedBootstrapLoggerArtifact(loaderArchive));
        Path counterfeit = temporaryDirectory.resolve(log4jApiArchive.getFileName());
        Files.copy(loaderArchive, counterfeit);
        assertFalse(RuntimeClassOriginIndex.isPinnedBootstrapLoggerArtifact(counterfeit));
    }

    @Test
    void earlyLog4jSeedIsImmutableAndUsesExactClassIdentities() throws ClassNotFoundException {
        ClassLoader loader = RuntimeClassOriginIndexTest.class.getClassLoader();
        Class<?> caller = Class.forName("org.apache.logging.log4j.util.ServiceLoaderUtil", false, loader);
        Class<?> formatter = Class.forName(
                "org.apache.logging.log4j.message.ParameterizedNoReferenceMessageFactory", false, loader);
        assertFalse(
                RuntimeClassOriginIndex.forTesting(1).isTrustedDirectLambdaMetafactoryPair(caller, caller),
                "the generic same-artifact rule must not authorize ServiceLoaderUtil's caller-supplied Lookup path");
        Class<?> environment = Class.forName(
                "org.apache.logging.log4j.util.PropertiesUtil$Environment", false, loader);
        Class<?> parameterFormatter = Class.forName(
                "org.apache.logging.log4j.message.ParameterFormatter", false, loader);
        RuntimeClassOriginIndex genericOriginIndex = RuntimeClassOriginIndex.forTesting(1);
        assertFalse(genericOriginIndex.isTrustedDirectLambdaMetafactoryPair(environment, environment));
        assertFalse(genericOriginIndex.isTrustedDirectLambdaMetafactoryPair(
                parameterFormatter, parameterFormatter));
        assertFalse(genericOriginIndex.isTrustedDirectLambdaMetafactoryPair(caller, parameterFormatter));
        Class<?> provider = Class.forName("org.apache.logging.log4j.util.ProviderUtil", false, loader);
        Class<?> strings = Class.forName("org.apache.logging.log4j.util.Strings", false, loader);
        Class<?> threadContext = Class.forName(
                "org.apache.logging.log4j.core.impl.ThreadContextDataInjector", false, loader);
        Class<?> watchManager = Class.forName("org.apache.logging.log4j.core.util.WatchManager", false, loader);
        Class<?> logQueues = Class.forName("com.mojang.logging.LogQueues", false, loader);
        Class<?> shutdownCancellable = Class.forName(
                "org.apache.logging.log4j.core.util.DefaultShutdownCallbackRegistry$RegisteredCancellable",
                false,
                loader);
        RuntimeClassOriginIndex seedOriginIndex = RuntimeClassOriginIndex.forTesting(1);
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed =
                new RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed(
                        caller,
                        31,
                        formatter,
                        31,
                        parameterFormatter,
                        31,
                        shutdownCancellable,
                        44,
                        List.of(
                                new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(environment, 31),
                                new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(provider, 31),
                                new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(strings, 31),
                                new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(threadContext, 44),
                                new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(watchManager, 44),
                                new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(logQueues, 55)),
                        caller.getModule(),
                        seedOriginIndex);
        assertSame(seedOriginIndex, seed.originIndex());

        assertTrue(seed.permitsLookup(environment));
        assertFalse(seed.permitsLookup(parameterFormatter));
        assertTrue(seed.permitsLookup(provider));
        assertTrue(seed.permitsLookup(strings));
        assertTrue(seed.permitsLookup(threadContext));
        assertTrue(seed.permitsLookup(watchManager));
        assertTrue(seed.permitsLookup(logQueues));
        assertEquals(Set.of(31L, 44L, 55L), seed.pinnedBootstrapArtifactIds());
        assertFalse(seed.permitsLookup(String.class));
        assertTrue(seed.permitsLambdaMetafactory(caller, environment));
        assertFalse(seed.permitsLambdaMetafactory(caller, parameterFormatter));
        assertFalse(seed.permitsLambdaMetafactory(null, environment));
        assertFalse(seed.permitsLambdaMetafactory(provider, environment));
        assertTrue(seed.permitsSeededLookupSelfPair(strings, strings));
        assertTrue(seed.permitsSeededLookupSelfPair(environment, environment));
        assertFalse(seed.permitsSeededLookupSelfPair(caller, caller));
        assertFalse(seed.permitsSeededLookupSelfPair(strings, provider));
        assertTrue(seed.permitsFormatterWarmupLambdaMetafactory(environment, environment));
        assertTrue(seed.permitsFormatterWarmupLambdaMetafactory(parameterFormatter, parameterFormatter));
        assertFalse(seed.permitsFormatterWarmupLambdaMetafactory(provider, provider));
        assertFalse(seed.permitsFormatterWarmupLambdaMetafactory(environment, provider));
        assertFalse(seed.permitsFormatterWarmupLambdaMetafactory(parameterFormatter, environment));
        assertFalse(seed.permitsFormatterWarmupLambdaMetafactory(formatter, formatter));
        assertTrue(seed.permitsShutdownCallbackCancellableWarmup(shutdownCancellable, shutdownCancellable));
        assertFalse(seed.permitsShutdownCallbackCancellableWarmup(shutdownCancellable, caller));
        assertFalse(seed.permitsShutdownCallbackCancellableWarmup(caller, caller));
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed mismatchedParameterFormatterArtifact =
                new RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed(
                        caller,
                        31,
                        formatter,
                        31,
                        parameterFormatter,
                        32,
                        shutdownCancellable,
                        44,
                        List.of(new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(environment, 31)),
                        caller.getModule(),
                        RuntimeClassOriginIndex.forTesting(1));
        assertFalse(mismatchedParameterFormatterArtifact.permitsFormatterWarmupLambdaMetafactory(
                parameterFormatter, parameterFormatter));
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed unpinnedSeededLookup =
                new RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed(
                        caller,
                        31,
                        formatter,
                        31,
                        parameterFormatter,
                        31,
                        shutdownCancellable,
                        0,
                        List.of(new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(strings, 0)),
                        caller.getModule(),
                        RuntimeClassOriginIndex.forTesting(1));
        assertFalse(unpinnedSeededLookup.permitsSeededLookupSelfPair(strings, strings));
        assertFalse(unpinnedSeededLookup.permitsShutdownCallbackCancellableWarmup(
                shutdownCancellable, shutdownCancellable));
        assertThrows(
                UnsupportedOperationException.class,
                () -> seed.lookupHosts().add(new RuntimeClassOriginIndex.RuntimeLambdaLookupHost(String.class, 32)));
    }

    @Test
    void runtimeArtifactIdentityIsStableAndNonzero() {
        Path log4jArtifact = Path.of("/fabric/libraries/log4j-api-2.19.0.jar");
        int artifactId = RuntimeClassOriginIndex.stableRuntimeArtifactId(log4jArtifact);

        assertTrue(artifactId > 0);
        assertEquals(artifactId, RuntimeClassOriginIndex.stableRuntimeArtifactId(log4jArtifact));
        assertNotEquals(
                artifactId,
                RuntimeClassOriginIndex.stableRuntimeArtifactId(Path.of("/mods/unrelated-mod.jar")));
    }

    @Test
    void provisionalRuntimeInventoryPinsTheEmbeddedBridgeBeforeModDiscovery() throws Exception {
        Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(),
                new Class<?>[] {Instrumentation.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getAllLoadedClasses")) {
                        return new Class<?>[0];
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.captureProvisionalRuntimeOrigins(
                instrumentation, 65_536, true);
        Class<?> bridge = Class.forName(
                "dev.rsfabric.bridge.Phase4NativeEventBridge", false, ClassLoader.getSystemClassLoader());
        String internalName = bridge.getName().replace('.', '/');
        byte[] classBytes;
        try (InputStream input = bridge.getResourceAsStream("/" + internalName + ".class")) {
            assertTrue(input != null, "the provisional bridge profile must be backed by its class entry");
            classBytes = input.readAllBytes();
        }

        assertFalse(index.modOriginsCaptured(), "capturing system bridge origins does not complete Mod discovery");
        assertTrue(index.isVerifiedStartupInfrastructureClass(bridge));
        assertTrue(index.permits(
                internalName,
                bridge.getClassLoader(),
                bridge.getProtectionDomain(),
                classBytes));
    }

    @Test
    void mixinClassTrustRequiresUniquePinnedArtifactAndObservedLoader() throws IOException {
        String mixinClass = "dev/rsfabric/test/TrustedMixin.class";
        ClassLoader targetLoader = new ClassLoader() {};
        Path pinnedArtifact = createArchive(mixinClass);
        RuntimeClassOriginIndex pinned = RuntimeClassOriginIndex.forTesting(8);
        pinned.recordModOrigin(pinnedArtifact);
        pinned.recordModIdForOrigin(pinnedArtifact, "rs_fabric_frontend_probe");
        pinned.recordStartupLoader(targetLoader, pinnedArtifact);

        assertTrue(pinned.isTrustedMixinClassName("dev.rsfabric.test.TrustedMixin", pinnedArtifact));
        assertTrue(pinned.isTrustedMixinClassName(
                "dev.rsfabric.test.TrustedMixin", pinnedArtifact, "rs_fabric_frontend_probe"));
        assertFalse(pinned.isTrustedMixinClassName(
                "dev.rsfabric.test.TrustedMixin", pinnedArtifact, "fabric-lifecycle-events-v1"));
        assertTrue(RuntimeClassOriginIndex.isTrustedMixinClassName(
                pinned.postStopArtifactOriginsSnapshot(),
                "dev.rsfabric.test.TrustedMixin",
                pinnedArtifact,
                "rs_fabric_frontend_probe"));
        List<RuntimeClassOriginIndex.PostStopArtifactOrigin> mixinArtifactOrigins =
                pinned.postStopMixinArtifactOriginsSnapshot();
        assertEquals(1, mixinArtifactOrigins.size());
        assertFalse(Arrays.stream(RuntimeClassOriginIndex.PostStopArtifactOrigin.class.getRecordComponents())
                        .anyMatch(component -> component.getName().toLowerCase().contains("loader")
                                || ClassLoader.class.isAssignableFrom(component.getType())),
                "post-stop provenance stores artifact paths and digests without a ClassLoader reference");
        String frozenDigest = mixinArtifactOrigins.get(0).classEntryDigests().get(mixinClass);
        assertEquals(64, frozenDigest.length(), "terminal class evidence is a frozen SHA-256 digest");
        assertThrows(UnsupportedOperationException.class,
                () -> mixinArtifactOrigins.get(0).classEntryDigests().put(mixinClass, "forged"));
        assertTrue(RuntimeClassOriginIndex.isTrustedMixinClassName(
                mixinArtifactOrigins,
                "dev.rsfabric.test.TrustedMixin",
                pinnedArtifact,
                "rs_fabric_frontend_probe"));
        RuntimeClassOriginIndex dualModAndClasspathOrigin = RuntimeClassOriginIndex.forTesting(8);
        dualModAndClasspathOrigin.recordModOrigin(pinnedArtifact);
        dualModAndClasspathOrigin.recordModIdForOrigin(pinnedArtifact, "rs_fabric_frontend_probe");
        dualModAndClasspathOrigin.recordMinecraftOrigin(pinnedArtifact);
        dualModAndClasspathOrigin.recordStartupLoader(targetLoader, pinnedArtifact);
        assertTrue(RuntimeClassOriginIndex.isTrustedMixinClassName(
                dualModAndClasspathOrigin.postStopMixinArtifactOriginsSnapshot(),
                "dev.rsfabric.test.TrustedMixin",
                pinnedArtifact,
                "rs_fabric_frontend_probe"),
                "a pinned Mod artifact keeps its Mixin proof when Loom also lists the path on its classpath");
        List<RuntimeClassOriginIndex.PostStopArtifactOrigin> mergedTerminalOrigins = new ArrayList<>(
                pinned.postStopArtifactOriginsSnapshot());
        mergedTerminalOrigins.addAll(pinned.postStopArtifactOriginsSnapshot());
        ClassLoader otherLoader = new ClassLoader() {};
        RuntimeClassOriginIndex sameArtifactOtherLoader = RuntimeClassOriginIndex.forTesting(8);
        sameArtifactOtherLoader.recordModOrigin(pinnedArtifact);
        sameArtifactOtherLoader.recordModIdForOrigin(pinnedArtifact, "rs_fabric_frontend_probe");
        sameArtifactOtherLoader.recordStartupLoader(otherLoader, pinnedArtifact);
        mergedTerminalOrigins.addAll(sameArtifactOtherLoader.postStopArtifactOriginsSnapshot());
        assertTrue(RuntimeClassOriginIndex.isTrustedMixinClassName(
                mergedTerminalOrigins,
                "dev.rsfabric.test.TrustedMixin",
                pinnedArtifact,
                "rs_fabric_frontend_probe"),
                "duplicate inventory snapshots collapse by frozen artifact path and digest after stop");
        RuntimeClassOriginIndex provisionalThreadInventory = RuntimeClassOriginIndex.forTesting(8);
        provisionalThreadInventory.recordModOrigin(pinnedArtifact);
        provisionalThreadInventory.recordModIdForOrigin(pinnedArtifact, "fabric-malicious");
        provisionalThreadInventory.recordStartupLoader(targetLoader, pinnedArtifact);
        List<RuntimeClassOriginIndex.PostStopArtifactOrigin> terminalOrigins =
                RuntimeClassOriginIndex.terminalMixinArtifactOrigins(pinned, provisionalThreadInventory, null);
        assertTrue(RuntimeClassOriginIndex.isTrustedMixinClassName(
                terminalOrigins,
                "dev.rsfabric.test.TrustedMixin",
                pinnedArtifact,
                "rs_fabric_frontend_probe"),
                "the complete startup origin snapshot remains authoritative over a provisional thread inventory");
        assertFalse(pinned.isTrustedMixinClassName("dev.rsfabric.test.TrustedMixin", temporaryDirectory));

        Path untrustedArtifact = createArchive(mixinClass);
        RuntimeClassOriginIndex shadowed = RuntimeClassOriginIndex.forTesting(8);
        shadowed.recordModOrigin(pinnedArtifact);
        shadowed.recordModIdForOrigin(pinnedArtifact, "rs_fabric_frontend_probe");
        shadowed.recordStartupLoader(targetLoader, pinnedArtifact);
        shadowed.recordModOrigin(untrustedArtifact);
        shadowed.recordModIdForOrigin(untrustedArtifact, "fabric-malicious");
        shadowed.recordStartupLoader(targetLoader, untrustedArtifact);

        assertFalse(
                shadowed.isTrustedMixinClassName("dev.rsfabric.test.TrustedMixin", pinnedArtifact),
                "duplicate Mixins in a trusted and untrusted Mod artifact are ambiguous and rejected");
        assertFalse(RuntimeClassOriginIndex.isTrustedMixinClassName(
                shadowed.postStopArtifactOriginsSnapshot(),
                "dev.rsfabric.test.TrustedMixin",
                pinnedArtifact,
                "rs_fabric_frontend_probe"));
    }

    @Test
    void remappedFabricLauncherJarIsBoundToItsUniqueLoadedModId() throws IOException {
        String mixinClass = "net/fabricmc/fabric/mixin/crash/report/info/SystemDetailsMixin.class";
        Path remappedJar = temporaryDirectory.resolve("fabric-crash-report-info-remapped.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(remappedJar))) {
            output.putNextEntry(new JarEntry("fabric.mod.json"));
            output.write("{\"schemaVersion\":1,\"id\":\"fabric-crash-report-info-v1\"}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.closeEntry();
            output.putNextEntry(new JarEntry(mixinClass));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            output.closeEntry();
        }
        ClassLoader targetLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordFabricLauncherClassPathForTesting(targetLoader, remappedJar);

        assertFalse(index.isTrustedMixinClassName(
                "net.fabricmc.fabric.mixin.crash.report.info.SystemDetailsMixin", remappedJar));
        assertTrue(index.recordResolvedFabricModClassPathOrigin(
                remappedJar.toRealPath(), Set.of("fabric-crash-report-info-v1")));
        assertTrue(index.isTrustedMixinClassName(
                "net.fabricmc.fabric.mixin.crash.report.info.SystemDetailsMixin", remappedJar.toRealPath()));
        assertTrue(index.isTrustedMixinClassName(
                "net.fabricmc.fabric.mixin.crash.report.info.SystemDetailsMixin",
                remappedJar.toRealPath(),
                "fabric-crash-report-info-v1"));
    }

    @Test
    void resolvedClasspathMetadataCannotInventAnUnloadedModIdentity() throws IOException {
        Path remappedJar = temporaryDirectory.resolve("unloaded-mod.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(remappedJar))) {
            output.putNextEntry(new JarEntry("fabric.mod.json"));
            output.write("{\"schemaVersion\":1,\"id\":\"fabric-crash-report-info-v1\"}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.closeEntry();
            output.putNextEntry(new JarEntry("dev/rsfabric/test/UnloadedMixin.class"));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            output.closeEntry();
        }
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordFabricLauncherClassPathForTesting(new ClassLoader() {}, remappedJar);

        assertFalse(index.recordResolvedFabricModClassPathOrigin(remappedJar, Set.of("fabric-api")));
        assertFalse(index.isTrustedMixinClassName("dev.rsfabric.test.UnloadedMixin", remappedJar));
        assertThrows(IllegalStateException.class,
                () -> index.recordResolvedFabricModClassPathOrigin(
                        temporaryDirectory.resolve("outside-classpath.jar"), Set.of("fabric-crash-report-info-v1")));
    }

    @Test
    void nestedModOriginPathMustStayUnderTheParentArchive() {
        assertTrue(RuntimeClassOriginIndex.hasSafeNestedModPath(
                "META-INF/jars/fabric-crash-report-info-v1-0.92.12.jar"));
        assertFalse(RuntimeClassOriginIndex.hasSafeNestedModPath("../outside.jar"));
        assertFalse(RuntimeClassOriginIndex.hasSafeNestedModPath("META-INF\\jars\\outside.jar"));
        assertFalse(RuntimeClassOriginIndex.hasSafeNestedModPath("/absolute/child.jar"));
    }

    @Test
    void zipFilesystemRootAndArchivePathAreOneMixinArtifact() throws Exception {
        String mixinClass = "dev/rsfabric/test/ZipRootMixin.class";
        Path archiveDirectory = Files.createDirectory(temporaryDirectory.resolve("日本語+%cache"));
        Path artifact = archiveDirectory.resolve("fixture.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(artifact))) {
            output.putNextEntry(new JarEntry(mixinClass));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            output.closeEntry();
        }
        artifact = artifact.toRealPath();
        ClassLoader targetLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        try (var archiveFileSystem = FileSystems.newFileSystem(artifact, (ClassLoader) null)) {
            Path archiveRoot = archiveFileSystem.getPath("/");
            index.recordModOrigin(archiveRoot);
            index.recordModIdForOrigin(archiveRoot, "fabric-crash-report-info-v1");
            index.recordModOrigin(artifact);
            index.recordModIdForOrigin(artifact, "fabric-crash-report-info-v1");
            index.recordStartupLoader(targetLoader, artifact);
        }

        assertEquals(Set.of(artifact), index.modOriginsSnapshot());
        assertTrue(
                index.isTrustedMixinClassName("dev.rsfabric.test.ZipRootMixin", artifact),
                "a ZipFS root and the corresponding jar path must not create false duplicate ownership");
    }

    @Test
    void explodedFabricResourceRootIndexesItsMatchingJavaClassesAsTheSameMod() throws Exception {
        String mixinClass = "dev/rsfabric/test/ExplodedMixin.class";
        Path buildDirectory = temporaryDirectory.resolve("loom/build");
        Path resourceRoot = buildDirectory.resolve("resources/main");
        Path classesRoot = buildDirectory.resolve("classes/java/main");
        Path mixinPath = classesRoot.resolve(mixinClass);
        Files.createDirectories(resourceRoot);
        Files.createDirectories(mixinPath.getParent());
        Files.write(mixinPath, new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});

        ClassLoader targetLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        Set<Path> containerOrigins = new java.util.HashSet<>();
        index.addModPathOrigin(
                resourceRoot, "rs_fabric_frontend_probe", "rootPaths", containerOrigins, true);
        for (Path origin : containerOrigins) {
            index.recordModIdForOrigin(origin, "rs_fabric_frontend_probe");
        }
        index.recordStartupLoader(targetLoader, classesRoot);

        assertTrue(containerOrigins.contains(resourceRoot.toRealPath()));
        assertTrue(containerOrigins.contains(classesRoot.toRealPath()));
        assertTrue(index.isTrustedMixinClassName("dev.rsfabric.test.ExplodedMixin", classesRoot.toRealPath()));
    }

    @Test
    void packagedLateClassFromObservedLoaderIsExpected() throws IOException {
        Path archive = createArchive(CLASS_NAME + ".class");
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(archive);
        index.recordStartupLoader(startupLoader, archive);

        assertTrue(index.permits(CLASS_NAME, startupLoader, protectionDomain(archive, startupLoader)));
    }

    @Test
    void resolvedFabricClasspathAdmitsHashedEntriesForOnlyItsDefiningLoader() throws Exception {
        Path archive = createArchive(CLASS_NAME + ".class");
        ClassLoader fabricLoader = new ClassLoader() {};
        ClassLoader unrelatedLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordClassPathOrigin(fabricLoader, archive);

        assertTrue(index.permits(CLASS_NAME, fabricLoader, protectionDomain(archive, fabricLoader)));
        assertFalse(index.permits(CLASS_NAME, unrelatedLoader, protectionDomain(archive, unrelatedLoader)));

        Path modOrigin = Path.of(getClass().getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        RuntimeClassOriginIndex modIndex = RuntimeClassOriginIndex.forTesting(8);
        modIndex.recordClassPathOrigin(getClass().getClassLoader(), modOrigin);
        modIndex.recordModOrigin(modOrigin);
        assertEquals(
                getClass().getName(),
                modIndex.threadStartViolation(new Class<?>[] {getClass()}));
    }

    @Test
    void jdkLambdaHostRequiresTheResolvedFabricLoaderAndTrustedOrigin() throws Exception {
        Path testClasses = Path.of(getClass().getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        try (URLClassLoader fabricTargetLoader = new URLClassLoader(
                new URL[] {testClasses.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, fabricTargetLoader);
            RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(65_536);
            provisional.recordSystemClasspathOrigin(testClasses);
            provisional.recordFabricLauncherClassPathForTesting(fabricTargetLoader, testClasses);

            assertTrue(provisional.isTrustedFabricLambdaMetafactoryHost(host),
                    "an exact, non-Mod JVM classpath host may generate its normal JDK lambda");

            try (URLClassLoader unrelatedLoader = new URLClassLoader(
                    new URL[] {testClasses.toUri().toURL()}, null)) {
                Class<?> unrelatedHost = Class.forName(
                        "dev.rsfabric.test.ModThreadTarget", false, unrelatedLoader);
                assertFalse(provisional.isTrustedFabricLambdaMetafactoryHost(unrelatedHost),
                        "the captured Fabric target loader identity cannot be substituted");
            }
        }

        Path untrustedMod = createModArchive("untrusted_lambda_host", "dev/rsfabric/test/ModThreadTarget.class");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {untrustedMod.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, loader);
            RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
            provisional.recordSystemClasspathOrigin(untrustedMod);
            provisional.recordFabricLauncherClassPathForTesting(loader, untrustedMod);
            assertFalse(provisional.isTrustedFabricLambdaMetafactoryHost(host),
                    "a Mod-classpath jar cannot use the provisional non-Mod host exception");
        }

        Path pinnedMod = createModArchive("fabric-lifecycle-events-v1", "dev/rsfabric/test/ModThreadTarget.class");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {pinnedMod.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, loader);
            RuntimeClassOriginIndex complete = RuntimeClassOriginIndex.forTesting(8);
            complete.recordFabricLauncherClassPathForTesting(loader, pinnedMod);
            complete.recordModOrigin(pinnedMod);
            complete.recordModIdForOrigin(pinnedMod, "fabric-lifecycle-events-v1");
            assertTrue(complete.isTrustedFabricLambdaMetafactoryHost(host),
                    "a unique class from a pinned Mod may use the narrowly checked JDK lambda path");
        }
    }

    @Test
    void pinnedModLambdaHostAllowsAnExactDevelopmentClassesMirrorButRejectsOtherMods() throws Exception {
        String classEntry = "dev/rsfabric/test/ModThreadTarget.class";
        byte[] classBytes = resourceBytes("/" + classEntry);
        byte[] mirroredClassBytes = classBytes.clone();
        byte[] originalSourceFile = "ModThreadTarget.java".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] mappedSourceFile = "AltThreadTarget.java".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int sourceFileOffset = indexOf(mirroredClassBytes, originalSourceFile);
        assertTrue(sourceFileOffset >= 0, "the class mirror fixture has its source-file attribute");
        System.arraycopy(mappedSourceFile, 0, mirroredClassBytes, sourceFileOffset, mappedSourceFile.length);
        Path resourceRoot = temporaryDirectory.resolve("fixture/build/resources/phase8Mod");
        Path classesRoot = temporaryDirectory.resolve("fixture/build/classes/java/phase8Mod");
        Files.createDirectories(resourceRoot);
        Path mirroredClass = classesRoot.resolve(classEntry);
        Files.createDirectories(mirroredClass.getParent());
        Files.write(mirroredClass, mirroredClassBytes);
        Path modArchive = createModArchive("fabric-lifecycle-events-v1", classEntry, classBytes);
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {modArchive.toUri().toURL(), classesRoot.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, loader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordFabricLauncherClassPathForTesting(loader, modArchive, classesRoot);
            index.recordModOrigin(modArchive);
            index.recordModIdForOrigin(modArchive, "fabric-lifecycle-events-v1");
            Set<Path> containerOrigins = new HashSet<>();
            index.addModPathOrigin(resourceRoot, "fabric-lifecycle-events-v1", "rootPaths", containerOrigins, true);
            for (Path origin : containerOrigins) {
                index.recordModIdForOrigin(origin, "fabric-lifecycle-events-v1");
            }

            assertEquals(modArchive, Path.of(host.getProtectionDomain().getCodeSource().getLocation().toURI()));
            assertEquals(classesRoot, RuntimeClassOriginIndex.developmentClassesForResourceRoot(resourceRoot));
            assertTrue(index.isTrustedFabricLambdaMetafactoryHost(host),
                    "the pinned Mod's remapped classes mirror must not make its resource-authenticated host ambiguous");

            Path otherModArchive = createModArchive("untrusted_duplicate", classEntry, classBytes);
            RuntimeClassOriginIndex conflicting = RuntimeClassOriginIndex.forTesting(16);
            conflicting.recordFabricLauncherClassPathForTesting(loader, modArchive, classesRoot, otherModArchive);
            conflicting.recordModOrigin(modArchive);
            conflicting.recordModIdForOrigin(modArchive, "fabric-lifecycle-events-v1");
            conflicting.addModPathOrigin(
                    resourceRoot, "fabric-lifecycle-events-v1", "rootPaths", new HashSet<>(), true);
            for (Path origin : conflicting.modOriginsSnapshot()) {
                if (!origin.equals(modArchive)) {
                    conflicting.recordModIdForOrigin(origin, "fabric-lifecycle-events-v1");
                }
            }
            conflicting.recordModOrigin(otherModArchive);
            conflicting.recordModIdForOrigin(otherModArchive, "untrusted_duplicate");
            assertFalse(conflicting.isTrustedFabricLambdaMetafactoryHost(host),
                    "an identical entry from a different Mod ID remains ambiguous");
        }
    }

    @Test
    void verifiedModArtifactsAreBoundToTheFabricTargetLoaderBeforeLambdaAdmission() throws Exception {
        String classEntry = "dev/rsfabric/test/ModThreadTarget.class";
        Path modArchive = createModArchive("fabric-lifecycle-events-v1", classEntry);
        Path launcherArchive = createArchive("dev/rsfabric/test/LauncherEntry.class");
        try (URLClassLoader loader = new URLClassLoader(
                new URL[] {modArchive.toUri().toURL(), launcherArchive.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, loader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordFabricLauncherClassPathForTesting(loader, launcherArchive);
            index.recordModOrigin(modArchive);
            index.recordModIdForOrigin(modArchive, "fabric-lifecycle-events-v1");

            assertFalse(index.isTrustedFabricLambdaMetafactoryHost(host),
                    "a Mod CodeSource without a loader-origin proof is not a trusted hidden-class host");
            index.recordModOriginsForFabricTargetLoader();

            assertTrue(index.isTrustedFabricLambdaMetafactoryHost(host),
                    "Fabric's complete Mod inventory binds each verified Mod artifact to its target loader");
            assertEquals(host.getName(), index.threadStartViolation(new Class<?>[] {host}),
                    "the same exact loader-origin binding still identifies a Mod thread caller");
        }
    }

    @Test
    void minecraftLambdaHostRequiresTheUniqueResolvedTargetAndFrozenTweakerProfile() throws Exception {
        String classEntry = "dev/rsfabric/test/ModThreadTarget.class";
        Path minecraftOrigin = createArchive(classEntry, resourceBytes("/" + classEntry));
        try (URLClassLoader targetLoader = new URLClassLoader(
                new URL[] {minecraftOrigin.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, targetLoader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordMinecraftOrigin(minecraftOrigin);
            index.recordFabricLauncherClassPathForTesting(targetLoader, minecraftOrigin);
            index.captureFabricClassTweakerProfileForTesting(Set::of, ignored -> new byte[] {1, 2, 3});

            assertTrue(index.isTrustedFabricLambdaMetafactoryHost(host),
                    "a Minecraft class may use its ordinary JDK lambda only from its unique resolved artifact");

            try (URLClassLoader shadowLoader = new URLClassLoader(
                    new URL[] {minecraftOrigin.toUri().toURL()}, null)) {
                Class<?> shadowHost = Class.forName("dev.rsfabric.test.ModThreadTarget", false, shadowLoader);
                assertFalse(index.isTrustedFabricLambdaMetafactoryHost(shadowHost),
                        "the target loader identity cannot be borrowed by a same-artifact shadow loader");
            }
        }

        Path unprofiledOrigin = createArchive(classEntry, resourceBytes("/" + classEntry));
        try (URLClassLoader targetLoader = new URLClassLoader(
                new URL[] {unprofiledOrigin.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, targetLoader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordMinecraftOrigin(unprofiledOrigin);
            index.recordFabricLauncherClassPathForTesting(targetLoader, unprofiledOrigin);

            assertFalse(index.isTrustedFabricLambdaMetafactoryHost(host),
                    "Minecraft provenance alone cannot bypass the startup ClassTweaker profile");
        }
    }

    @Test
    void fabricTargetCanAuthenticateAnExactFrozenParentClasspathEntry() throws Exception {
        Path testClasses = Path.of(getClass().getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        try (URLClassLoader fabricTargetLoader = new URLClassLoader(
                new URL[] {testClasses.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, fabricTargetLoader);
            RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(65_536);
            provisional.recordSystemClasspathOrigin(testClasses);
            provisional.installFabricTargetLoaderForTesting(fabricTargetLoader);

            assertTrue(provisional.isTrustedFabricLambdaMetafactoryHost(host),
                    "Knot may authenticate a parent-delegated startup library from its exact target loader");
            assertTrue(provisional.explainStartupClassOrigin(
                            host.getName().replace('.', '/'),
                            host.getClassLoader(),
                            host.getProtectionDomain())
                    .contains("startup_loader=true"),
                    "the exact Knot target-loader and frozen parent artifact pair is retained");
        }
    }

    @Test
    void multiReleaseClasspathHostAuthenticatesTheExactSelectedVersionedEntry() throws Exception {
        String classEntry = "dev/rsfabric/test/ModThreadTarget.class";
        Path archive = createMultiReleaseArchive(classEntry, resourceBytes("/" + classEntry));
        try (URLClassLoader fabricTargetLoader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("dev.rsfabric.test.ModThreadTarget", false, fabricTargetLoader);
            RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
            provisional.recordSystemClasspathOrigin(archive);
            provisional.recordFabricLauncherClassPathForTesting(fabricTargetLoader, archive);

            assertTrue(provisional.isTrustedFabricLambdaMetafactoryHost(host),
                    "multi-release JAR resource evidence: " + provisional.explainLambdaHostTrust(host));
        }
    }

    @Test
    void earlyFabricLoaderImplementationRequiresItsOwnPinnedMetadataAndApiResource() throws Exception {
        Path loaderArtifact = createFabricLoaderArtifact("fabricloader");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {loaderArtifact.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("net.fabricmc.loader.impl.TestLambdaHost", false, loader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
            index.recordSystemClasspathOrigin(loaderArtifact);
            index.recordStartupLoader(loader, loaderArtifact);

            assertTrue(index.isVerifiedFabricLoaderImplementationClass(host),
                    "the actual Fabric Loader jar may use its JDK factory before Mod discovery completes");
        }

        Path counterfeitArtifact = createFabricLoaderArtifact("counterfeit_loader");
        try (URLClassLoader loader = new URLClassLoader(new URL[] {counterfeitArtifact.toUri().toURL()}, null)) {
            Class<?> host = Class.forName("net.fabricmc.loader.impl.TestLambdaHost", false, loader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
            index.recordSystemClasspathOrigin(counterfeitArtifact);
            index.recordStartupLoader(loader, counterfeitArtifact);

            assertFalse(index.isVerifiedFabricLoaderImplementationClass(host),
                    "a package lookalike in an arbitrary startup artifact is not Fabric Loader infrastructure");
        }
    }

    @Test
    void postArmAdmissionRequiresTheExactArchivedClassfileBytes() throws Exception {
        Path archive = createArchive(CLASS_NAME + ".class");
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordClassPathOrigin(startupLoader, archive);
        ProtectionDomain protectionDomain = protectionDomain(archive, startupLoader);

        byte[] archivedBytes = new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe};
        byte[] alteredBytes = new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbf};

        assertTrue(index.permits(CLASS_NAME, startupLoader, protectionDomain, archivedBytes));
        assertFalse(index.permits(CLASS_NAME, startupLoader, protectionDomain, alteredBytes),
                "matching class name, code source, and loader cannot authorize altered runtime bytes");
    }

    @Test
    void fabricRemappedBytesAreAuthenticatedAgainstTheExactKnotResource() throws Exception {
        Path archive = createArchive(CLASS_NAME + ".class");
        byte[] remappedBytes = new byte[] {1, 2, 3, 4};
        byte[] alteredBytes = new byte[] {1, 2, 3, 5};
        try (URLClassLoader knotLoader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
            index.recordClassPathOrigin(knotLoader, archive);
            index.installFabricClassBytesForTesting(
                    knotLoader,
                    ignored -> remappedBytes,
                    Set::of,
                    Set.of(),
                    Map.of());

            assertTrue(index.permits(
                    CLASS_NAME, knotLoader, protectionDomain(archive, knotLoader), remappedBytes));
            assertFalse(index.permits(
                    CLASS_NAME, knotLoader, protectionDomain(archive, knotLoader), alteredBytes),
                    "Fabric remapping is admitted only when the Knot resource and pre-Mixin bytes match");
        }
    }

    @Test
    void fabricTweakerTargetOutputsAreFrozenAndLaterTargetsInvalidateAdmission() throws Exception {
        Path archive = createArchive(CLASS_NAME + ".class");
        byte[] frozenTweakerOutput = new byte[] {9, 8, 7, 6};
        byte[] mutatedTweakerOutput = new byte[] {9, 8, 7, 5};
        Set<String> liveTargets = java.util.concurrent.ConcurrentHashMap.newKeySet();
        liveTargets.add(CLASS_NAME);
        AtomicInteger liveTransformationCalls = new AtomicInteger();
        try (URLClassLoader knotLoader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
            index.recordClassPathOrigin(knotLoader, archive);
            index.installFabricClassBytesForTesting(
                    knotLoader,
                    ignored -> {
                        liveTransformationCalls.incrementAndGet();
                        return mutatedTweakerOutput;
                    },
                    () -> Set.copyOf(liveTargets),
                    Set.of(CLASS_NAME),
                    Map.of(CLASS_NAME, frozenTweakerOutput));

            assertTrue(index.permits(
                    CLASS_NAME, knotLoader, protectionDomain(archive, knotLoader), frozenTweakerOutput));
            assertFalse(index.permits(
                    CLASS_NAME, knotLoader, protectionDomain(archive, knotLoader), mutatedTweakerOutput),
                    "targeted ClassTweaker output stays bound to the arm-time digest");
            liveTargets.add("dev/rsfabric/test/LateTarget");
            assertFalse(index.permits(
                    CLASS_NAME, knotLoader, protectionDomain(archive, knotLoader), frozenTweakerOutput),
                    "a Mod cannot add a new ClassTweaker target after the transformation profile is frozen");
            assertEquals(0, liveTransformationCalls.get(), "a lazy target never trusts a live tweaker visitor");
        }
    }

    @Test
    void inconsistentTweakerOutputsDuringProfileCaptureFailClosed() {
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        AtomicInteger outputCount = new AtomicInteger();

        assertThrows(
                IllegalStateException.class,
                () -> index.captureFabricClassTweakerProfileForTesting(
                        () -> Set.of(CLASS_NAME),
                        ignored -> new byte[] {1, 2, (byte) outputCount.incrementAndGet()}));
        assertEquals(2, outputCount.get(), "the capture checks targeted transform output stability");
    }

    @Test
    void fabricBytesCannotBeBorrowedFromAResourceWithAnotherCodeSource() throws Exception {
        Path archive = createArchive(CLASS_NAME + ".class");
        Path otherArchive = temporaryDirectory.resolve("different-origin.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(otherArchive))) {
            output.putNextEntry(new JarEntry(CLASS_NAME + ".class"));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            output.closeEntry();
        }
        try (URLClassLoader knotLoader = new URLClassLoader(new URL[] {otherArchive.toUri().toURL()}, null)) {
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
            index.recordClassPathOrigin(knotLoader, archive);
            index.installFabricClassBytesForTesting(
                    knotLoader,
                    ignored -> new byte[] {1, 2, 3, 4},
                    Set::of,
                    Set.of(),
                    Map.of());

            assertFalse(index.permits(
                    CLASS_NAME,
                    knotLoader,
                    protectionDomain(archive, knotLoader),
                    new byte[] {1, 2, 3, 4}));
        }
    }

    @Test
    void classAdmissionWaitsForAConcurrentProvisionalInventoryRefresh() throws Exception {
        Path archive = createArchive(CLASS_NAME + ".class");
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
        index.recordClassPathOrigin(startupLoader, archive);
        ProtectionDomain protectionDomain = protectionDomain(archive, startupLoader);
        byte[] archivedBytes = new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe};
        CountDownLatch inventoryRefreshEntered = new CountDownLatch(1);
        CountDownLatch releaseInventoryRefresh = new CountDownLatch(1);
        Instrumentation instrumentation = (Instrumentation) Proxy.newProxyInstance(
                Instrumentation.class.getClassLoader(),
                new Class<?>[] {Instrumentation.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getAllLoadedClasses")) {
                        inventoryRefreshEntered.countDown();
                        releaseInventoryRefresh.await();
                        return new Class<?>[] {getClass()};
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        AtomicReference<Boolean> refreshResult = new AtomicReference<>();
        AtomicReference<Boolean> admissionResult = new AtomicReference<>();
        CountDownLatch admissionStarted = new CountDownLatch(1);
        Thread refreshThread = new Thread(
                () -> refreshResult.set(index.refreshModOrigins(instrumentation, new Class<?>[0])),
                "phase8-provisional-inventory-refresh");
        Thread admissionThread = new Thread(() -> {
            admissionStarted.countDown();
            admissionResult.set(index.permits(CLASS_NAME, startupLoader, protectionDomain, archivedBytes));
        }, "phase8-concurrent-class-admission");

        try {
            refreshThread.start();
            assertTrue(inventoryRefreshEntered.await(5, TimeUnit.SECONDS));
            admissionThread.start();
            assertTrue(admissionStarted.await(5, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (admissionThread.getState() != Thread.State.BLOCKED
                    && admissionThread.isAlive()
                    && System.nanoTime() < deadline) {
                Thread.yield();
            }
            assertEquals(Thread.State.BLOCKED, admissionThread.getState(),
                    "class admission must not read a provisional profile during its refresh");
        } finally {
            releaseInventoryRefresh.countDown();
            refreshThread.join(5_000);
            admissionThread.join(5_000);
        }

        assertFalse(refreshThread.isAlive());
        assertFalse(admissionThread.isAlive());
        assertEquals(Boolean.FALSE, refreshResult.get(), "the fixture intentionally has no FabricLoader class");
        assertEquals(Boolean.TRUE, admissionResult.get(), "the complete profile remains readable after refresh");
    }

    @Test
    void runtimeGeneratedClassIsUnknownEvenWhenItsLoaderHasKnownCode() throws IOException {
        Path archive = createArchive(CLASS_NAME + ".class");
        ClassLoader runtimeLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(archive);

        assertFalse(index.permits(CLASS_NAME, runtimeLoader, protectionDomain(archive, runtimeLoader)));
    }

    @Test
    void absentClassEntryIsUnknownEvenWhenItsLoaderAndArchiveAreKnown() throws IOException {
        Path archive = createArchive("dev/rsfabric/test/OtherClass.class");
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(archive);
        index.recordStartupLoader(startupLoader, archive);

        assertFalse(index.permits(CLASS_NAME, startupLoader, protectionDomain(archive, startupLoader)));
    }

    @Test
    void addingAnExplodedClassAfterCaptureDoesNotExpandTheStartupProfile() throws IOException {
        Path origin = Files.createDirectories(temporaryDirectory.resolve("startup-classes"));
        Path originalClass = origin.resolve("dev/rsfabric/test/Existing.class");
        Files.createDirectories(originalClass.getParent());
        Files.write(originalClass, new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(origin);
        index.recordStartupLoader(startupLoader, origin);

        Path addedClass = origin.resolve(CLASS_NAME + ".class");
        Files.createDirectories(addedClass.getParent());
        Files.write(addedClass, new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});

        assertFalse(index.permits(CLASS_NAME, startupLoader, protectionDomain(origin, startupLoader)));
    }

    @Test
    void replacingAnArchiveAfterCaptureDoesNotExpandTheStartupProfile() throws IOException {
        Path archive = createArchive("dev/rsfabric/test/Existing.class");
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(archive);
        index.recordStartupLoader(startupLoader, archive);

        Path replacement = temporaryDirectory.resolve("replacement.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(replacement))) {
            for (String entry : new String[] {"dev/rsfabric/test/Existing.class", CLASS_NAME + ".class"}) {
                output.putNextEntry(new JarEntry(entry));
                output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
                output.closeEntry();
            }
        }
        Files.move(replacement, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        assertFalse(index.permits(CLASS_NAME, startupLoader, protectionDomain(archive, startupLoader)));
    }

    @Test
    void changingBytesAtAnExistingExplodedClassEntryInvalidatesTheProfile() throws IOException {
        Path origin = Files.createDirectories(temporaryDirectory.resolve("mutable-classes"));
        String existingClassName = "dev/rsfabric/test/Existing";
        Path classFile = origin.resolve(existingClassName + ".class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(origin);
        index.recordStartupLoader(startupLoader, origin);

        Files.write(classFile, new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbf});

        assertFalse(index.permits(
                existingClassName.replace('.', '/'),
                startupLoader,
                protectionDomain(origin, startupLoader)));
    }

    @Test
    void replacingBytesAtAnExistingArchiveEntryInvalidatesTheProfile() throws IOException {
        String existingEntry = "dev/rsfabric/test/Existing.class";
        Path archive = createArchive(existingEntry);
        ClassLoader startupLoader = new ClassLoader() {};
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(archive);
        index.recordStartupLoader(startupLoader, archive);

        Path replacement = temporaryDirectory.resolve("changed-existing-entry.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(replacement))) {
            output.putNextEntry(new JarEntry(existingEntry));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbf});
            output.closeEntry();
        }
        Files.move(replacement, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        assertFalse(index.permits(
                existingEntry.substring(0, existingEntry.length() - ".class".length()),
                startupLoader,
                protectionDomain(archive, startupLoader)));
    }

    @Test
    void threadAdmissionUsesTheActualCallerOriginAndLoaderIdentity() throws Exception {
        Path modOrigin = Path.of(RuntimeClassOriginIndexTest.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        ClassLoader startupLoader = RuntimeClassOriginIndexTest.class.getClassLoader();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(modOrigin);
        index.recordStartupLoader(startupLoader, modOrigin);
        index.recordModOrigin(modOrigin);

        assertEquals(
                RuntimeClassOriginIndexTest.class.getName(),
                index.threadStartViolation(new Class<?>[] {RuntimeClassOriginIndexTest.class}));

        try (URLClassLoader secondLoader = new URLClassLoader(new java.net.URL[] {modOrigin.toUri().toURL()}, null)) {
            Class<?> sameNameFromSecondLoader = Class.forName(
                    RuntimeClassOriginIndexTest.class.getName(), false, secondLoader);
            assertEquals(RuntimeClassOriginIndexTest.class.getName(),
                    index.threadStartViolation(new Class<?>[] {sameNameFromSecondLoader}));
        }
    }

    @Test
    void exactMinecraftArchiveCallersRemainTrustedForThreadStarts() throws Exception {
        String classEntry = "dev/rsfabric/test/ModThreadTarget.class";
        Path minecraftOrigin = createArchive(
                classEntry,
                resourceBytes("/" + classEntry));
        try (URLClassLoader minecraftLoader = new URLClassLoader(
                new URL[] {minecraftOrigin.toUri().toURL()}, null)) {
            Class<?> caller = Class.forName("dev.rsfabric.test.ModThreadTarget", false, minecraftLoader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
            index.recordMinecraftOrigin(minecraftOrigin);
            index.recordStartupLoader(minecraftLoader, minecraftOrigin);

            assertNull(index.threadStartViolation(new Class<?>[] {caller}),
                    "a Minecraft-origin caller with an exact frozen archive entry and defining loader is trusted");
        }
    }

    @Test
    void incompleteModInventoryAdmitsOnlyVerifiedPendingSystemClasspathCallers() throws Exception {
        Path systemArchive = createArchive(
                "dev/rsfabric/test/ModThreadTarget.class",
                resourceBytes("/dev/rsfabric/test/ModThreadTarget.class"));
        try (URLClassLoader loader = new URLClassLoader(new URL[] {systemArchive.toUri().toURL()}, null)) {
            Class<?> caller = Class.forName("dev.rsfabric.test.ModThreadTarget", false, loader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
            index.recordSystemClasspathOrigin(systemArchive);
            index.recordClassPathOrigin(loader, systemArchive);

            assertNull(index.threadStartViolation(new Class<?>[] {caller}),
                    "an exact JVM classpath artifact may start its loader-managed worker before Mod discovery completes");

            index.recordModOrigin(systemArchive);
            assertEquals(caller.getName(), index.threadStartViolation(new Class<?>[] {caller}),
                    "an artifact known to be a Mod stays blocked while the inventory is incomplete");
        }

        Path loaderOnlyArchive = createArchive(
                "dev/rsfabric/test/ModThreadTarget.class",
                resourceBytes("/dev/rsfabric/test/ModThreadTarget.class"));
        try (URLClassLoader loader = new URLClassLoader(new URL[] {loaderOnlyArchive.toUri().toURL()}, null)) {
            Class<?> caller = Class.forName("dev.rsfabric.test.ModThreadTarget", false, loader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
            index.recordClassPathOrigin(loader, loaderOnlyArchive);
            assertEquals(caller.getName(), index.threadStartViolation(new Class<?>[] {caller}),
                    "a resolved Fabric classpath entry is not enough until it is tied to the frozen JVM classpath");
        }
    }

    @Test
    void platformLoaderCallersAreIdentifiedByLoaderIdentity() {
        Class<?> platformClass = javax.sql.DataSource.class;
        assertSame(ClassLoader.getPlatformClassLoader(), platformClass.getClassLoader());

        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        assertNull(index.threadStartViolation(new Class<?>[] {platformClass}));
        assertNull(index.trustedThreadStartCaller(new Class<?>[] {platformClass}));
    }

    @Test
    void bootstrapOnlyStacksAreAllowedWhileArchivedModShutdownTargetsRemainRejected() throws Exception {
        Class<?>[] jdkOnlyCallers = {Thread.class, String.class};
        assertTrue(RuntimeClassOriginIndex.hasOnlyBootstrapOrPlatformCallers(jdkOnlyCallers));
        assertNull(RuntimeClassOriginIndex.firstModOrUnknownCaller(List.of(), jdkOnlyCallers));

        Path minecraftOrigin = Path.of(getClass().getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        Path modOrigin = createArchive(
                "dev/rsfabric/test/ModThreadTarget.class",
                resourceBytes("/dev/rsfabric/test/ModThreadTarget.class"));
        try (URLClassLoader modLoader = new URLClassLoader(new URL[] {modOrigin.toUri().toURL()}, null)) {
            Class<?> modTargetClass = Class.forName("dev.rsfabric.test.ModThreadTarget", true, modLoader);
            Runnable modTarget = (Runnable) modTargetClass.getMethod("shutdownHookTarget").invoke(null);
            assertTrue(modTarget.getClass().isHidden());
            assertSame(modTargetClass, modTarget.getClass().getNestHost());

            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordClassPathOrigin(getClass().getClassLoader(), minecraftOrigin);
            index.recordModOrigin(minecraftOrigin);
            index.recordMinecraftOrigin(minecraftOrigin);
            index.recordClassPathOrigin(modLoader, modOrigin);
            index.recordModOrigin(modOrigin);
            List<RuntimeClassOriginIndex.PostStopArtifactOrigin> origins = index.postStopArtifactOriginsSnapshot();

            assertNull(RuntimeClassOriginIndex.firstModOrUnknownCaller(
                    origins, new Class<?>[] {Thread.class, getClass()}),
                    "a verified Minecraft artifact is non-Mod even if its path was also classified as a Mod");
            assertEquals(
                    "dev.rsfabric.test.ModThreadTarget",
                    RuntimeClassOriginIndex.firstModOrUnknownThreadTarget(origins, Thread.class, modTarget),
                    "JDK-started shutdown hooks retain the archived Mod target identity");
            assertNull(RuntimeClassOriginIndex.firstModOrUnknownThreadTarget(origins, Thread.class, null),
                    "an empty JDK cleanup thread target does not invent a Mod caller");
        }
    }

    @Test
    void infrastructureThreadTrustRemainsBoundToItsExactArtifactAndLoader() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        ClassLoader loader = getClass().getClassLoader();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordModOrigin(origin);
        index.recordInfrastructureSource(origin, loader);

        assertNull(index.threadStartViolation(new Class<?>[] {getClass()}));

        try (URLClassLoader otherLoader = new URLClassLoader(new URL[] {origin.toUri().toURL()}, null)) {
            Class<?> sameClassName = Class.forName(getClass().getName(), false, otherLoader);
            assertEquals(getClass().getName(), index.threadStartViolation(new Class<?>[] {sameClassName}));
        }
    }

    @Test
    void hiddenLambdaCallerUsesOnlyItsArchivedNestHostInTheActualCallerChain() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        ClassLoader startupLoader = getClass().getClassLoader();
        RuntimeClassOriginIndex trustedIndex = RuntimeClassOriginIndex.forTesting(8);
        trustedIndex.recordStartupOrigin(origin);
        trustedIndex.recordStartupLoader(startupLoader, origin);

        Runnable trustedLambda = () -> {};
        Class<?> hiddenLambdaClass = trustedLambda.getClass();
        assertTrue(hiddenLambdaClass.isHidden());
        assertSame(getClass(), hiddenLambdaClass.getNestHost());
        assertNull(trustedIndex.threadStartViolation(
                new Class<?>[] {hiddenLambdaClass, getClass()}),
                "a verified non-Mod lambda must be attributed to its archived host");
        assertEquals(
                getClass().getName(),
                trustedIndex.trustedThreadStartCaller(new Class<?>[] {hiddenLambdaClass, getClass()}));
        assertEquals(
                hiddenLambdaClass.getName(),
                trustedIndex.threadStartViolation(new Class<?>[] {hiddenLambdaClass}),
                "a hidden frame without its exact nest host in the call chain remains unknown");

        RuntimeClassOriginIndex modIndex = RuntimeClassOriginIndex.forTesting(8);
        modIndex.recordStartupOrigin(origin);
        modIndex.recordModOrigin(origin);
        modIndex.recordStartupLoader(startupLoader, origin);
        assertEquals(
                getClass().getName(),
                modIndex.threadStartViolation(new Class<?>[] {hiddenLambdaClass, getClass()}),
                "a Mod-origin lambda must remain attributed to its Mod host");
    }

    @Test
    void directLambdaMetafactoryCallersMustShareOneUniqueFrozenArtifact() throws Exception {
        String factoryEntry = "dev/rsfabric/frontend/observer/Phase8LambdaFactoryFixture.class";
        String lookupEntry = "dev/rsfabric/frontend/observer/Phase8LambdaLookupFixture.class";
        byte[] factoryBytes = resourceBytes("/" + factoryEntry);
        byte[] lookupBytes = resourceBytes("/" + lookupEntry);
        Path sameArtifact = createArchive(Map.of(factoryEntry, factoryBytes, lookupEntry, lookupBytes));
        try (URLClassLoader sameArtifactLoader = new URLClassLoader(
                new URL[] {sameArtifact.toUri().toURL()}, ClassLoader.getPlatformClassLoader())) {
            Class<?> caller = Class.forName("dev.rsfabric.frontend.observer.Phase8LambdaFactoryFixture", false,
                    sameArtifactLoader);
            Class<?> lookupHost = Class.forName("dev.rsfabric.frontend.observer.Phase8LambdaLookupFixture", false,
                    sameArtifactLoader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordStartupOrigin(sameArtifact);
            index.recordStartupLoader(sameArtifactLoader, sameArtifact);

            assertSame(sameArtifactLoader, caller.getClassLoader());
            assertSame(caller.getModule(), lookupHost.getModule());
            assertTrue(index.isTrustedDirectLambdaMetafactoryPair(caller, lookupHost));
            assertFrozenArtifactIds(index.nativeRuntimeDefinitionRulesSnapshot(), factoryEntry, lookupEntry, true);
        }

        Path factoryArtifact = createArchive(factoryEntry, factoryBytes);
        Path lookupArtifact = createArchive(lookupEntry, lookupBytes);
        try (URLClassLoader splitArtifactLoader = new URLClassLoader(
                new URL[] {factoryArtifact.toUri().toURL(), lookupArtifact.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> caller = Class.forName("dev.rsfabric.frontend.observer.Phase8LambdaFactoryFixture", false,
                    splitArtifactLoader);
            Class<?> lookupHost = Class.forName("dev.rsfabric.frontend.observer.Phase8LambdaLookupFixture", false,
                    splitArtifactLoader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordStartupOrigin(factoryArtifact);
            index.recordStartupOrigin(lookupArtifact);
            index.recordStartupLoader(splitArtifactLoader, factoryArtifact);
            index.recordStartupLoader(splitArtifactLoader, lookupArtifact);

            assertSame(splitArtifactLoader, caller.getClassLoader());
            assertSame(caller.getModule(), lookupHost.getModule());
            assertFalse(index.isTrustedDirectLambdaMetafactoryPair(caller, lookupHost),
                    "matching loader/module cannot let a caller borrow a Lookup from another artifact");
            assertFrozenArtifactIds(index.nativeRuntimeDefinitionRulesSnapshot(), factoryEntry, lookupEntry, false);
        }

        Path ambiguousPrimaryArtifact = createArchive(Map.of(factoryEntry, factoryBytes, lookupEntry, lookupBytes));
        Path duplicateFactoryArtifact = createArchive(factoryEntry, factoryBytes);
        try (URLClassLoader ambiguousLoader = new URLClassLoader(
                new URL[] {ambiguousPrimaryArtifact.toUri().toURL(), duplicateFactoryArtifact.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> caller = Class.forName("dev.rsfabric.frontend.observer.Phase8LambdaFactoryFixture", false,
                    ambiguousLoader);
            Class<?> lookupHost = Class.forName("dev.rsfabric.frontend.observer.Phase8LambdaLookupFixture", false,
                    ambiguousLoader);
            RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
            index.recordStartupOrigin(ambiguousPrimaryArtifact);
            index.recordStartupOrigin(duplicateFactoryArtifact);
            index.recordStartupLoader(ambiguousLoader, ambiguousPrimaryArtifact);
            index.recordStartupLoader(ambiguousLoader, duplicateFactoryArtifact);

            assertFalse(index.isTrustedDirectLambdaMetafactoryPair(caller, lookupHost),
                    "duplicate loader/name ownership is ambiguous even when the selected classes share one jar");
        }
    }

    private static void assertFrozenArtifactIds(
            Object[] snapshot, String factoryEntry, String lookupEntry, boolean sameArtifact) {
        String[] classNames = (String[]) snapshot[2];
        int[] artifactIds = (int[]) snapshot[4];
        Integer factoryId = null;
        Integer lookupId = null;
        for (int index = 0; index < classNames.length; ++index) {
            if (classNames[index].equals(factoryEntry.substring(0, factoryEntry.length() - ".class".length()))) {
                factoryId = artifactIds[index];
            }
            if (classNames[index].equals(lookupEntry.substring(0, lookupEntry.length() - ".class".length()))) {
                lookupId = artifactIds[index];
            }
        }
        assertTrue(factoryId != null && lookupId != null && factoryId > 0 && lookupId > 0);
        assertEquals(sameArtifact, factoryId.equals(lookupId));
    }

    @Test
    void observerArtifactIsTrustedWithoutHidingFollowingModFrames() throws Exception {
        Path observerOrigin = Path.of(RuntimeClassOriginIndex.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        Path modOrigin = Path.of(RuntimeClassOriginIndexTest.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        ClassLoader observerLoader = RuntimeClassOriginIndex.class.getClassLoader();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordInfrastructureSource(observerOrigin, observerLoader);
        index.recordModOrigin(modOrigin);

        assertEquals(
                RuntimeClassOriginIndexTest.class.getName(),
                index.threadStartViolation(new Class<?>[] {
                    RuntimeClassOriginIndex.class,
                    RuntimeClassOriginIndexTest.class
                }));
        assertEquals(
                RuntimeClassOriginIndexTest.class.getName(),
                index.threadStartViolation(new Class<?>[] {RuntimeClassOriginIndexTest.class}));
    }

    @Test
    void trustedStartupArtifactProvidesAnObservedThreadStartPositiveControl() throws Exception {
        Path observerOrigin = Path.of(RuntimeClassOriginIndex.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        Path startupOrigin = Path.of(RuntimeClassOriginIndexTest.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        ClassLoader loader = RuntimeClassOriginIndexTest.class.getClassLoader();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordInfrastructureSource(observerOrigin, RuntimeClassOriginIndex.class.getClassLoader());
        index.recordStartupOrigin(startupOrigin);
        index.recordStartupLoader(loader, startupOrigin);

        assertEquals(
                RuntimeClassOriginIndexTest.class.getName(),
                index.trustedThreadStartCaller(new Class<?>[] {
                    RuntimeClassOriginIndex.class,
                    RuntimeClassOriginIndexTest.class
                }));
        assertNull(index.trustedThreadStartCaller(new Class<?>[] {RuntimeClassOriginIndex.class}));
    }

    @Test
    void fabricLoaderDiscoveryUsesTheInstrumentationClassSnapshot() throws ClassNotFoundException {
        Class<?> fabricLoaderType = Class.forName(
                "net.fabricmc.loader.api.FabricLoader", false, getClass().getClassLoader());

        assertNull(RuntimeClassOriginIndex.findFabricLoaderType(
                new Class<?>[] {RuntimeClassOriginIndexTest.class}));
        assertSame(
                fabricLoaderType,
                RuntimeClassOriginIndex.findFabricLoaderType(new Class<?>[] {fabricLoaderType}));
    }

    @Test
    void systemInfrastructureSelectionIgnoresSameNamedNonSystemShadows() throws Exception {
        String className = RuntimeClassOriginIndexTest.class.getName();
        String classEntry = className.replace('.', '/') + ".class";
        Path archive = createArchive(classEntry, resourceBytes("/" + classEntry));
        try (URLClassLoader shadowLoader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
            Class<?> shadow = Class.forName(className, false, shadowLoader);
            Class<?> selected = RuntimeClassOriginIndex.selectSystemDefinedClass(
                    new Class<?>[] {shadow, RuntimeClassOriginIndexTest.class},
                    className,
                    RuntimeClassOriginIndexTest.class.getClassLoader());

            assertSame(RuntimeClassOriginIndexTest.class, selected);
        }
    }

    @Test
    void sameNamedNonSystemDefinitionCannotSubstituteForSystemInfrastructure() throws Exception {
        String className = RuntimeClassOriginIndexTest.class.getName();
        String classEntry = className.replace('.', '/') + ".class";
        Path archive = createArchive(classEntry, resourceBytes("/" + classEntry));
        try (URLClassLoader shadowLoader = new URLClassLoader(new URL[] {archive.toUri().toURL()}, null)) {
            Class<?> shadow = Class.forName(className, false, shadowLoader);

            assertThrows(
                    IllegalStateException.class,
                    () -> RuntimeClassOriginIndex.selectSystemDefinedClass(
                            new Class<?>[] {shadow}, className, RuntimeClassOriginIndexTest.class.getClassLoader()));
        }
    }

    private Path createArchive(String entryName) throws IOException {
        return createArchive(entryName, new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        for (int start = 0; start <= haystack.length - needle.length; ++start) {
            int matched = 0;
            while (matched < needle.length && haystack[start + matched] == needle[matched]) {
                matched++;
            }
            if (matched == needle.length) {
                return start;
            }
        }
        return -1;
    }

    private Path createArchive(String entryName, byte[] bytes) throws IOException {
        Path archive = temporaryDirectory.resolve("startup-mod-" + ARCHIVE_SEQUENCE.incrementAndGet() + ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            output.putNextEntry(new JarEntry(entryName));
            output.write(bytes);
            output.closeEntry();
        }
        return archive;
    }

    private Path createArchive(Map<String, byte[]> entries) throws IOException {
        Path archive = temporaryDirectory.resolve("startup-origins-" + ARCHIVE_SEQUENCE.incrementAndGet() + ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                output.putNextEntry(new JarEntry(entry.getKey()));
                output.write(entry.getValue());
                output.closeEntry();
            }
        }
        return archive;
    }

    private Path createModArchive(String modId, String classEntry) throws IOException {
        return createModArchive(modId, classEntry, resourceBytes("/" + classEntry));
    }

    private Path createModArchive(String modId, String classEntry, byte[] classBytes) throws IOException {
        Path archive = temporaryDirectory.resolve("lambda-host-mod-" + ARCHIVE_SEQUENCE.incrementAndGet() + ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            output.putNextEntry(new JarEntry(classEntry));
            output.write(classBytes);
            output.closeEntry();
            output.putNextEntry(new JarEntry("fabric.mod.json"));
            output.write(("{\"id\":\"" + modId + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return archive;
    }

    private Path createFabricLoaderArtifact(String modId) throws IOException {
        Path archive = temporaryDirectory.resolve("fabric-loader-" + ARCHIVE_SEQUENCE.incrementAndGet() + ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive))) {
            String hostEntry = "net/fabricmc/loader/impl/TestLambdaHost.class";
            output.putNextEntry(new JarEntry(hostEntry));
            output.write(resourceBytes("/" + hostEntry));
            output.closeEntry();
            output.putNextEntry(new JarEntry("net/fabricmc/loader/api/FabricLoader.class"));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            output.closeEntry();
            output.putNextEntry(new JarEntry("fabric.mod.json"));
            output.write(("{\"id\":\"" + modId + "\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            output.closeEntry();
        }
        return archive;
    }

    private Path createMultiReleaseArchive(String classEntry, byte[] classBytes) throws IOException {
        Path archive = temporaryDirectory.resolve("multi-release-lambda-host-"
                + ARCHIVE_SEQUENCE.incrementAndGet() + ".jar");
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().putValue("Manifest-Version", "1.0");
        manifest.getMainAttributes().putValue("Multi-Release", "true");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(archive), manifest)) {
            output.putNextEntry(new JarEntry(classEntry));
            output.write(classBytes);
            output.closeEntry();
            output.putNextEntry(new JarEntry("META-INF/versions/9/" + classEntry));
            output.write(classBytes);
            output.closeEntry();
        }
        return archive;
    }

    private static byte[] resourceBytes(String resourceName) throws IOException {
        try (InputStream input = RuntimeClassOriginIndexTest.class.getResourceAsStream(resourceName)) {
            if (input == null) {
                throw new IOException("test fixture class resource was not found: " + resourceName);
            }
            return input.readAllBytes();
        }
    }

    private static ProtectionDomain protectionDomain(Path archive, ClassLoader loader) throws IOException {
        URL location = archive.toUri().toURL();
        CodeSource codeSource = new CodeSource(location, (Certificate[]) null);
        return new ProtectionDomain(codeSource, null, loader, null);
    }
}
