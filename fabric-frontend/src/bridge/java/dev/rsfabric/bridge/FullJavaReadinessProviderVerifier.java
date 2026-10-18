package dev.rsfabric.bridge;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Provider;
import java.lang.annotation.Annotation;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Verifies that every build-registered readiness capability has its declared bridge provider. */
public final class FullJavaReadinessProviderVerifier {
    private FullJavaReadinessProviderVerifier() {}

    public static void verifyProviderClasses(
            Map<Capability, String> providers, ClassLoader classLoader, Path expectedCodeSource) {
        if (providers == null || classLoader == null || expectedCodeSource == null) {
            throw new IllegalArgumentException(
                    "readiness providers, class loader, and expected code source are required");
        }
        Path expectedLocation = normalizeCodeSource(expectedCodeSource);
        for (var registration : providers.entrySet()) {
            Class<?> providerClass;
            try {
                providerClass = Class.forName(registration.getValue(), false, classLoader);
            } catch (ClassNotFoundException exception) {
                throw new IllegalStateException(
                        "registered readiness provider is not on the launch classpath: "
                                + registration.getValue(),
                        exception);
            }
            var protectionDomain = providerClass.getProtectionDomain();
            var codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
            var location = codeSource == null ? null : codeSource.getLocation();
            if (location == null) {
                throw new IllegalStateException(
                        "registered readiness provider has no verifiable code source: "
                                + registration.getValue());
            }
            Path actualLocation;
            try {
                actualLocation = normalizeCodeSource(Path.of(location.toURI()));
            } catch (Exception exception) {
                throw new IllegalStateException(
                        "registered readiness provider has an invalid code source: "
                                + registration.getValue(),
                        exception);
            }
            if (!actualLocation.equals(expectedLocation)) {
                throw new IllegalStateException(
                        "registered readiness provider was loaded from an unexpected code source: "
                                + registration.getValue()
                                + " (expected "
                                + expectedLocation
                                + ", got "
                                + actualLocation
                                + ")");
            }
            Annotation provider = providerAnnotation(providerClass, classLoader);
            if (provider == null || !providerCapability(provider).equals(registration.getKey().name())) {
                throw new IllegalStateException(
                        "registered readiness provider annotation does not match capability "
                                + registration.getKey().configValue()
                                + ": "
                                + registration.getValue());
            }
            Class<?> evidenceProviderType;
            try {
                evidenceProviderType = Class.forName(
                        FullJavaReadinessProtocol.EvidenceProvider.class.getName(), false, classLoader);
            } catch (ClassNotFoundException exception) {
                throw new IllegalStateException("readiness EvidenceProvider contract is absent from the launch classpath", exception);
            }
            if (!evidenceProviderType.isAssignableFrom(providerClass)) {
                throw new IllegalStateException(
                        "registered readiness provider does not implement EvidenceProvider: "
                                + registration.getValue());
            }
            Object evidenceProvider;
            try {
                evidenceProvider = providerClass.getConstructor().newInstance();
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException(
                        "registered readiness provider needs a public no-argument constructor: "
                                + registration.getValue(),
                        exception);
            }
            Object capability;
            try {
                capability = evidenceProviderType.getMethod("capability").invoke(evidenceProvider);
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException(
                        "cannot inspect the registered readiness provider capability: "
                                + registration.getValue(),
                        exception);
            }
            if (!(capability instanceof Enum<?> value) || !value.name().equals(registration.getKey().name())) {
                throw new IllegalStateException(
                        "registered readiness provider instance does not match capability "
                                + registration.getKey().configValue()
                                + ": "
                                + registration.getValue());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Annotation providerAnnotation(Class<?> providerClass, ClassLoader classLoader) {
        try {
            Class<? extends Annotation> providerAnnotationClass =
                    (Class<? extends Annotation>) Class.forName(Provider.class.getName(), false, classLoader);
            return providerClass.getAnnotation(providerAnnotationClass);
        } catch (ClassNotFoundException exception) {
            throw new IllegalStateException("readiness provider annotation is absent from the launch classpath", exception);
        }
    }

    private static String providerCapability(Annotation provider) {
        try {
            Object value = provider.annotationType().getMethod("value").invoke(provider);
            if (value instanceof Enum<?> capability) {
                return capability.name();
            }
            throw new IllegalStateException("readiness provider annotation value is not an enum");
        } catch (ReflectiveOperationException exception) {
            throw new IllegalStateException("cannot read the readiness provider annotation", exception);
        }
    }

    static void verifyBridgeClasses(ClassLoader classLoader, Path expectedBridgeArtifact) {
        if (classLoader == null || expectedBridgeArtifact == null) {
            throw new IllegalArgumentException("launch class loader and bridge artifact are required");
        }
        try (var bridge = new JarFile(expectedBridgeArtifact.toFile(), false)) {
            Enumeration<JarEntry> entries = bridge.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String entryName = entry.getName();
                if (entry.isDirectory()
                        || !entryName.startsWith("dev/rsfabric/bridge/")
                        || !entryName.endsWith(".class")) {
                    continue;
                }
                String className =
                        entryName.substring(0, entryName.length() - ".class".length()).replace('/', '.');
                Class<?> loadedClass;
                try {
                    loadedClass = Class.forName(className, false, classLoader);
                } catch (ClassNotFoundException exception) {
                    throw new IllegalStateException(
                            "readiness bridge class is missing from the effective launch classpath: " + className,
                            exception);
                }
                FullJavaReadinessProtocol.verifyCodeSource(loadedClass, expectedBridgeArtifact);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("cannot inspect the readiness bridge artifact", exception);
        }
        URL registryResource = classLoader.getResource("full-java-readiness.properties");
        FullJavaReadinessProtocol.verifyRegistryResource(registryResource, expectedBridgeArtifact);
    }

    private static Path normalizeCodeSource(Path path) {
        try {
            return path.toRealPath();
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("readiness provider code source does not exist: " + path, exception);
        }
    }

    static URLClassLoader launchClassLoader(Path classpathManifest) throws IOException {
        String encodedClasspath = Files.readString(classpathManifest, StandardCharsets.UTF_8);
        if (encodedClasspath.isEmpty() || encodedClasspath.charAt(encodedClasspath.length() - 1) != '\0') {
            throw new IllegalArgumentException("launch classpath manifest is empty or unterminated");
        }
        var urls = new ArrayList<URL>();
        int entryStart = 0;
        for (int index = 0; index < encodedClasspath.length(); index++) {
            if (encodedClasspath.charAt(index) == '\0') {
                if (index == entryStart) {
                    throw new IllegalArgumentException("launch classpath manifest contains an empty entry");
                }
                urls.add(Path.of(encodedClasspath.substring(entryStart, index)).toUri().toURL());
                entryStart = index + 1;
            }
        }
        return new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }

    public static void main(String[] arguments) {
        if (arguments.length != 2) {
            throw new IllegalArgumentException(
                    "provider verification requires the bridge artifact and launch classpath manifest");
        }
        Path expectedBridgeArtifact = Path.of(arguments[0]);
        FullJavaReadinessProtocol.verifyCodeSource(
                FullJavaReadinessProtocol.class, expectedBridgeArtifact);
        FullJavaReadinessProtocol.verifyCodeSource(
                FullJavaReadinessProviderVerifier.class, expectedBridgeArtifact);
        Map<Capability, String> providers =
                FullJavaReadinessProtocol.registeredProviderRegistry(expectedBridgeArtifact);
        try (var launchClassLoader = launchClassLoader(Path.of(arguments[1]))) {
            verifyBridgeClasses(launchClassLoader, expectedBridgeArtifact);
            verifyProviderClasses(providers, launchClassLoader, expectedBridgeArtifact);
        } catch (IOException exception) {
            throw new IllegalStateException("cannot create the verified launch class loader", exception);
        }
        System.out.println("RS_FABRIC_READINESS_PROVIDER_REGISTRY_OK count=" + providers.size());
    }
}
