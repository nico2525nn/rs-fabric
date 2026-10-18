package dev.rsfabric.bridge;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceProvider;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Loads only manifest-registered providers from the attested bridge artifact. */
public final class FullJavaReadinessProviderRuntime {
    private FullJavaReadinessProviderRuntime() {}

    public static Map<Capability, EvidenceProvider> loadRegisteredProviders(ClassLoader classLoader) {
        if (classLoader == null) {
            throw new IllegalArgumentException("readiness provider class loader is required");
        }
        Path bridgeArtifact = bridgeArtifact();
        Map<Capability, String> registrations =
                FullJavaReadinessProtocol.registeredProviderRegistry(bridgeArtifact);
        FullJavaReadinessProviderVerifier.verifyProviderClasses(registrations, classLoader, bridgeArtifact);

        var providers = new LinkedHashMap<Capability, EvidenceProvider>();
        for (var registration : registrations.entrySet()) {
            try {
                Class<?> providerClass = Class.forName(registration.getValue(), true, classLoader);
                EvidenceProvider provider = providerClass.asSubclass(EvidenceProvider.class)
                        .getConstructor()
                        .newInstance();
                if (provider.capability() != registration.getKey()) {
                    throw new IllegalStateException(
                            "readiness provider instance does not match capability "
                                    + registration.getKey().configValue());
                }
                if (providers.putIfAbsent(registration.getKey(), provider) != null) {
                    throw new IllegalStateException(
                            "duplicate readiness provider instance for " + registration.getKey().configValue());
                }
            } catch (ReflectiveOperationException exception) {
                throw new IllegalStateException(
                        "cannot instantiate registered readiness provider: " + registration.getValue(), exception);
            }
        }
        return Map.copyOf(providers);
    }

    private static Path bridgeArtifact() {
        var protectionDomain = FullJavaReadinessProviderRuntime.class.getProtectionDomain();
        var codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        var location = codeSource == null ? null : codeSource.getLocation();
        if (location == null) {
            throw new IllegalStateException("readiness runtime has no verifiable bridge code source");
        }
        try {
            return Path.of(location.toURI());
        } catch (URISyntaxException exception) {
            throw new IllegalStateException("readiness runtime has an invalid bridge code source", exception);
        }
    }
}
