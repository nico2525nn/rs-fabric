package dev.rsfabric.bridge;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;

/** Immutable launch authorization for the isolated installed M3 player-session profile. */
final class M3PlayerSessionAuthorization {
    private final InetAddress expectedBindInetAddress;
    private final int expectedPort;
    private final boolean expectedOnlineMode;
    private final String serverPropertiesSha256;
    private final Path serverPropertiesPath;
    private final byte[] serverPropertiesSnapshot;
    private final AtomicBoolean serverPropertiesSnapshotApplied = new AtomicBoolean();

    M3PlayerSessionAuthorization(
            String expectedBindAddress,
            int expectedPort,
            boolean expectedOnlineMode,
            String serverPropertiesSha256,
            String serverPropertiesPath,
            byte[] serverPropertiesSnapshot) {
        InetAddress expectedAddress = requireLoopbackAddress(expectedBindAddress);
        if (expectedPort < 1 || expectedPort > 65535) {
            throw new SecurityException("installed M3 authorization Java port is outside 1..65535");
        }
        if (serverPropertiesSha256 == null || !serverPropertiesSha256.matches("[0-9a-f]{64}")) {
            throw new SecurityException("installed M3 authorization has no canonical server.properties digest");
        }
        if (serverPropertiesPath == null || serverPropertiesPath.isBlank()) {
            throw new SecurityException("installed M3 authorization has no server.properties path");
        }
        if (serverPropertiesSnapshot == null || serverPropertiesSnapshot.length == 0) {
            throw new SecurityException("installed M3 authorization has no server.properties snapshot");
        }

        this.expectedBindInetAddress = expectedAddress;
        this.expectedPort = expectedPort;
        this.expectedOnlineMode = expectedOnlineMode;
        this.serverPropertiesSha256 = serverPropertiesSha256;
        this.serverPropertiesPath = Path.of(serverPropertiesPath).toAbsolutePath().normalize();
        this.serverPropertiesSnapshot = serverPropertiesSnapshot.clone();
        if (!sha256(this.serverPropertiesSnapshot).equals(serverPropertiesSha256)) {
            throw new SecurityException("installed M3 authorization digest does not match its properties snapshot");
        }

        Properties properties = parseServerProperties(this.serverPropertiesSnapshot);
        String configuredBind = properties.getProperty("server-ip");
        String configuredPort = properties.getProperty("server-port", "25565");
        if (!sameAddress(expectedAddress, requireLoopbackAddress(configuredBind))) {
            throw new SecurityException("installed M3 authorization bind address differs from its properties snapshot");
        }
        try {
            if (Integer.parseInt(configuredPort) != expectedPort) {
                throw new SecurityException("installed M3 authorization port differs from its properties snapshot");
            }
        } catch (NumberFormatException error) {
            throw new SecurityException("installed M3 authorization snapshot has an invalid server port", error);
        }
        if (!Boolean.toString(expectedOnlineMode)
                .equalsIgnoreCase(properties.getProperty("online-mode", "true"))) {
            throw new SecurityException(
                    "installed M3 authorization snapshot does not match its required online-mode setting");
        }
        requireDisabled(properties, "enable-rcon");
        requireDisabled(properties, "enable-query");
    }

    int expectedPort() {
        return expectedPort;
    }

    boolean expectedOnlineMode() {
        return expectedOnlineMode;
    }

    InetAddress expectedBindInetAddress() {
        return expectedBindInetAddress;
    }

    boolean matchesExpectedBindAddress(String address) {
        return sameAddress(expectedBindInetAddress, requireLoopbackAddress(address));
    }

    String serverPropertiesSha256() {
        return serverPropertiesSha256;
    }

    Properties loadProperties(Path requestedPath) throws IOException {
        Path normalizedPath = requestedPath.toAbsolutePath().normalize();
        if (!serverPropertiesPath.equals(normalizedPath)) {
            throw new SecurityException(
                    "Minecraft requested server.properties outside the authorized installed server directory: "
                            + normalizedPath);
        }
        Properties properties = parseServerProperties(serverPropertiesSnapshot);
        if (!sameAddress(expectedBindInetAddress, requireLoopbackAddress(properties.getProperty("server-ip")))) {
            throw new SecurityException("authorized server.properties snapshot has an unexpected bind address");
        }
        return properties;
    }

    Properties loadServerPropertiesSnapshot(Path requestedPath) throws IOException {
        Properties properties = loadProperties(requestedPath);
        if (serverPropertiesSnapshotApplied.compareAndSet(false, true)) {
            System.out.printf(
                    "RS_FABRIC_M3_SERVER_PROPERTIES_SNAPSHOT_APPLIED path=%s sha256=%s bytes=%d%n",
                    serverPropertiesPath,
                    serverPropertiesSha256,
                    serverPropertiesSnapshot.length);
        }
        return properties;
    }

    private static void requireDisabled(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value != null && !"false".equalsIgnoreCase(value)) {
            throw new SecurityException("installed M3 authorization snapshot must set " + key + "=false");
        }
    }

    private static Properties parseServerProperties(byte[] snapshot) {
        try {
            return loadProperties(
                    snapshot,
                    StandardCharsets.UTF_8.newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT));
        } catch (CharacterCodingException malformedUtf8) {
            try {
                return loadProperties(snapshot, StandardCharsets.ISO_8859_1.newDecoder());
            } catch (IOException impossible) {
                throw new IllegalStateException("ISO-8859-1 server.properties snapshot could not be read", impossible);
            }
        } catch (IOException impossible) {
            throw new IllegalStateException("UTF-8 server.properties snapshot could not be read", impossible);
        }
    }

    private static Properties loadProperties(byte[] snapshot, java.nio.charset.CharsetDecoder decoder)
            throws IOException {
        Properties properties = new Properties();
        try (Reader reader = new InputStreamReader(new ByteArrayInputStream(snapshot), decoder)) {
            properties.load(reader);
        }
        return properties;
    }

    private static InetAddress requireLoopbackAddress(String address) {
        if (address == null || address.isBlank() || address.indexOf('%') >= 0) {
            throw new SecurityException("installed M3 authorization requires an unscoped IP literal");
        }
        try {
            InetAddress parsed;
            if (address.indexOf(':') >= 0) {
                if (!address.matches("[0-9a-fA-F:.]+")) {
                    throw new SecurityException("installed M3 authorization requires an IPv6 literal");
                }
                parsed = InetAddress.getByName(address);
                if (!(parsed instanceof Inet6Address)) {
                    throw new SecurityException("installed M3 authorization requires an IPv6 literal");
                }
            } else {
                String[] octets = address.split("\\.", -1);
                if (octets.length != 4) {
                    throw new SecurityException("installed M3 authorization requires an IPv4 literal");
                }
                byte[] bytes = new byte[4];
                for (int index = 0; index < octets.length; index++) {
                    if (octets[index].isEmpty()
                            || !octets[index].chars().allMatch(character -> character >= '0' && character <= '9')) {
                        throw new SecurityException("installed M3 authorization requires an IPv4 literal");
                    }
                    int value = Integer.parseInt(octets[index]);
                    if (value > 255) {
                        throw new SecurityException("installed M3 authorization has an invalid IPv4 literal");
                    }
                    bytes[index] = (byte) value;
                }
                parsed = InetAddress.getByAddress(bytes);
            }
            if (!parsed.isLoopbackAddress()) {
                throw new SecurityException("installed M3 authorization requires a loopback Java bind address");
            }
            return parsed;
        } catch (IOException | NumberFormatException error) {
            throw new SecurityException("installed M3 authorization has an invalid Java bind IP literal", error);
        }
    }

    private static boolean sameAddress(InetAddress first, InetAddress second) {
        return MessageDigest.isEqual(first.getAddress(), second.getAddress());
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK does not provide SHA-256", impossible);
        }
    }
}
