package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Immutable, bounded inventory of the exact class bytes available to the system loader. */
final class RuntimeSystemClassPathSnapshot {
    static final String EXPECTED_CLASSPATH_DIGEST_PROPERTY =
            "rsfabric.phase8.expectedSystemClasspathSha256";
    static final String SYSTEM_AGENT_PATH_PROPERTY = "rsfabric.phase8.systemAgentPath";

    private static final int MAX_CLASSPATH_ENTRIES = 8192;
    private static final int MAX_CLASS_ORIGIN_ENTRIES = 262_144;
    private static final int MAX_CLASS_ENTRIES = 262_144;
    private static final RuntimeClassOriginSnapshot.Limits CLASSPATH_LIMITS =
            new RuntimeClassOriginSnapshot.Limits(
                    MAX_CLASSPATH_ENTRIES,
                    MAX_CLASS_ORIGIN_ENTRIES,
                    MAX_CLASS_ENTRIES,
                    64L * 1024 * 1024,
                    1024L * 1024 * 1024,
                    256L * 1024 * 1024,
                    65_535,
                    64L * 1024 * 1024,
                    MAX_CLASSPATH_ENTRIES,
                    MAX_CLASSPATH_ENTRIES);

    private final Map<Path, Map<String, byte[]>> classDigestsByOrigin;
    private final Map<Path, Path> lexicalOriginAliases;
    private final int artifactCount;
    private final int classEntryCount;
    private final long classByteCount;

    private RuntimeSystemClassPathSnapshot(
            Map<Path, Map<String, byte[]>> classDigestsByOrigin,
            Map<Path, Path> lexicalOriginAliases,
            int artifactCount,
            int classEntryCount,
            long classByteCount) {
        Map<Path, Map<String, byte[]>> frozen = new HashMap<>(classDigestsByOrigin.size());
        classDigestsByOrigin.forEach((origin, digests) -> {
            Map<String, byte[]> entries = new HashMap<>(digests.size());
            digests.forEach((name, digest) -> entries.put(name, digest.clone()));
            frozen.put(origin, Map.copyOf(entries));
        });
        this.classDigestsByOrigin = Map.copyOf(frozen);
        this.lexicalOriginAliases = Map.copyOf(lexicalOriginAliases);
        this.artifactCount = artifactCount;
        this.classEntryCount = classEntryCount;
        this.classByteCount = classByteCount;
    }

    static RuntimeSystemClassPathSnapshot captureConfigured() {
        String expectedDigest = System.getProperty(EXPECTED_CLASSPATH_DIGEST_PROPERTY);
        String systemAgentPath = System.getProperty(SYSTEM_AGENT_PATH_PROPERTY);
        return capture(
                System.getProperty("java.class.path"),
                expectedDigest,
                systemAgentPath,
                PostMixinObserverAgent.class.getProtectionDomain());
    }

    static RuntimeSystemClassPathSnapshot capture(
            String classPath,
            String expectedClassPathDigest,
            String systemAgentPath,
            ProtectionDomain loadedAgentProtectionDomain) {
        return capture(
                classPath,
                expectedClassPathDigest,
                systemAgentPath,
                loadedAgentProtectionDomain,
                CLASSPATH_LIMITS);
    }

    static RuntimeSystemClassPathSnapshot captureForTesting(
            String classPath,
            String expectedClassPathDigest,
            String systemAgentPath,
            ProtectionDomain loadedAgentProtectionDomain,
            RuntimeClassOriginSnapshot.Limits limits) {
        return capture(classPath, expectedClassPathDigest, systemAgentPath, loadedAgentProtectionDomain, limits);
    }

    private static RuntimeSystemClassPathSnapshot capture(
            String classPath,
            String expectedClassPathDigest,
            String systemAgentPath,
            ProtectionDomain loadedAgentProtectionDomain,
            RuntimeClassOriginSnapshot.Limits limits) {
        if (classPath == null || classPath.isEmpty()) {
            throw new IllegalStateException("Phase 8 system classpath is missing");
        }
        if (limits == null) {
            throw new IllegalArgumentException("Phase 8 system classpath limits are required");
        }
        if (!isLowercaseSha256(expectedClassPathDigest)
                || !MessageDigest.isEqual(
                        sha256(classPath.getBytes(StandardCharsets.UTF_8)),
                        decodeHex(expectedClassPathDigest))) {
            throw new IllegalStateException(
                    "Phase 8 system classpath does not match the Rust-attested launch profile");
        }
        Path agentPath = canonicalClasspathOrigin(systemAgentPath, "configured system Java agent");
        Path loadedAgentSource = sourcePath(loadedAgentProtectionDomain);
        if (loadedAgentSource == null) {
            throw new IllegalStateException("loaded post-Mixin agent has no file-backed protection domain");
        }
        Path loadedAgentOrigin = canonicalClasspathOrigin(
                loadedAgentSource.toString(), "loaded post-Mixin system Java agent");
        if (!agentPath.equals(loadedAgentOrigin)) {
            throw new IllegalStateException(
                    "loaded post-Mixin agent origin does not match the Rust-attested launch profile");
        }

        String[] entries = classPath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), -1);
        if (entries.length == 0 || entries.length > MAX_CLASSPATH_ENTRIES) {
            throw new IllegalStateException("Phase 8 system classpath exceeded its bounded entry capacity");
        }
        List<Path> origins = new ArrayList<>(entries.length + 1);
        Set<Path> uniqueOrigins = new HashSet<>();
        Map<Path, Path> aliases = new HashMap<>();
        Path workingDirectory = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        for (String entry : entries) {
            if (entry.isEmpty()) {
                throw new IllegalStateException("Phase 8 system classpath contains an empty entry");
            }
            Path supplied = Path.of(entry);
            Path lexical = supplied.isAbsolute() ? supplied.normalize() : workingDirectory.resolve(supplied).normalize();
            Path origin = canonicalClasspathOrigin(lexical.toString(), "system classpath entry");
            if (!uniqueOrigins.add(origin)) {
                throw new IllegalStateException("Phase 8 system classpath contains a duplicate origin: " + origin);
            }
            origins.add(origin);
            aliases.put(lexical, origin);
            aliases.put(origin, origin);
        }
        Path lexicalAgentPath = Path.of(systemAgentPath).toAbsolutePath().normalize();
        aliases.put(lexicalAgentPath, agentPath);
        aliases.put(agentPath, agentPath);
        if (uniqueOrigins.add(agentPath)) {
            origins.add(agentPath);
        }

        if (origins.size() > MAX_CLASSPATH_ENTRIES) {
            throw new IllegalStateException("Phase 8 system classpath exceeded its bounded entry capacity");
        }
        RuntimeClassOriginSnapshot.Budget budget = new RuntimeClassOriginSnapshot.Budget(limits);
        Map<Path, Map<String, byte[]>> digests = new HashMap<>();
        for (Path origin : origins) {
            digests.put(origin, RuntimeClassOriginSnapshot.snapshotClassEntries(origin, budget));
        }
        RuntimeSystemClassPathSnapshot snapshot = new RuntimeSystemClassPathSnapshot(
                digests, aliases, origins.size(), budget.classEntryCount(), budget.totalBytes());
        System.err.printf(
                "RS_FABRIC_RUNTIME_SYSTEM_CLASSPATH_SNAPSHOT_READY artifacts=%d class_entries=%d class_bytes=%d%n",
                snapshot.artifactCount,
                snapshot.classEntryCount,
                snapshot.classByteCount);
        return snapshot;
    }

    boolean authorizes(
            ClassLoader definingLoader,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain) {
        return definingLoader == ClassLoader.getSystemClassLoader()
                && authorizesClassBytesAtOrigin(internalName, exactClassBytes, protectionDomain, sourceOrigin(protectionDomain));
    }

    boolean authorizesClassBytesAtOrigin(
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain,
            Path expectedOrigin) {
        if (exactClassBytes == null
                || exactClassBytes.length > CLASSPATH_LIMITS.maximumClassBytes()
                || !isDefinitionClassName(internalName)
                || expectedOrigin == null
                || !expectedOrigin.equals(sourceOrigin(protectionDomain))) {
            return false;
        }
        Map<String, byte[]> originDigests = classDigestsByOrigin.get(expectedOrigin);
        byte[] expectedDigest = originDigests == null
                ? null : originDigests.get(RuntimeClassOriginSnapshot.classEntryName(internalName));
        return expectedDigest != null && MessageDigest.isEqual(expectedDigest, sha256(exactClassBytes));
    }

    Path exactAuthorizedOrigin(
            ClassLoader definingLoader,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain) {
        if (definingLoader != ClassLoader.getSystemClassLoader()) return null;
        return exactSnapshotOrigin(internalName, exactClassBytes, protectionDomain);
    }

    Path exactSnapshotOrigin(String internalName, byte[] exactClassBytes, ProtectionDomain protectionDomain) {
        Path origin = sourceOrigin(protectionDomain);
        return authorizesClassBytesAtOrigin(internalName, exactClassBytes, protectionDomain, origin) ? origin : null;
    }

    boolean containsOrigin(Path origin, ProtectionDomain protectionDomain) {
        return origin != null && origin.equals(sourceOrigin(protectionDomain))
                && classDigestsByOrigin.containsKey(origin);
    }

    boolean containsClass(
            ClassLoader definingLoader, String internalName, ProtectionDomain protectionDomain) {
        if (definingLoader != ClassLoader.getSystemClassLoader() || !isDefinitionClassName(internalName)) {
            return false;
        }
        Path origin = sourceOrigin(protectionDomain);
        if (origin == null) return false;
        Map<String, byte[]> originDigests = classDigestsByOrigin.get(origin);
        return originDigests != null
                && originDigests.containsKey(RuntimeClassOriginSnapshot.classEntryName(internalName));
    }

    Path exactClassOrigin(String internalName, ProtectionDomain protectionDomain) {
        if (!isDefinitionClassName(internalName)) return null;
        Path origin = sourceOrigin(protectionDomain);
        Map<String, byte[]> originDigests = origin == null ? null : classDigestsByOrigin.get(origin);
        return originDigests != null
                        && originDigests.containsKey(RuntimeClassOriginSnapshot.classEntryName(internalName))
                ? origin
                : null;
    }

    byte[] exactClassDigest(String internalName, ProtectionDomain protectionDomain) {
        Path origin = exactClassOrigin(internalName, protectionDomain);
        Map<String, byte[]> originDigests = origin == null ? null : classDigestsByOrigin.get(origin);
        byte[] digest = originDigests == null
                ? null
                : originDigests.get(RuntimeClassOriginSnapshot.classEntryName(internalName));
        return digest == null ? null : digest.clone();
    }

    int artifactCount() {
        return artifactCount;
    }

    int classEntryCount() {
        return classEntryCount;
    }

    long classByteCount() {
        return classByteCount;
    }

    private static Path canonicalClasspathOrigin(String pathValue, String label) {
        if (pathValue == null || pathValue.isBlank()) {
            throw new IllegalStateException(label + " path is missing");
        }
        Path supplied = Path.of(pathValue).toAbsolutePath().normalize();
        requireNoSymbolicLinks(supplied, label);
        try {
            Path canonical = supplied.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(canonical, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException(label + " is not a file or directory: " + canonical);
            }
            return canonical;
        } catch (IOException error) {
            throw new IllegalStateException("could not resolve " + label + ": " + supplied, error);
        }
    }

    private static void requireNoSymbolicLinks(Path absolute, String label) {
        Path current = absolute.getRoot();
        if (current == null) {
            throw new IllegalStateException(label + " path is not absolute: " + absolute);
        }
        for (Path component : absolute) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalStateException(label + " path contains a symbolic link: " + current);
            }
        }
    }

    private Path sourceOrigin(ProtectionDomain protectionDomain) {
        Path sourcePath = sourcePath(protectionDomain);
        return sourcePath == null ? null : lexicalOriginAliases.get(sourcePath);
    }

    private static Path sourcePath(ProtectionDomain protectionDomain) {
        if (protectionDomain == null) return null;
        CodeSource codeSource = protectionDomain.getCodeSource();
        URL location = codeSource == null ? null : codeSource.getLocation();
        if (location == null || !"file".equals(location.getProtocol())) return null;
        try {
            URI uri = location.toURI();
            if (uri.getAuthority() != null || uri.getQuery() != null || uri.getFragment() != null) {
                return null;
            }
            return Path.of(uri).toAbsolutePath().normalize();
        } catch (Exception invalidLocation) {
            return null;
        }
    }

    private static boolean isDefinitionClassName(String internalName) {
        return !"module-info".equals(internalName)
                && RuntimeClassOriginSnapshot.isValidInternalClassName(
                        internalName, CLASSPATH_LIMITS.maximumClassNameBytes());
    }

    private static boolean isLowercaseSha256(String value) {
        return value != null && value.length() == 64
                && value.chars().allMatch(character -> character >= '0' && character <= '9'
                        || character >= 'a' && character <= 'f');
    }

    private static byte[] decodeHex(String value) {
        return java.util.HexFormat.of().parseHex(value);
    }

    private static byte[] sha256(byte[] bytes) {
        return newSha256().digest(bytes);
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
    }

}
