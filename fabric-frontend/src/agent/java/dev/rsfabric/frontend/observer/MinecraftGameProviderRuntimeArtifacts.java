package dev.rsfabric.frontend.observer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Captures the pinned MinecraftGameProvider artifact roots before its one-time Knot classpath expansion. */
final class MinecraftGameProviderRuntimeArtifacts {
    private static final int MAX_PROVIDER_PATHS = 8192;

    record Capture(
            Path gameJar,
            List<Path> validParentClassPath,
            List<RuntimeClassOriginSnapshot.RuntimeArtifactRoot> runtimeRoots,
            RuntimeClassPathExpansionPlan expansionPlan) {
        Capture {
            validParentClassPath = List.copyOf(validParentClassPath);
            runtimeRoots = List.copyOf(runtimeRoots);
        }

        List<RuntimeClassOriginSnapshot.RuntimeArtifactRoot> runtimeRootsForSnapshot(Set<Path> modOrigins) {
            if (modOrigins == null) {
                throw new IllegalArgumentException("exact Mod origin set is required to classify provider artifacts");
            }
            List<RuntimeClassOriginSnapshot.RuntimeArtifactRoot> roots = new ArrayList<>(runtimeRoots.size());
            for (RuntimeClassOriginSnapshot.RuntimeArtifactRoot root : runtimeRoots) {
                if (!modOrigins.contains(root.path())) {
                    roots.add(root);
                } else if (root.kind() == RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME) {
                    throw new IllegalStateException("Minecraft game jar overlaps an authenticated Mod origin");
                }
                // A provider library already captured as a Mod origin keeps the stronger Mod identity.
            }
            return List.copyOf(roots);
        }
    }

    private MinecraftGameProviderRuntimeArtifacts() {}

    static Capture capture(
            Class<?> providerType, Object provider, String gameVersion, List<Path> initialTargetClassPath) {
        if (providerType == null || provider == null || provider.getClass() != providerType
                || gameVersion == null || gameVersion.isBlank()
                || initialTargetClassPath == null || initialTargetClassPath.size() > MAX_PROVIDER_PATHS) {
            throw new IllegalStateException("MinecraftGameProvider runtime identity is incomplete");
        }
        try {
            Set<Path> initialTargetPaths = new HashSet<>();
            for (Path initialPath : initialTargetClassPath) {
                if (initialPath == null || !initialTargetPaths.add(
                        RuntimeClassOriginSnapshot.normalizeOrigin(initialPath))) {
                    throw new IllegalStateException("Knot initial target class path is invalid or repeated");
                }
            }
            Object rawGameJar = providerType.getMethod("getGameJar").invoke(provider);
            if (!(rawGameJar instanceof Path suppliedGameJar)) {
                throw new IllegalStateException("MinecraftGameProvider returned no game jar");
            }
            Path gameJar = RuntimeClassOriginSnapshot.normalizeOrigin(suppliedGameJar);
            List<Path> gameJars = readPathList(providerType, provider, "gameJars");
            List<Path> validParentClassPath = readPathCollection(providerType, provider, "validParentClassPath");
            Path realmsJar = readOptionalPath(providerType, provider, "realmsJar");
            List<Path> logJarList = readPathSet(providerType, provider, "logJars");
            List<Path> miscGameLibraries = readPathList(providerType, provider, "miscGameLibraries");

            if (!gameJars.contains(gameJar)) {
                throw new IllegalStateException(
                        "MinecraftGameProvider selected game jar is outside its exact game jar list");
            }

            Set<Path> uniqueOrigins = new LinkedHashSet<>(gameJars);
            if (realmsJar != null && !uniqueOrigins.add(realmsJar)) {
                throw new IllegalStateException("MinecraftGameProvider repeated a runtime artifact origin");
            }
            for (Path logJar : logJarList) {
                if (!uniqueOrigins.add(logJar) && !gameJars.contains(logJar)) {
                    throw new IllegalStateException("MinecraftGameProvider repeated a runtime artifact origin");
                }
            }
            for (Path library : miscGameLibraries) {
                if (!uniqueOrigins.add(library)) {
                    throw new IllegalStateException("MinecraftGameProvider repeated a runtime artifact origin");
                }
            }

            List<RuntimeClassOriginSnapshot.RuntimeArtifactRoot> roots = new ArrayList<>(uniqueOrigins.size());
            for (Path origin : uniqueOrigins) {
                RuntimeClassOriginSnapshot.RuntimeArtifactKind kind = gameJars.contains(origin)
                        ? RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_GAME
                        : RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY;
                roots.add(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(kind, gameVersion, origin));
            }

            List<RuntimeClassPathExpansionPlan.Operation> operations = new ArrayList<>();
            for (Path gamePath : gameJars) {
                if (logJarList.contains(gamePath)) {
                    appendDirectAllowedPrefixes(operations, gamePath);
                } else {
                    appendProviderExpansion(operations, gamePath, initialTargetPaths.contains(gamePath));
                }
            }
            if (realmsJar != null) {
                appendProviderExpansion(operations, realmsJar, initialTargetPaths.contains(realmsJar));
            }
            for (Path library : miscGameLibraries) {
                appendProviderExpansion(operations, library, initialTargetPaths.contains(library));
            }
            Set<Path> scheduledUrlOrigins = new HashSet<>();
            for (RuntimeClassPathExpansionPlan.Operation operation : operations) {
                if (operation.addsUrl()) scheduledUrlOrigins.add(operation.origin());
            }
            for (RuntimeClassOriginSnapshot.RuntimeArtifactRoot root : roots) {
                if (!initialTargetPaths.contains(root.path()) && !scheduledUrlOrigins.contains(root.path())) {
                    throw new IllegalStateException(
                            "MinecraftGameProvider runtime artifact is neither on Knot's initial classpath "
                                    + "nor scheduled for URL addition: " + root.path().getFileName());
                }
            }
            return new Capture(gameJar, validParentClassPath, roots, new RuntimeClassPathExpansionPlan(operations));
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not read the pinned MinecraftGameProvider artifact inventory", error);
        }
    }

    static void requireParentClassPathMatch(List<Path> providerPaths, List<Path> delegatePaths) {
        if (providerPaths == null || delegatePaths == null
                || providerPaths.size() != delegatePaths.size()
                || !new HashSet<>(providerPaths).equals(new HashSet<>(delegatePaths))) {
            throw new IllegalStateException(
                    "Knot parent classpath differs from the selected MinecraftGameProvider policy");
        }
    }

    private static void appendProviderExpansion(
            List<RuntimeClassPathExpansionPlan.Operation> operations,
            Path origin,
            boolean alreadyInTargetClassPath) {
        if (operations.size() > MAX_PROVIDER_PATHS * 2 - 2) {
            throw new IllegalStateException("MinecraftGameProvider classpath expansion exceeded its bounded capacity");
        }
        operations.add(new RuntimeClassPathExpansionPlan.Operation(
                origin,
                RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                false));
        operations.add(new RuntimeClassPathExpansionPlan.Operation(
                origin,
                RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                !alreadyInTargetClassPath));
    }

    private static void appendDirectAllowedPrefixes(
            List<RuntimeClassPathExpansionPlan.Operation> operations, Path origin) {
        if (operations.size() >= MAX_PROVIDER_PATHS * 2) {
            throw new IllegalStateException("MinecraftGameProvider classpath expansion exceeded its bounded capacity");
        }
        operations.add(new RuntimeClassPathExpansionPlan.Operation(
                origin,
                RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES,
                RuntimeClassPathExpansionPlan.Invocation.DIRECT_PROVIDER_PREFIX,
                false));
    }

    private static List<Path> readPathList(Class<?> providerType, Object provider, String name)
            throws ReflectiveOperationException {
        Object raw = readField(providerType, provider, name, List.class);
        if (!(raw instanceof List<?> paths) || paths.size() > MAX_PROVIDER_PATHS) {
            throw new IllegalStateException("MinecraftGameProvider has an invalid " + name + " list");
        }
        List<Path> normalized = new ArrayList<>(paths.size());
        Set<Path> unique = new HashSet<>();
        for (Object value : paths) {
            if (!(value instanceof Path path)) {
                throw new IllegalStateException("MinecraftGameProvider has a non-path in " + name);
            }
            Path origin = RuntimeClassOriginSnapshot.normalizeOrigin(path);
            if (!unique.add(origin)) {
                throw new IllegalStateException("MinecraftGameProvider repeated an origin in " + name);
            }
            normalized.add(origin);
        }
        return List.copyOf(normalized);
    }

    private static List<Path> readPathSet(Class<?> providerType, Object provider, String name)
            throws ReflectiveOperationException {
        Object raw = readField(providerType, provider, name, Set.class);
        if (!(raw instanceof Set<?> paths) || paths.size() > MAX_PROVIDER_PATHS) {
            throw new IllegalStateException("MinecraftGameProvider has an invalid " + name + " set");
        }
        List<Path> normalized = new ArrayList<>(paths.size());
        Set<Path> unique = new HashSet<>();
        for (Object value : paths) {
            if (!(value instanceof Path path)) {
                throw new IllegalStateException("MinecraftGameProvider has a non-path in " + name);
            }
            Path origin = RuntimeClassOriginSnapshot.normalizeOrigin(path);
            if (!unique.add(origin)) {
                throw new IllegalStateException("MinecraftGameProvider repeated an origin in " + name);
            }
            normalized.add(origin);
        }
        normalized.sort(Comparator.comparing(Path::toString));
        return List.copyOf(normalized);
    }

    private static List<Path> readPathCollection(Class<?> providerType, Object provider, String name)
            throws ReflectiveOperationException {
        Object raw = readField(providerType, provider, name, Collection.class);
        if (!(raw instanceof Collection<?> paths) || paths.size() > MAX_PROVIDER_PATHS) {
            throw new IllegalStateException("MinecraftGameProvider has an invalid " + name + " collection");
        }
        List<Path> normalized = new ArrayList<>(paths.size());
        Set<Path> unique = new HashSet<>();
        for (Object value : paths) {
            if (!(value instanceof Path path)) {
                throw new IllegalStateException("MinecraftGameProvider has a non-path in " + name);
            }
            Path origin = RuntimeClassOriginSnapshot.normalizeOrigin(path);
            if (!unique.add(origin)) {
                throw new IllegalStateException("MinecraftGameProvider repeated an origin in " + name);
            }
            normalized.add(origin);
        }
        normalized.sort(Comparator.comparing(Path::toString));
        return List.copyOf(normalized);
    }

    private static Path readOptionalPath(Class<?> providerType, Object provider, String name)
            throws ReflectiveOperationException {
        Object raw = readField(providerType, provider, name, Path.class);
        if (raw == null) return null;
        if (!(raw instanceof Path path)) {
            throw new IllegalStateException("MinecraftGameProvider has an invalid " + name + " origin");
        }
        return RuntimeClassOriginSnapshot.normalizeOrigin(path);
    }

    private static Object readField(Class<?> providerType, Object provider, String name, Class<?> expectedType)
            throws ReflectiveOperationException {
        Field field = providerType.getDeclaredField(name);
        if (field.getType() != expectedType || !field.trySetAccessible()) {
            throw new IllegalStateException("pinned MinecraftGameProvider field changed: " + name);
        }
        return field.get(provider);
    }
}
