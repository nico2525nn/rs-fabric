package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Provider;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FullJavaReadinessProtocolTest {
    @Test
    void sharedContractFixtureMatchesTheJavaProtocolTypes() throws Exception {
        Properties fixture = loadFixture();

        assertEquals(
                fixture.getProperty("legacy.version"),
                FullJavaReadinessProtocol.Version.LEGACY_V1.configValue());
        assertEquals(
                fixture.getProperty("authenticated.version"),
                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2.configValue());
        assertEquals(
                Arrays.stream(fixture.getProperty("authenticated.capabilities").split(","))
                        .map(FullJavaReadinessProtocol.Capability::parse)
                        .toList(),
                FullJavaReadinessProtocol.AUTHENTICATED_V2_REQUIRED_CAPABILITIES);
        var providerRegistry =
                FullJavaReadinessProtocol.parseProviderRegistry(
                        fixture.getProperty("authenticated.providers"));
        URL registryResource = FullJavaReadinessProtocol.class.getResource("/full-java-readiness.properties");
        assertNotNull(registryResource);
        assertEquals(
                providerRegistry,
                FullJavaReadinessProtocol.registeredProviderRegistry(
                        FullJavaReadinessProtocol.registryResourceCodeSource(registryResource)));
        assertEquals(
                List.of(
                        Capability.SESSION_PATH,
                        Capability.EFFECTIVE_PROPERTIES,
                        Capability.AUTHENTICATED_BIND,
                        Capability.SERVER_SETUP),
                List.copyOf(providerRegistry.keySet()));
        for (var registration : providerRegistry.entrySet()) {
            Class<?> providerClass =
                    Class.forName(
                            registration.getValue(),
                            false,
                            FullJavaReadinessProtocolTest.class.getClassLoader());
            var providerAnnotation =
                    providerClass.getAnnotation(FullJavaReadinessProtocol.Provider.class);
            assertNotNull(providerAnnotation);
            assertEquals(registration.getKey(), providerAnnotation.value());
        }
        assertEquals(
                fixture.getProperty("authenticated.magic.hex"),
                hex(FullJavaReadinessProtocol.authenticatedV2Magic()));
        String recordOrder =
                FullJavaReadinessProtocol.AUTHENTICATED_V2_RECORD_ORDER.stream()
                        .map(record -> Character.toString((char) record.wireByte()))
                        .reduce((left, right) -> left + "," + right)
                        .orElseThrow()
                        + "|"
                        + (char) FullJavaReadinessProtocol.Record.STARTUP_STOP_REQUESTED.wireByte();
        assertEquals(fixture.getProperty("authenticated.record-order"), recordOrder);
        assertEquals(
                Integer.toString(FullJavaReadinessProtocol.AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES),
                fixture.getProperty("authenticated.properties-payload-bytes"));
        assertEquals(
                Integer.toString(FullJavaReadinessProtocol.AUTHENTICATED_V2_BIND_PAYLOAD_BYTES),
                fixture.getProperty("authenticated.bind-payload-bytes"));
    }

    @Test
    void legacyProtocolRemainsValidAndAuthenticatedV2FailsClosedWithoutEveryProvider() {
        FullJavaReadinessProtocol.validate(
                FullJavaReadinessProtocol.Version.LEGACY_V1, List.of(), List.of());

        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.validate(
                                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2,
                                List.of(),
                                List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.validate(
                                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2,
                                FullJavaReadinessProtocol.AUTHENTICATED_V2_REQUIRED_CAPABILITIES,
                                List.of(Capability.SESSION_PATH)));
    }

    @Test
    void authenticatedV2NeedsEveryRequiredCapabilityAndRejectsDuplicates() {
        var required = FullJavaReadinessProtocol.AUTHENTICATED_V2_REQUIRED_CAPABILITIES;
        FullJavaReadinessProtocol.validate(
                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2, required, required);

        var incomplete = new ArrayList<>(required);
        incomplete.remove(FullJavaReadinessProtocol.Capability.SERVER_SETUP);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.validate(
                                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2,
                                incomplete,
                                required));

        var duplicate = new ArrayList<>(required);
        duplicate.add(required.get(0));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.validate(
                                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2,
                                duplicate,
                                required));
    }

    @Test
    void authenticatedV2RejectsNullProtocolInputs() {
        assertThrows(
                IllegalArgumentException.class,
                () -> FullJavaReadinessProtocol.validate(null, List.of(), List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.validate(
                                FullJavaReadinessProtocol.Version.LEGACY_V1, null, List.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.validate(
                                FullJavaReadinessProtocol.Version.AUTHENTICATED_V2,
                                List.of(),
                                null));
    }

    @Test
    void providerRegistryRejectsMalformedAndDuplicateEntries() {
        assertThrows(
                IllegalArgumentException.class,
                () -> FullJavaReadinessProtocol.parseProviderRegistry("session-path="));
        assertThrows(
                IllegalArgumentException.class,
                () -> FullJavaReadinessProtocol.parseProviderRegistry("session-path=invalid class"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.parseProviderRegistry(
                                "session-path=example.SessionProvider,session-path=example.OtherProvider"));
    }

    @Test
    void providerVerifierAcceptsMatchingAndRejectsMissingOrMismatchedAnnotations() throws Exception {
        Path expectedCodeSource = codeSourceOf(MatchingSessionPathProvider.class);
        FullJavaReadinessProviderVerifier.verifyProviderClasses(
                java.util.Map.of(Capability.SESSION_PATH, MatchingSessionPathProvider.class.getName()),
                getClass().getClassLoader(),
                expectedCodeSource);
        assertThrows(
                IllegalStateException.class,
                () ->
                        FullJavaReadinessProviderVerifier.verifyProviderClasses(
                                java.util.Map.of(
                                        Capability.SESSION_PATH,
                                        MismatchedEffectivePropertiesProvider.class.getName()),
                                getClass().getClassLoader(),
                                expectedCodeSource));
        assertThrows(
                IllegalStateException.class,
                () ->
                        FullJavaReadinessProviderVerifier.verifyProviderClasses(
                                java.util.Map.of(
                                        Capability.SESSION_PATH,
                                        UnannotatedReadinessProvider.class.getName()),
                                getClass().getClassLoader(),
                                expectedCodeSource));
    }

    @Test
    void providerVerifierRejectsSameNamedProviderShadowedByEarlierClasspathEntry(
            @TempDir Path shadowClasspathEntry) throws Exception {
        String providerName = MatchingSessionPathProvider.class.getName();
        Path shadowedClass = shadowClasspathEntry.resolve(providerName.replace('.', '/') + ".class");
        Files.createDirectories(shadowedClass.getParent());
        try (var providerBytecode = MatchingSessionPathProvider.class.getResourceAsStream(
                "/" + providerName.replace('.', '/') + ".class")) {
            assertNotNull(providerBytecode);
            Files.copy(providerBytecode, shadowedClass);
        }

        try (var classLoader = new ShadowFirstProviderClassLoader(
                shadowClasspathEntry.toUri().toURL(),
                getClass().getClassLoader(),
                providerName)) {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            FullJavaReadinessProviderVerifier.verifyProviderClasses(
                                    java.util.Map.of(Capability.SESSION_PATH, providerName),
                                    classLoader,
                                    codeSourceOf(MatchingSessionPathProvider.class)));
        }
    }

    @Test
    void providerVerifierRejectsProviderFromManifestExpandedClasspathEntry(@TempDir Path directory)
            throws Exception {
        String providerName = MatchingSessionPathProvider.class.getName();
        Path shadowJar = directory.resolve("manifest-shadow-provider.jar");
        writeJar(
                shadowJar,
                new Manifest(),
                Map.of(providerName.replace('.', '/') + ".class", providerBytecode()));
        Path launcherJar = directory.resolve("launch-entry.jar");
        Manifest launcherManifest = new Manifest();
        launcherManifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        launcherManifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, shadowJar.getFileName().toString());
        writeJar(launcherJar, launcherManifest, Map.of());

        Path classpathManifest = writeClasspathManifest(
                directory,
                launcherJar,
                codeSourceOf(FullJavaReadinessProtocol.class),
                codeSourceOf(MatchingSessionPathProvider.class));
        try (var classLoader = FullJavaReadinessProviderVerifier.launchClassLoader(classpathManifest)) {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            FullJavaReadinessProviderVerifier.verifyProviderClasses(
                                    java.util.Map.of(Capability.SESSION_PATH, providerName),
                                    classLoader,
                                    codeSourceOf(MatchingSessionPathProvider.class)));
        }
    }

    @Test
    void providerVerifierRejectsManifestShadowRelativeToSymlinkClasspathEntry(@TempDir Path directory)
            throws Exception {
        String providerName = MatchingSessionPathProvider.class.getName();
        Path storedJars = Files.createDirectories(directory.resolve("stored-jars"));
        Path symlinkClasspath = Files.createDirectories(directory.resolve("classpath-link"));
        Path launcherJar = storedJars.resolve("launch-entry.jar");
        Manifest launcherManifest = new Manifest();
        launcherManifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        launcherManifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, "manifest-shadow-provider.jar");
        writeJar(launcherJar, launcherManifest, Map.of());

        Path shadowJar = symlinkClasspath.resolve("manifest-shadow-provider.jar");
        writeJar(
                shadowJar,
                new Manifest(),
                Map.of(providerName.replace('.', '/') + ".class", providerBytecode()));
        Path symlinkEntry = symlinkClasspath.resolve("launch-entry.jar");
        Files.createSymbolicLink(symlinkEntry, launcherJar);

        Path classpathManifest = writeClasspathManifest(
                directory,
                symlinkEntry,
                codeSourceOf(FullJavaReadinessProtocol.class),
                codeSourceOf(MatchingSessionPathProvider.class));
        try (var classLoader = FullJavaReadinessProviderVerifier.launchClassLoader(classpathManifest)) {
            Class<?> shadowed = Class.forName(providerName, false, classLoader);
            assertEquals(shadowJar.toRealPath(), codeSourceOf(shadowed));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            FullJavaReadinessProviderVerifier.verifyProviderClasses(
                                    Map.of(Capability.SESSION_PATH, providerName),
                                    classLoader,
                                    codeSourceOf(MatchingSessionPathProvider.class)));
        }
    }

    @Test
    void providerVerifierRejectsMultiReleaseJarShadowForJava17(@TempDir Path directory) throws Exception {
        String providerName = MatchingSessionPathProvider.class.getName();
        Path multiReleaseJar = directory.resolve("multi-release-shadow.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Multi-Release", "true");
        String versionedClass =
                "META-INF/versions/17/" + providerName.replace('.', '/') + ".class";
        writeJar(multiReleaseJar, manifest, Map.of(versionedClass, providerBytecode()));

        Path classpathManifest = writeClasspathManifest(
                directory,
                multiReleaseJar,
                codeSourceOf(FullJavaReadinessProtocol.class),
                codeSourceOf(MatchingSessionPathProvider.class));
        try (var classLoader = FullJavaReadinessProviderVerifier.launchClassLoader(classpathManifest)) {
            Class<?> shadowed = Class.forName(providerName, false, classLoader);
            assertEquals(multiReleaseJar.toRealPath(), codeSourceOf(shadowed));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            FullJavaReadinessProviderVerifier.verifyProviderClasses(
                                    java.util.Map.of(Capability.SESSION_PATH, providerName),
                                    classLoader,
                                    codeSourceOf(MatchingSessionPathProvider.class)));
        }
    }

    @Test
    void trustedVerifierRejectsManifestExpandedShadowOfItsOwnClass(@TempDir Path directory) throws Exception {
        Path bridgeArtifact = writeBridgeArtifact(directory);
        Path shadowJar = directory.resolve("manifest-shadow-verifier.jar");
        String verifierClass =
                "dev/rsfabric/bridge/FullJavaReadinessProviderVerifier.class";
        writeJar(shadowJar, new Manifest(), Map.of(verifierClass, readJarEntry(bridgeArtifact, verifierClass)));
        Path launcherJar = directory.resolve("manifest-verifier-launcher.jar");
        Manifest launcherManifest = new Manifest();
        launcherManifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, shadowJar.getFileName().toString());
        writeJar(launcherJar, launcherManifest, Map.of());

        Path classpathManifest = writeClasspathManifest(directory, launcherJar, bridgeArtifact);
        try (var classLoader = FullJavaReadinessProviderVerifier.launchClassLoader(classpathManifest)) {
            assertThrows(
                    IllegalStateException.class,
                    () -> FullJavaReadinessProviderVerifier.verifyBridgeClasses(classLoader, bridgeArtifact));
        }
    }

    @Test
    void trustedVerifierRejectsMultiReleaseShadowOfItsOwnClassOnJava17(@TempDir Path directory)
            throws Exception {
        Path bridgeArtifact = writeBridgeArtifact(directory);
        Path shadowJar = directory.resolve("multi-release-shadow-verifier.jar");
        Manifest shadowManifest = new Manifest();
        shadowManifest.getMainAttributes().putValue("Multi-Release", "true");
        String verifierClass =
                "dev/rsfabric/bridge/FullJavaReadinessProviderVerifier.class";
        writeJar(
                shadowJar,
                shadowManifest,
                Map.of(
                        "META-INF/versions/17/" + verifierClass,
                        readJarEntry(bridgeArtifact, verifierClass)));

        Path classpathManifest = writeClasspathManifest(directory, shadowJar, bridgeArtifact);
        try (var classLoader = FullJavaReadinessProviderVerifier.launchClassLoader(classpathManifest)) {
            assertThrows(
                    IllegalStateException.class,
                    () -> FullJavaReadinessProviderVerifier.verifyBridgeClasses(classLoader, bridgeArtifact));
        }
    }

    @Test
    void trustedVerifierRejectsManifestExpandedRegistryResourceShadow(@TempDir Path directory)
            throws Exception {
        Path bridgeArtifact = writeBridgeArtifact(directory);
        Path shadowJar = directory.resolve("manifest-shadow-registry.jar");
        writeJar(
                shadowJar,
                new Manifest(),
                java.util.Map.of("full-java-readiness.properties", "authenticated.providers=\n".getBytes(StandardCharsets.ISO_8859_1)));
        Path launcherJar = directory.resolve("manifest-registry-launcher.jar");
        Manifest launcherManifest = new Manifest();
        launcherManifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, shadowJar.getFileName().toString());
        writeJar(launcherJar, launcherManifest, Map.of());

        Path classpathManifest = writeClasspathManifest(directory, launcherJar, bridgeArtifact);
        try (var classLoader = FullJavaReadinessProviderVerifier.launchClassLoader(classpathManifest)) {
            assertThrows(
                    IllegalStateException.class,
                    () -> FullJavaReadinessProviderVerifier.verifyBridgeClasses(classLoader, bridgeArtifact));
        }
    }

    @Test
    void registryVerifierRejectsSameNamedResourceFromEarlierClasspathEntry(
            @TempDir Path shadowClasspathEntry) throws Exception {
        Path shadowedResource = shadowClasspathEntry.resolve("full-java-readiness.properties");
        Files.writeString(shadowedResource, "authenticated.providers=\n", StandardCharsets.ISO_8859_1);
        URL expectedResource = FullJavaReadinessProtocol.class.getResource("/full-java-readiness.properties");
        assertNotNull(expectedResource);

        try (var classLoader = new ShadowFirstResourceClassLoader(
                shadowClasspathEntry.toUri().toURL(), getClass().getClassLoader())) {
            URL resolvedResource = classLoader.getResource("full-java-readiness.properties");
            assertNotNull(resolvedResource);
            assertThrows(
                    IllegalStateException.class,
                    () -> FullJavaReadinessProtocol.verifyRegistryResource(
                            resolvedResource,
                            FullJavaReadinessProtocol.registryResourceCodeSource(expectedResource)));
        }
    }

    private static Path codeSourceOf(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
    }

    private static Path codeSourceOf(URL resource) throws Exception {
        return FullJavaReadinessProtocol.registryResourceCodeSource(resource);
    }

    private static Path writeClasspathManifest(Path directory, Path... entries) throws Exception {
        Path manifest = directory.resolve("launch-classpath.bin");
        String encoded =
                Arrays.stream(entries)
                                .map(Path::toAbsolutePath)
                                .map(Path::toString)
                                .reduce((left, right) -> left + '\0' + right)
                                .orElseThrow()
                        + '\0';
        Files.writeString(manifest, encoded, StandardCharsets.UTF_8);
        return manifest;
    }

    private static byte[] providerBytecode() throws Exception {
        try (var stream = MatchingSessionPathProvider.class.getResourceAsStream(
                "/" + MatchingSessionPathProvider.class.getName().replace('.', '/') + ".class")) {
            assertNotNull(stream);
            return stream.readAllBytes();
        }
    }

    private static void writeJar(Path jarPath, Manifest manifest, java.util.Map<String, byte[]> entries)
            throws Exception {
        manifest.getMainAttributes().putIfAbsent(Attributes.Name.MANIFEST_VERSION, "1.0");
        try (var jar = new JarOutputStream(Files.newOutputStream(jarPath), manifest)) {
            for (var entry : entries.entrySet()) {
                jar.putNextEntry(new JarEntry(entry.getKey()));
                jar.write(entry.getValue());
                jar.closeEntry();
            }
        }
    }

    private static Path writeBridgeArtifact(Path directory) throws Exception {
        Path bridgeClasses = codeSourceOf(FullJavaReadinessProtocol.class);
        Path packageDirectory = bridgeClasses.resolve("dev/rsfabric/bridge");
        var bridgeEntries = new java.util.LinkedHashMap<String, byte[]>();
        Path verifierClass = packageDirectory.resolve("FullJavaReadinessProviderVerifier.class");
        bridgeEntries.put("dev/rsfabric/bridge/FullJavaReadinessProviderVerifier.class", Files.readAllBytes(verifierClass));
        try (var paths = Files.walk(packageDirectory)) {
            for (Path path : paths.filter(Files::isRegularFile).sorted().toList()) {
                String entryName = bridgeClasses.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
                bridgeEntries.putIfAbsent(entryName, Files.readAllBytes(path));
            }
        }
        URL registryResource = FullJavaReadinessProtocol.class.getResource("/full-java-readiness.properties");
        assertNotNull(registryResource);
        try (var stream = registryResource.openStream()) {
            bridgeEntries.put("full-java-readiness.properties", stream.readAllBytes());
        }
        Path bridgeArtifact = directory.resolve("expected-readiness-bridge.jar");
        writeJar(bridgeArtifact, new Manifest(), bridgeEntries);
        return bridgeArtifact;
    }

    private static byte[] readJarEntry(Path jarPath, String entryName) throws Exception {
        try (var jar = new java.util.jar.JarFile(jarPath.toFile())) {
            var entry = jar.getJarEntry(entryName);
            assertNotNull(entry);
            try (var stream = jar.getInputStream(entry)) {
                return stream.readAllBytes();
            }
        }
    }

    private static final class ShadowFirstProviderClassLoader extends URLClassLoader {
        private final String shadowedClassName;

        private ShadowFirstProviderClassLoader(
                URL shadowClasspathEntry, ClassLoader parent, String shadowedClassName) {
            super(new URL[] {shadowClasspathEntry}, parent);
            this.shadowedClassName = shadowedClassName;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && shadowedClassName.equals(name)) {
                    loaded = findClass(name);
                }
                if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }

    private static final class ShadowFirstResourceClassLoader extends URLClassLoader {
        private ShadowFirstResourceClassLoader(URL shadowClasspathEntry, ClassLoader parent) {
            super(new URL[] {shadowClasspathEntry}, parent);
        }

        @Override
        public URL getResource(String name) {
            URL shadowed = findResource(name);
            return shadowed == null ? super.getResource(name) : shadowed;
        }
    }

    @Provider(Capability.SESSION_PATH)
    public static final class MatchingSessionPathProvider implements FullJavaReadinessProtocol.EvidenceProvider {
        public MatchingSessionPathProvider() {}

        @Override
        public Capability capability() {
            return Capability.SESSION_PATH;
        }
    }

    @Provider(Capability.EFFECTIVE_PROPERTIES)
    public static final class MismatchedEffectivePropertiesProvider
            implements FullJavaReadinessProtocol.EvidenceProvider {
        public MismatchedEffectivePropertiesProvider() {}

        @Override
        public Capability capability() {
            return Capability.EFFECTIVE_PROPERTIES;
        }
    }

    public static final class UnannotatedReadinessProvider implements FullJavaReadinessProtocol.EvidenceProvider {
        public UnannotatedReadinessProvider() {}

        @Override
        public Capability capability() {
            return Capability.SESSION_PATH;
        }
    }

    @Test
    void authenticatedV2PayloadEncodersMatchSharedGoldenVectors() throws Exception {
        Properties fixture = loadFixture();
        byte[] propertiesPayload =
                FullJavaReadinessProtocol.encodeAuthenticatedV2PropertiesPayload(
                        decodeHex(fixture.getProperty(
                                "authenticated.properties.vector.loaded-digest.hex")),
                        decodeHex(fixture.getProperty(
                                "authenticated.properties.vector.raw-digest.hex")));
        assertEquals(
                fixture.getProperty("authenticated.properties.vector.payload.hex"),
                hex(propertiesPayload));
        assertEquals(
                fixture.getProperty("authenticated.properties.vector.record.hex"),
                hex(record(FullJavaReadinessProtocol.Record.EFFECTIVE_PROPERTIES, propertiesPayload)));
        byte[] ipv4Payload =
                FullJavaReadinessProtocol.encodeAuthenticatedV2BindPayload(
                        4,
                        25565,
                        new byte[] {127, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0},
                        1);
        assertEquals(
                fixture.getProperty("authenticated.bind.vector.ipv4-loopback.hex"),
                hex(ipv4Payload));
        assertEquals(
                fixture.getProperty("authenticated.bind.vector.ipv4-loopback.record.hex"),
                hex(record(FullJavaReadinessProtocol.Record.AUTHENTICATED_BIND, ipv4Payload)));
        byte[] ipv6Payload =
                FullJavaReadinessProtocol.encodeAuthenticatedV2BindPayload(
                        6,
                        25565,
                        new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1},
                        1);
        assertEquals(
                fixture.getProperty("authenticated.bind.vector.ipv6-loopback.hex"),
                hex(ipv6Payload));
        assertEquals(
                fixture.getProperty("authenticated.bind.vector.ipv6-loopback.record.hex"),
                hex(record(FullJavaReadinessProtocol.Record.AUTHENTICATED_BIND, ipv6Payload)));
        byte[] mappedIpv6Payload =
                FullJavaReadinessProtocol.encodeAuthenticatedV2BindPayload(
                        6,
                        25565,
                        new byte[] {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff,
                            (byte) 192, 0, 2, 1},
                        1);
        assertEquals(
                fixture.getProperty("authenticated.bind.vector.ipv4-mapped-ipv6.hex"),
                hex(mappedIpv6Payload));
        assertEquals(
                fixture.getProperty("authenticated.bind.vector.ipv4-mapped-ipv6.record.hex"),
                hex(record(FullJavaReadinessProtocol.Record.AUTHENTICATED_BIND, mappedIpv6Payload)));
    }

    @Test
    void authenticatedV2BindEncodingRejectsInvalidAddressRepresentations() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.encodeAuthenticatedV2BindPayload(
                                5, 25565, new byte[16], 1));
        byte[] nonCanonicalIpv4 = new byte[16];
        nonCanonicalIpv4[4] = 1;
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        FullJavaReadinessProtocol.encodeAuthenticatedV2BindPayload(
                                4, 25565, nonCanonicalIpv4, 1));
    }

    private static Properties loadFixture() throws Exception {
        try (InputStream stream =
                        FullJavaReadinessProtocolTest.class.getResourceAsStream(
                                "/full-java-readiness.properties")) {
            if (stream == null) {
                throw new IllegalStateException("shared readiness protocol fixture is missing");
            }
            Properties properties = new Properties();
            properties.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
            return properties;
        }
    }

    private static String hex(byte[] bytes) {
        var output = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            output.append(String.format("%02x", value));
        }
        return output.toString();
    }

    private static byte[] decodeHex(String value) {
        if ((value.length() & 1) != 0) {
            throw new IllegalArgumentException("hex value must have an even number of characters");
        }
        byte[] bytes = new byte[value.length() / 2];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) Integer.parseInt(value.substring(index * 2, index * 2 + 2), 16);
        }
        return bytes;
    }

    private static byte[] record(FullJavaReadinessProtocol.Record type, byte[] payload) {
        byte[] bytes = new byte[payload.length + 1];
        bytes[0] = type.wireByte();
        System.arraycopy(payload, 0, bytes, 1, payload.length);
        return bytes;
    }
}
