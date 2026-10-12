package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;
import java.util.stream.Stream;

/** Immutable, bounded class-byte inventory captured after Fabric Mod discovery. */
public final class RuntimeClassOriginSnapshot {
    static final Limits DEFAULT_LIMITS = new Limits(
            4096,
            1_000_000,
            1_000_000,
            64L * 1024 * 1024,
            1024L * 1024 * 1024,
            256L * 1024 * 1024,
            65_535,
            64L * 1024 * 1024,
            65_536,
            8192);

    record ArtifactRoot(String modId, Path path) {}

    record Limits(
            int maximumOrigins,
            int maximumOriginEntries,
            int maximumClassEntries,
            long maximumClassBytes,
            long maximumTotalBytes,
            long maximumOriginBytes,
            long maximumClassNameBytes,
            long maximumTotalClassNameBytes,
            int maximumOriginAssociations,
            int maximumTargetClassPathEntries) {
        Limits(
                int maximumOrigins,
                int maximumOriginEntries,
                int maximumClassEntries,
                long maximumClassBytes,
                long maximumTotalBytes,
                long maximumOriginBytes) {
            this(maximumOrigins, maximumOriginEntries, maximumClassEntries,
                    maximumClassBytes, maximumTotalBytes, maximumOriginBytes,
                    65_535, 64L * 1024 * 1024, 65_536, 8192);
        }

        Limits(
                int maximumOrigins,
                int maximumOriginEntries,
                int maximumClassEntries,
                long maximumClassBytes,
                long maximumTotalBytes,
                long maximumOriginBytes,
                long maximumClassNameBytes,
                long maximumTotalClassNameBytes) {
            this(maximumOrigins, maximumOriginEntries, maximumClassEntries,
                    maximumClassBytes, maximumTotalBytes, maximumOriginBytes,
                    maximumClassNameBytes, maximumTotalClassNameBytes, 65_536, 8192);
        }

        Limits {
            if (maximumOrigins < 1 || maximumOriginEntries < 1 || maximumClassEntries < 1
                    || maximumClassBytes < 1 || maximumTotalBytes < 1 || maximumOriginBytes < 1
                    || maximumClassNameBytes < 1 || maximumTotalClassNameBytes < 1
                    || maximumOriginAssociations < 1 || maximumTargetClassPathEntries < 1) {
                throw new IllegalArgumentException("runtime class-origin snapshot limits must be positive");
            }
        }
    }

    private final ClassLoader targetClassLoader;
    private final List<Path> targetClassPath;
    private final Map<Path, OriginInventory> origins;
    private final Set<String> modIds;
    private final Map<String, Path> uniqueClassOrigins;
    private final int classEntryCount;
    private final long classByteCount;

    private RuntimeClassOriginSnapshot(
            ClassLoader targetClassLoader,
            List<Path> targetClassPath,
            Map<Path, OriginInventory> origins,
            Set<String> modIds,
            Map<String, Path> uniqueClassOrigins,
            int classEntryCount,
            long classByteCount) {
        this.targetClassLoader = targetClassLoader;
        this.targetClassPath = List.copyOf(targetClassPath);
        Map<Path, OriginInventory> frozenOrigins = new HashMap<>(origins.size());
        origins.forEach((path, inventory) -> frozenOrigins.put(path, inventory.copy()));
        this.origins = Map.copyOf(frozenOrigins);
        this.modIds = Set.copyOf(modIds);
        this.uniqueClassOrigins = Map.copyOf(uniqueClassOrigins);
        this.classEntryCount = classEntryCount;
        this.classByteCount = classByteCount;
    }

    static RuntimeClassOriginSnapshot captureForTesting(
            List<ArtifactRoot> artifactRoots, ClassLoader targetClassLoader, Limits limits) {
        if (artifactRoots == null) {
            throw new IllegalStateException("Fabric returned an empty class-origin inventory");
        }
        if (limits == null) {
            throw new IllegalArgumentException("runtime class-origin snapshot limits are required");
        }
        if (artifactRoots.size() > limits.maximumOriginAssociations()) {
            throw new IllegalStateException("runtime class-origin inventory exceeded its bounded association capacity");
        }
        LinkedHashSet<Path> classPath = new LinkedHashSet<>();
        for (ArtifactRoot artifact : artifactRoots) {
            if (artifact == null || artifact.path() == null) {
                throw new IllegalStateException("Fabric returned an incomplete Mod class origin");
            }
            if (classPath.add(normalizeOrigin(artifact.path()))
                    && classPath.size() > limits.maximumTargetClassPathEntries()) {
                throw new IllegalStateException("Fabric target class path exceeded its bounded entry capacity");
            }
        }
        return capture(artifactRoots, targetClassLoader, List.copyOf(classPath), limits);
    }

    static RuntimeClassOriginSnapshot capture(
            List<ArtifactRoot> artifactRoots, ClassLoader targetClassLoader, List<Path> targetClassPath, Limits limits) {
        if (artifactRoots == null || artifactRoots.isEmpty()) {
            throw new IllegalStateException("Fabric returned an empty class-origin inventory");
        }
        if (targetClassLoader == null) {
            throw new IllegalStateException("Fabric Launcher returned no target ClassLoader");
        }
        if (limits == null) {
            throw new IllegalArgumentException("runtime class-origin snapshot limits are required");
        }
        if (artifactRoots.size() > limits.maximumOriginAssociations()) {
            throw new IllegalStateException("runtime class-origin inventory exceeded its bounded association capacity");
        }
        if (targetClassPath == null || targetClassPath.isEmpty()) {
            throw new IllegalStateException("Fabric returned an empty target class path");
        }
        if (targetClassPath.size() > limits.maximumTargetClassPathEntries()) {
            throw new IllegalStateException("Fabric target class path exceeded its bounded entry capacity");
        }

        List<Path> normalizedTargetClassPath = new java.util.ArrayList<>(targetClassPath.size());
        Set<Path> targetClassPathSet = new HashSet<>();
        for (Path path : targetClassPath) {
            Path normalized = normalizeOrigin(path);
            if (!targetClassPathSet.add(normalized)) {
                throw new IllegalStateException("Fabric target class path contains a duplicate source: " + normalized);
            }
            normalizedTargetClassPath.add(normalized);
        }

        Map<Path, MutableOriginInventory> mutableOrigins = new HashMap<>();
        Map<Path, String> modIdByOrigin = new HashMap<>();
        Set<String> modIds = new HashSet<>();
        for (ArtifactRoot artifact : artifactRoots) {
            if (artifact == null || artifact.modId() == null || artifact.modId().isBlank() || artifact.path() == null) {
                throw new IllegalStateException("Fabric returned an incomplete Mod class origin");
            }
            modIds.add(artifact.modId());
            Path origin = normalizeOrigin(artifact.path());
            String previousModId = modIdByOrigin.putIfAbsent(origin, artifact.modId());
            if (previousModId != null && !previousModId.equals(artifact.modId())) {
                throw new IllegalStateException(
                        "one class origin is ambiguously attributed to multiple Mods: "
                                + origin + " (" + previousModId + ", " + artifact.modId() + ")");
            }
            if (!targetClassPathSet.contains(origin)) {
                throw new IllegalStateException(
                        "Mod class origin is not present in the target class path: " + artifact.modId() + " " + origin);
            }
            MutableOriginInventory inventory = mutableOrigins.get(origin);
            if (inventory == null) {
                if (mutableOrigins.size() >= limits.maximumOrigins()) {
                    throw new IllegalStateException("runtime class-origin inventory exceeded its bounded capacity");
                }
                inventory = new MutableOriginInventory();
                mutableOrigins.put(origin, inventory);
            }
            inventory.modIds.add(artifact.modId());
        }

        Map<Path, OriginInventory> frozenOrigins = new HashMap<>(mutableOrigins.size());
        Budget budget = new Budget(limits);
        mutableOrigins.forEach((origin, inventory) -> {
            Map<String, byte[]> classDigests = snapshotClassEntries(origin, budget);
            frozenOrigins.put(origin, new OriginInventory(inventory.modIds, classDigests));
        });
        Map<String, Path> uniqueClassOrigins = new HashMap<>();
        frozenOrigins.forEach((origin, inventory) -> inventory.classDigests().keySet().forEach(classEntry -> {
            String internalName = classEntry.substring(0, classEntry.length() - ".class".length());
            Path previous = uniqueClassOrigins.putIfAbsent(internalName, origin);
            if (previous != null && !previous.equals(origin)) {
                throw new IllegalStateException(
                        "runtime class origin is ambiguous for " + internalName + ": " + previous + " and " + origin);
            }
        }));
        if (modIds.isEmpty() || budget.classEntryCount == 0 || budget.totalBytes == 0) {
            throw new IllegalStateException("Fabric class-origin snapshot is incomplete or empty");
        }
        return new RuntimeClassOriginSnapshot(
                targetClassLoader,
                normalizedTargetClassPath,
                frozenOrigins,
                modIds,
                uniqueClassOrigins,
                budget.classEntryCount,
                budget.totalBytes);
    }

    public ClassLoader targetClassLoader() {
        return targetClassLoader;
    }

    public Set<String> modIds() {
        return modIds;
    }

    public List<Path> targetClassPath() {
        return targetClassPath;
    }

    public Set<Path> origins() {
        return origins.keySet();
    }

    public Set<Path> originsForMod(String modId) {
        if (modId == null) {
            return Set.of();
        }
        Set<Path> result = new HashSet<>();
        origins.forEach((path, inventory) -> {
            if (inventory.modIds().contains(modId)) {
                result.add(path);
            }
        });
        return Set.copyOf(result);
    }

    public Set<String> modIdsForOrigin(Path origin) {
        OriginInventory inventory = origins.get(origin);
        return inventory == null ? Set.of() : inventory.modIds();
    }

    public byte[] classDigest(Path origin, String internalClassName) {
        if (origin == null || internalClassName == null || internalClassName.isBlank()
                || internalClassName.indexOf('.') >= 0) {
            return null;
        }
        OriginInventory inventory = origins.get(origin);
        if (inventory == null) {
            return null;
        }
        byte[] digest = inventory.classDigests().get(internalClassName + ".class");
        return digest == null ? null : digest.clone();
    }

    public Path uniqueClassOrigin(String internalClassName) {
        if (internalClassName == null || internalClassName.isBlank() || internalClassName.indexOf('.') >= 0) {
            return null;
        }
        return uniqueClassOrigins.get(internalClassName);
    }

    public int classEntryCount() {
        return classEntryCount;
    }

    public long classByteCount() {
        return classByteCount;
    }

    String readyMarker() {
        return "RS_FABRIC_RUNTIME_CLASS_ORIGIN_SNAPSHOT_READY"
                + " mods=" + modIds.size()
                + " origins=" + origins.size()
                + " class_entries=" + classEntryCount
                + " class_bytes=" + classByteCount
                + " classpath_entries=" + targetClassPath.size()
                + " target_loader=" + targetClassLoader.getClass().getName()
                + " frontend_mod=" + modIds.contains("rs_fabric_frontend_probe");
    }

    private static Map<String, byte[]> snapshotClassEntries(Path origin, Budget budget) {
        Map<String, byte[]> entries = new HashMap<>();
        if (Files.isDirectory(origin, LinkOption.NOFOLLOW_LINKS)) {
            try (Stream<Path> paths = Files.walk(origin)) {
                var iterator = paths.iterator();
                while (iterator.hasNext()) {
                    Path path = iterator.next();
                    budget.visitOriginEntry();
                    if (Files.isSymbolicLink(path)) {
                        if (Files.isDirectory(path) || path.toString().endsWith(".class")) {
                            throw new IllegalStateException("class-origin directory contains a symbolic class path: " + path);
                        }
                        continue;
                    }
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    String entryName = origin.relativize(path).toString()
                            .replace(path.getFileSystem().getSeparator(), "/");
                    if (!entryName.endsWith(".class")) {
                        continue;
                    }
                    budget.accountClassName(entryName);
                    budget.beginClassEntry();
                    try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                        addClassEntry(entries, entryName, hashClass(input, budget));
                    }
                }
            } catch (IOException error) {
                throw new IllegalStateException("could not snapshot class directory " + origin, error);
            }
            return Map.copyOf(entries);
        }
        if (!Files.isRegularFile(origin, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Fabric returned a non-file class origin: " + origin);
        }
        try {
            if (Files.size(origin) > budget.limits.maximumOriginBytes()) {
                throw new IllegalStateException("class origin exceeded its bounded archive size");
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not inspect class archive " + origin, error);
        }
        try (JarFile archive = new JarFile(origin.toFile(), false, ZipFile.OPEN_READ, Runtime.version())) {
            Set<String> logicalClassEntries = new HashSet<>();
            Map<String, Set<Integer>> versionsByClass = new HashMap<>();
            Enumeration<JarEntry> archiveEntries = archive.entries();
            while (archiveEntries.hasMoreElements()) {
                JarEntry jarEntry = archiveEntries.nextElement();
                budget.visitOriginEntry();
                String name = jarEntry.getName();
                if (!name.endsWith(".class")) {
                    continue;
                }
                RuntimeJarClassEntry runtimeEntry = runtimeLogicalEntry(archive, name);
                if (runtimeEntry == null) {
                    continue;
                }
                budget.checkClassName(runtimeEntry.logicalName());
                boolean firstLogicalEntry = !logicalClassEntries.contains(runtimeEntry.logicalName());
                if (firstLogicalEntry) {
                    budget.accountClassName(runtimeEntry.logicalName());
                    budget.beginClassEntry();
                }
                Set<Integer> versions = versionsByClass.computeIfAbsent(
                        runtimeEntry.logicalName(), ignored -> new HashSet<>());
                if (!versions.add(runtimeEntry.version())) {
                    throw new IllegalStateException(
                            "class archive contains a duplicate logical class entry: " + runtimeEntry.logicalName());
                }
                if (firstLogicalEntry) logicalClassEntries.add(runtimeEntry.logicalName());
            }
            for (String entryName : logicalClassEntries) {
                JarEntry entry = archive.getJarEntry(entryName);
                if (entry == null) {
                    throw new IllegalStateException("class entry disappeared from its frozen origin: " + entryName);
                }
                try (InputStream input = archive.getInputStream(entry)) {
                    addClassEntry(entries, entryName, hashClass(input, budget));
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not snapshot class archive " + origin, error);
        }
        return Map.copyOf(entries);
    }

    private static RuntimeJarClassEntry runtimeLogicalEntry(JarFile archive, String name) {
        String prefix = "META-INF/versions/";
        if (!name.startsWith(prefix)) {
            return new RuntimeJarClassEntry(name, 0);
        }
        if (!archive.isMultiRelease()) {
            return null;
        }
        int slash = name.indexOf('/', prefix.length());
        if (slash < 0) {
            return null;
        }
        final int version;
        try {
            version = Integer.parseInt(name.substring(prefix.length(), slash));
        } catch (NumberFormatException malformedVersion) {
            return null;
        }
        return version >= 9 && version <= Runtime.version().feature()
                ? new RuntimeJarClassEntry(name.substring(slash + 1), version)
                : null;
    }

    private static void addClassEntry(Map<String, byte[]> entries, String entryName, byte[] digest) {
        if (entries.putIfAbsent(entryName, digest) != null) {
            throw new IllegalStateException("class origin contains a duplicate class entry: " + entryName);
        }
    }

    private static byte[] hashClass(InputStream input, Budget budget) throws IOException {
        MessageDigest digest = sha256();
        byte[] buffer = new byte[16 * 1024];
        long classBytes = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            budget.account(read, classBytes);
            classBytes += read;
            digest.update(buffer, 0, read);
        }
        if (classBytes == 0) {
            throw new IllegalStateException("class origin contains an empty class file");
        }
        return digest.digest();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
    }

    static Path normalizeOrigin(Path source) {
        if (source == null) {
            throw new IllegalStateException("Fabric returned a null class origin");
        }
        Path nativePath = source;
        if ("jar".equals(source.getFileSystem().provider().getScheme())) {
            String location = source.toUri().getRawSchemeSpecificPart();
            int boundary = location.indexOf("!/");
            if (boundary < 0) {
                throw new IllegalStateException("Fabric returned an invalid archive class origin: " + source);
            }
            if (!location.substring(boundary + 2).isEmpty()) {
                throw new IllegalStateException("Fabric returned an unsupported archive-internal class origin: " + source);
            }
            URI archiveUri = URI.create(location.substring(0, boundary));
            if (!"file".equals(archiveUri.getScheme())
                    || archiveUri.getAuthority() != null
                    || archiveUri.getQuery() != null
                    || archiveUri.getFragment() != null
                    || archiveUri.getPath() == null) {
                throw new IllegalStateException("Fabric returned a non-file archive class origin: " + source);
            }
            nativePath = Path.of(archiveUri.getPath());
        }
        Path absolute = nativePath.toAbsolutePath().normalize();
        requireNoSymbolicLinks(absolute);
        try {
            Path normalized = absolute.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (!Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Fabric returned an unsupported class origin: " + normalized);
            }
            return normalized;
        } catch (IOException error) {
            throw new IllegalStateException("Fabric returned an unavailable class origin: " + absolute, error);
        }
    }

    private static void requireNoSymbolicLinks(Path absolute) {
        Path current = absolute.getRoot();
        if (current == null) {
            throw new IllegalStateException("Fabric class origin is not absolute: " + absolute);
        }
        for (Path component : absolute) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalStateException("Fabric class origin contains a symbolic link: " + current);
            }
        }
    }

    private static final class Budget {
        private final Limits limits;
        private int originEntryCount;
        private int classEntryCount;
        private long totalBytes;
        private long totalClassNameBytes;

        private Budget(Limits limits) {
            this.limits = limits;
        }

        private void account(int bytes, long currentClassBytes) {
            if (bytes > limits.maximumClassBytes() - currentClassBytes) {
                throw new IllegalStateException("class file exceeded its bounded byte size");
            }
            if (bytes > limits.maximumTotalBytes() - totalBytes) {
                throw new IllegalStateException("runtime class-origin snapshot exceeded its total byte budget");
            }
            totalBytes = Math.addExact(totalBytes, bytes);
        }

        private void beginClassEntry() {
            if (classEntryCount >= limits.maximumClassEntries()) {
                throw new IllegalStateException("runtime class-origin snapshot exceeded its class-entry budget");
            }
            classEntryCount++;
        }

        private void checkClassName(String className) {
            long nameBytes = className.getBytes(StandardCharsets.UTF_8).length;
            if (nameBytes == 0 || nameBytes > limits.maximumClassNameBytes()) {
                throw new IllegalStateException("runtime class-origin entry name exceeded its bounded byte size");
            }
        }

        private void accountClassName(String className) {
            long nameBytes = className.getBytes(StandardCharsets.UTF_8).length;
            if (nameBytes == 0 || nameBytes > limits.maximumClassNameBytes()) {
                throw new IllegalStateException("runtime class-origin entry name exceeded its bounded byte size");
            }
            if (nameBytes > limits.maximumTotalClassNameBytes() - totalClassNameBytes) {
                throw new IllegalStateException("runtime class-origin snapshot exceeded its total class-name budget");
            }
            totalClassNameBytes = Math.addExact(totalClassNameBytes, nameBytes);
        }

        private void visitOriginEntry() {
            if (originEntryCount >= limits.maximumOriginEntries()) {
                throw new IllegalStateException("runtime class-origin snapshot exceeded its origin-entry budget");
            }
            originEntryCount++;
        }
    }

    private record RuntimeJarClassEntry(String logicalName, int version) {}

    private record OriginInventory(Set<String> modIds, Map<String, byte[]> classDigests) {
        private OriginInventory {
            modIds = Set.copyOf(modIds);
            Map<String, byte[]> frozenDigests = new HashMap<>(classDigests.size());
            classDigests.forEach((name, digest) -> frozenDigests.put(name, digest.clone()));
            classDigests = Map.copyOf(frozenDigests);
        }

        private OriginInventory copy() {
            return new OriginInventory(modIds, classDigests);
        }
    }

    private static final class MutableOriginInventory {
        private final Set<String> modIds = new HashSet<>();
    }
}
