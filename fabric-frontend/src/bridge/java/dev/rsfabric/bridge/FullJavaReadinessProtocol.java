package dev.rsfabric.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.net.InetAddress;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/** Stable, versioned contract shared by the Rust supervisor and Java evidence providers. */
public final class FullJavaReadinessProtocol {
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface Provider {
        Capability value();
    }

    /** Implemented by each compiled provider registered in the shared readiness manifest. */
    public interface EvidenceProvider {
        Capability capability();
    }

    /** Narrow evidence channel exposed to providers after the runtime verifies their artifact. */
    public interface EvidenceSink {
        void sessionHookInstalled();

        void sessionPathRedirected();

        /** Stages a verified receipt for the existing V2 C record, which is flushed after R. */
        void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest);

        /** Emits B only after JNI has verified the channel's live kernel listener. */
        void authenticatedBind(Object channel, InetAddress requestedAddress, int requestedPort);

        /** Emits one terminal D or S record after Minecraft's pinned setupServer returns. */
        void serverSetup(boolean started);
    }

    /** Session/path capability callbacks are invoked only after the agent verifies each boundary. */
    public interface SessionPathEvidenceProvider extends EvidenceProvider {
        void attach(EvidenceSink sink);

        void reportVerifiedHookInstallation();

        void reportVerifiedSessionPath();
    }

    /** Reports the effective properties map observed by Minecraft's pinned loader. */
    public interface EffectivePropertiesEvidenceProvider extends EvidenceProvider {
        void attach(EvidenceSink sink);

        void reportVerifiedEffectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest);
    }

    /** Reports the exact server channel captured after Minecraft's pinned bind call returns. */
    public interface AuthenticatedBindEvidenceProvider extends EvidenceProvider {
        void attach(EvidenceSink sink);

        void reportVerifiedAuthenticatedBind(Object channel, InetAddress requestedAddress, int requestedPort);
    }

    /** Reports the return value of the exact MinecraftDedicatedServer.setupServer invocation. */
    public interface ServerSetupEvidenceProvider extends EvidenceProvider {
        void attach(EvidenceSink sink);

        void reportVerifiedServerSetup(boolean started);
    }

    public enum Version {
        LEGACY_V1("legacy-v1"),
        AUTHENTICATED_V2("authenticated-v2");

        private final String configValue;

        Version(String configValue) {
            this.configValue = configValue;
        }

        public String configValue() {
            return configValue;
        }

        public static Version parse(String value) {
            for (Version version : values()) {
                if (version.configValue.equals(value)) {
                    return version;
                }
            }
            throw new IllegalArgumentException("unknown FullJava readiness protocol: " + value);
        }
    }

    public enum Capability {
        SESSION_PATH("session-path"),
        EFFECTIVE_PROPERTIES("effective-properties"),
        AUTHENTICATED_BIND("authenticated-bind"),
        SERVER_SETUP("server-setup");

        private final String configValue;

        Capability(String configValue) {
            this.configValue = configValue;
        }

        public String configValue() {
            return configValue;
        }

        public static Capability parse(String value) {
            for (Capability capability : values()) {
                if (capability.configValue.equals(value)) {
                    return capability;
                }
            }
            throw new IllegalArgumentException("unknown FullJava readiness capability: " + value);
        }
    }

    public enum Record {
        SESSION_HOOK('H'),
        SESSION_PATH('R'),
        EFFECTIVE_PROPERTIES('C'),
        AUTHENTICATED_BIND('B'),
        SERVER_SETUP('D'),
        STARTUP_STOP_REQUESTED('S');

        private final byte wireByte;

        Record(char wireByte) {
            this.wireByte = (byte) wireByte;
        }

        public byte wireByte() {
            return wireByte;
        }
    }

    private static final byte[] AUTHENTICATED_V2_MAGIC = {'R', 'S', 'F', 'R', 2};
    public static final int AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES = 128;
    public static final int AUTHENTICATED_V2_BIND_PAYLOAD_BYTES = 27;
    public static final List<Record> AUTHENTICATED_V2_RECORD_ORDER =
            List.of(
                    Record.SESSION_HOOK,
                    Record.SESSION_PATH,
                    Record.EFFECTIVE_PROPERTIES,
                    Record.AUTHENTICATED_BIND,
                    Record.SERVER_SETUP);

    public static byte[] authenticatedV2Magic() {
        return AUTHENTICATED_V2_MAGIC.clone();
    }

    public static final List<Capability> AUTHENTICATED_V2_REQUIRED_CAPABILITIES =
            List.of(
                    Capability.SESSION_PATH,
                    Capability.EFFECTIVE_PROPERTIES,
                    Capability.AUTHENTICATED_BIND,
                    Capability.SERVER_SETUP);

    public static Map<Capability, String> parseProviderRegistry(String value) {
        Objects.requireNonNull(value, "registered readiness capabilities are required");
        if (value.isEmpty()) {
            return Map.of();
        }
        var providers = new LinkedHashMap<Capability, String>();
        for (String entry : value.split(",", -1)) {
            String[] fields = entry.split("=", -1);
            if (fields.length != 2
                    || !fields[1].matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) {
                throw new IllegalArgumentException("readiness provider registration must be capability=class: " + entry);
            }
            Capability capability = Capability.parse(fields[0]);
            if (providers.putIfAbsent(capability, fields[1]) != null) {
                throw new IllegalArgumentException(
                        "duplicate registered readiness capability: " + capability.configValue());
            }
        }
        return Collections.unmodifiableMap(providers);
    }

    public static Map<Capability, String> registeredProviderRegistry() {
        var protectionDomain = FullJavaReadinessProtocol.class.getProtectionDomain();
        var codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        var location = codeSource == null ? null : codeSource.getLocation();
        if (location == null) {
            throw new IllegalStateException("readiness protocol class has no verifiable code source");
        }
        try {
            return registeredProviderRegistry(Path.of(location.toURI()));
        } catch (java.net.URISyntaxException exception) {
            throw new IllegalStateException("readiness protocol class has an invalid code source", exception);
        }
    }

    static Map<Capability, String> registeredProviderRegistry(Path expectedCodeSource) {
        URL resource =
                FullJavaReadinessProtocol.class.getResource("/full-java-readiness.properties");
        if (resource == null) {
            throw new IllegalStateException("shared readiness protocol fixture is missing");
        }
        if (expectedCodeSource != null) {
            verifyRegistryResource(resource, expectedCodeSource);
        }
        try (InputStream stream =
                resource.openStream()) {
            Properties properties = new Properties();
            properties.load(stream);
            String providers = properties.getProperty("authenticated.providers");
            if (providers == null) {
                throw new IllegalStateException("readiness provider registry is missing authenticated.providers");
            }
            return parseProviderRegistry(providers);
        } catch (IOException exception) {
            throw new IllegalStateException("cannot read the readiness provider registry", exception);
        }
    }

    static void verifyRegistryResource(URL resource, Path expectedCodeSource) {
        if (resource == null || expectedCodeSource == null) {
            throw new IllegalArgumentException("readiness registry resource and expected code source are required");
        }
        Path expected = normalizeCodeSource(expectedCodeSource);
        Path actual = registryResourceCodeSource(resource);
        if (!actual.equals(expected)) {
            throw new IllegalStateException(
                    "readiness registry resource was loaded from an unexpected code source: expected "
                            + expected
                            + ", got "
                            + actual);
        }
    }

    static Path registryResourceCodeSource(URL resource) {
        if (resource == null) {
            throw new IllegalArgumentException("readiness registry resource is required");
        }
        try {
            var connection = resource.openConnection();
            Path actual;
            if (connection instanceof JarURLConnection jarConnection) {
                actual = Path.of(jarConnection.getJarFileURL().toURI());
            } else if ("file".equalsIgnoreCase(resource.getProtocol())) {
                Path resourcePath = Path.of(resource.toURI());
                if (!"full-java-readiness.properties".equals(resourcePath.getFileName().toString())) {
                    throw new IllegalStateException("readiness registry URL names an unexpected resource");
                }
                actual = resourcePath.getParent();
            } else {
                throw new IllegalStateException(
                        "readiness registry resource has an unsupported URL protocol: "
                                + resource.getProtocol());
            }
            return normalizeCodeSource(actual);
        } catch (Exception exception) {
            if (exception instanceof IllegalStateException stateException) {
                throw stateException;
            }
            throw new IllegalStateException("cannot resolve readiness registry resource origin", exception);
        }
    }

    static void verifyCodeSource(Class<?> type, Path expectedCodeSource) {
        if (type == null || expectedCodeSource == null) {
            throw new IllegalArgumentException("class and expected code source are required");
        }
        var protectionDomain = type.getProtectionDomain();
        var codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        var location = codeSource == null ? null : codeSource.getLocation();
        if (location == null) {
            throw new IllegalStateException("readiness verifier class has no verifiable code source: " + type.getName());
        }
        try {
            Path actual = normalizeCodeSource(Path.of(location.toURI()));
            Path expected = normalizeCodeSource(expectedCodeSource);
            if (!actual.equals(expected)) {
                throw new IllegalStateException(
                        "readiness verifier class was loaded from an unexpected code source: "
                                + type.getName()
                                + " (expected "
                                + expected
                                + ", got "
                                + actual
                                + ")");
            }
        } catch (java.net.URISyntaxException exception) {
            throw new IllegalStateException("readiness verifier class has an invalid code source", exception);
        }
    }

    private static Path normalizeCodeSource(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException exception) {
            throw new IllegalStateException("readiness code source does not exist: " + path, exception);
        }
    }

    public static List<Capability> registeredCapabilities() {
        return List.copyOf(registeredProviderRegistry().keySet());
    }

    public static byte[] encodeAuthenticatedV2PropertiesPayload(
            byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
        if (loadedPropertiesDigest == null || loadedPropertiesDigest.length != 32
                || rawServerPropertiesDigest == null || rawServerPropertiesDigest.length != 32) {
            throw new IllegalArgumentException("readiness property digests must each contain 32 bytes");
        }
        byte[] payload = new byte[AUTHENTICATED_V2_PROPERTIES_PAYLOAD_BYTES];
        byte[] combined = new byte[64];
        System.arraycopy(loadedPropertiesDigest, 0, combined, 0, 32);
        System.arraycopy(rawServerPropertiesDigest, 0, combined, 32, 32);
        byte[] hex = "0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (int index = 0; index < combined.length; index++) {
            int value = Byte.toUnsignedInt(combined[index]);
            payload[index * 2] = hex[value >>> 4];
            payload[index * 2 + 1] = hex[value & 0x0f];
        }
        return payload;
    }

    public static byte[] encodeAuthenticatedV2BindPayload(
            int family, int port, byte[] address, long socketInode) {
        if (family != 4 && family != 6) {
            throw new IllegalArgumentException("unsupported authenticated bind address family: " + family);
        }
        if (port < 0 || port > 0xffff) {
            throw new IllegalArgumentException("authenticated bind port is out of range");
        }
        if (address == null || address.length != 16) {
            throw new IllegalArgumentException("authenticated bind address must contain 16 bytes");
        }
        if (family == 4) {
            for (int index = 4; index < address.length; index++) {
                if (address[index] != 0) {
                    throw new IllegalArgumentException("IPv4 bind addresses must have twelve zero padding bytes");
                }
            }
        }
        ByteBuffer payload = ByteBuffer.allocate(AUTHENTICATED_V2_BIND_PAYLOAD_BYTES);
        payload.put((byte) family).putShort((short) port).put(address).putLong(socketInode);
        return payload.array();
    }

    private FullJavaReadinessProtocol() {}

    public static void validate(Version version, Collection<Capability> declared) {
        validate(version, declared, registeredCapabilities());
    }

    public static void validate(
            Version version, Collection<Capability> declared, Collection<Capability> available) {
        if (version == null) {
            throw new IllegalArgumentException("FullJava readiness protocol version is required");
        }
        if (declared == null || available == null) {
            throw new IllegalArgumentException("readiness capability collections are required");
        }
        if (version == Version.LEGACY_V1) {
            if (!declared.isEmpty()) {
                throw new IllegalArgumentException("legacy-v1 cannot declare authenticated capabilities");
            }
            return;
        }

        Set<Capability> declaredSet = EnumSet.noneOf(Capability.class);
        for (Capability capability : declared) {
            if (capability == null) {
                throw new IllegalArgumentException("readiness capability cannot be null");
            }
            if (!declaredSet.add(capability)) {
                throw new IllegalArgumentException("duplicate FullJava readiness capability: " + capability);
            }
        }
        if (!declaredSet.containsAll(AUTHENTICATED_V2_REQUIRED_CAPABILITIES)) {
            var missing = EnumSet.copyOf(AUTHENTICATED_V2_REQUIRED_CAPABILITIES);
            missing.removeAll(declaredSet);
            throw new IllegalArgumentException("authenticated-v2 manifest is missing capabilities: " + missing);
        }
        Set<Capability> availableSet = EnumSet.noneOf(Capability.class);
        for (Capability capability : available) {
            if (capability == null) {
                throw new IllegalArgumentException("available readiness capability cannot be null");
            }
            availableSet.add(capability);
        }
        if (!availableSet.containsAll(declaredSet)) {
            var unavailable = EnumSet.copyOf(declaredSet);
            unavailable.removeAll(availableSet);
            throw new IllegalArgumentException("authenticated-v2 capabilities are unavailable in this build: " + unavailable);
        }
    }
}
