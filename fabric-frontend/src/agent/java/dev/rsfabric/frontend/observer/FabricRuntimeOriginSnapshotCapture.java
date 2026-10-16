package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Adapts the pinned Fabric Loader API and Knot classpath to the origin snapshot. */
final class FabricRuntimeOriginSnapshotCapture {
    private static final String FABRIC_LOADER_API = "net.fabricmc.loader.api.FabricLoader";
    private static final String FABRIC_LOADER_IMPL = "net.fabricmc.loader.impl.FabricLoaderImpl";
    private static final String MOD_CONTAINER_API = "net.fabricmc.loader.api.ModContainer";
    private static final String MOD_CONTAINER_IMPL = "net.fabricmc.loader.impl.ModContainerImpl";
    private static final String MOD_CANDIDATE_IMPL = "net.fabricmc.loader.impl.discovery.ModCandidateImpl";
    private static final String MOD_ORIGIN_API = "net.fabricmc.loader.api.metadata.ModOrigin";
    private static final String MOD_METADATA_API = "net.fabricmc.loader.api.metadata.ModMetadata";
    private static final String LAUNCHER_BASE = "net.fabricmc.loader.impl.launch.FabricLauncherBase";
    private static final String LAUNCHER_API = "net.fabricmc.loader.impl.launch.FabricLauncher";
    private static final String KNOT_CLASS_LOADER = "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String KNOT_CLASS_DELEGATE = "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate";
    private static final String KNOT = "net.fabricmc.loader.impl.launch.knot.Knot";
    private static final String MINECRAFT_GAME_PROVIDER =
            "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider";
    private static final String FABRIC_LOADER_MOD_ID = "fabricloader";
    private static final String RUNTIME_ORIGIN_PROBE_PROPERTY = "rsfabric.observer.runtimeOriginSnapshotProbe";
    private static final int MAX_MODS = RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumOrigins();
    private static final int MAX_SOURCE_PATHS_PER_MOD = 4096;
    private static final int MAX_TARGET_CLASS_PATH_ENTRIES = 8192;
    private static final int MAX_ORIGIN_ASSOCIATIONS = 65536;
    private static final int MAX_NESTED_ENTRIES_PER_ARCHIVE = 100_000;
    private static final long MAX_TOTAL_NESTED_ARCHIVE_ENTRIES = 500_000L;
    private static final long MAX_NESTED_PARENT_ARCHIVE_BYTES = 512L * 1024 * 1024;
    private static final long MAX_NESTED_ARTIFACT_BYTES = 256L * 1024 * 1024;
    private static final long MAX_TOTAL_NESTED_COMPARE_BYTES = 1024L * 1024 * 1024;

    private FabricRuntimeOriginSnapshotCapture() {}

    static RuntimeClassOriginSnapshot capture(
            Class<?> authenticatedKnotClass,
            Function<Object, Object> candidateForContainer,
            Function<Object, FabricNestedModLineage.SourceFingerprint> nestedSourceFingerprintForCandidate,
            Consumer<RuntimeClassOriginSnapshot> publish) {
        if (authenticatedKnotClass == null
                || !KNOT.equals(authenticatedKnotClass.getName())
                || authenticatedKnotClass.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("authenticated Fabric Knot class is unavailable");
        }
        if (candidateForContainer == null) {
            throw new IllegalArgumentException("authenticated Fabric candidate lookup is required");
        }
        if (nestedSourceFingerprintForCandidate == null) {
            throw new IllegalArgumentException("authenticated nested Mod source fingerprint lookup is required");
        }
        if (publish == null) {
            throw new IllegalArgumentException("runtime class-origin snapshot publisher is required");
        }
        try {
            if (trustedClass(KNOT, authenticatedKnotClass) != authenticatedKnotClass) {
                throw new IllegalStateException("authenticated Knot class identity does not match Fabric Loader");
            }
            Class<?> delegateType = trustedClass(KNOT_CLASS_DELEGATE, authenticatedKnotClass);
            Class<?> targetType = trustedClass(KNOT_CLASS_LOADER, authenticatedKnotClass);
            Object activeLauncher = activeKnotLauncher(authenticatedKnotClass);
            ClassLoader targetLoader = targetClassLoader(authenticatedKnotClass, activeLauncher);
            Object delegate = targetClassPathDelegate(targetLoader, targetType, delegateType);
            synchronized (delegate) {
                if (Boolean.getBoolean(RUNTIME_ORIGIN_PROBE_PROPERTY)) {
                    RuntimeClassPathMutationRaceProbe.start(
                            targetLoader,
                            Path.of(System.getProperty("user.dir")));
                }
                RuntimeClassPathMutationRaceProbe.verifyMutationWaitsForCaptureLock();
                RuntimeClassOriginSnapshot snapshot = captureWhileClassPathLocked(
                        authenticatedKnotClass, candidateForContainer, nestedSourceFingerprintForCandidate,
                        activeLauncher, targetLoader, delegate,
                        targetType, delegateType);
                publish.accept(snapshot);
                return snapshot;
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not capture the resolved Fabric class-origin inventory", error);
        }
    }

    private static RuntimeClassOriginSnapshot captureWhileClassPathLocked(
            Class<?> authenticatedKnotClass,
            Function<Object, Object> candidateForContainer,
            Function<Object, FabricNestedModLineage.SourceFingerprint> nestedSourceFingerprintForCandidate,
            Object activeLauncher,
            ClassLoader targetLoader,
            Object delegate,
            Class<?> targetType,
            Class<?> delegateType)
            throws ReflectiveOperationException {
            Class<?> fabricLoaderType = trustedClass(FABRIC_LOADER_API, authenticatedKnotClass);
            Class<?> fabricLoaderImplementation = trustedClass(FABRIC_LOADER_IMPL, authenticatedKnotClass);
            Class<?> modCandidateImplementation = trustedClass(MOD_CANDIDATE_IMPL, authenticatedKnotClass);
            Class<?> modContainerImplementation = trustedClass(MOD_CONTAINER_IMPL, authenticatedKnotClass);
            Class<?> modContainerType = trustedClass(MOD_CONTAINER_API, authenticatedKnotClass);
            Class<?> modOriginType = trustedClass(MOD_ORIGIN_API, authenticatedKnotClass);
            Class<?> modMetadataType = trustedClass(MOD_METADATA_API, authenticatedKnotClass);
            Class<?> launcherType = trustedClass(LAUNCHER_API, authenticatedKnotClass);
            if (targetLoader.getClass() != targetType || delegate.getClass() != delegateType) {
                throw new IllegalStateException("Fabric returned a classpath object from an unexpected loader identity");
            }
            Object fabricLoader = invoke(fabricLoaderType.getMethod("getInstance"), null);
            if (fabricLoader.getClass() != fabricLoaderImplementation) {
                throw new IllegalStateException("FabricLoader singleton has an unexpected implementation identity");
            }
            requireAuthenticatedKnotLauncher(authenticatedKnotClass, activeLauncher);
            Method getAllMods = fabricLoaderType.getMethod("getAllMods");
            Method getMetadata = modContainerType.getMethod("getMetadata");
            Method getId = modMetadataType.getMethod("getId");
            Method getType = modMetadataType.getMethod("getType");
            Method getCodeSourcePaths = modContainerImplementation.getMethod("getCodeSourcePaths");
            Method getOrigin = modContainerType.getMethod("getOrigin");
            Method getKind = modOriginType.getMethod("getKind");
            Method getOriginPaths = modOriginType.getMethod("getPaths");
            Method getParentModId = modOriginType.getMethod("getParentModId");
            Method getParentSubLocation = modOriginType.getMethod("getParentSubLocation");
            Method getCandidateId = modCandidateImplementation.getMethod("getId");
            Method getCandidatePaths = modCandidateImplementation.getMethod("getPaths");
            Method getCandidateOriginPaths = modCandidateImplementation.getMethod("getOriginPaths");
            Method getCandidateParentMods = modCandidateImplementation.getMethod("getParentMods");
            Method getCandidateLocalPath = modCandidateImplementation.getMethod("getLocalPath");

            Object rawMods = invoke(getAllMods, fabricLoader);
            if (!(rawMods instanceof Iterable<?> mods)) {
                throw new IllegalStateException("Fabric Loader returned an invalid Mod inventory");
            }
            List<ModInfo> containers = new ArrayList<>();
            Map<String, ModInfo> containersById = new HashMap<>();
            Map<Object, ModInfo> containersByCandidate = new java.util.IdentityHashMap<>();
            for (Object container : mods) {
                if (containers.size() >= MAX_MODS) {
                    throw new IllegalStateException("Fabric Mod inventory exceeded its bounded capacity");
                }
                if (container == null || container.getClass() != modContainerImplementation) {
                    throw new IllegalStateException("Fabric returned a ModContainer from an unexpected class identity");
                }
                Object candidate = candidateForContainer.apply(container);
                if (candidate == null || candidate.getClass() != modCandidateImplementation
                        || containersByCandidate.containsKey(candidate)) {
                    throw new IllegalStateException("Fabric returned a missing or duplicate loader candidate association");
                }
                Object metadata = invoke(getMetadata, container);
                Object rawId = invoke(getId, metadata);
                Object rawType = invoke(getType, metadata);
                Object candidateId = invoke(getCandidateId, candidate);
                if (!(rawId instanceof String modId) || modId.isBlank()
                        || !(rawType instanceof String modType) || modType.isBlank()
                        || !modId.equals(candidateId)
                        || containersById.containsKey(modId)) {
                    throw new IllegalStateException("Fabric returned a missing or duplicate Mod identity");
                }
                List<Path> candidatePaths = readCandidatePaths(getCandidatePaths, candidate, modId);
                List<Path> candidateOriginPaths = readOptionalCandidatePaths(
                        getCandidateOriginPaths, candidate, modId);
                boolean classPathMod = !modId.equals(FABRIC_LOADER_MOD_ID) && !modType.equals("builtin");
                List<Path> codeSourcePaths = classPathMod
                        ? readCodeSourcePaths(getCodeSourcePaths, container, modId)
                        : List.of();
                if (classPathMod && !candidatePaths.equals(codeSourcePaths)) {
                    throw new IllegalStateException(
                            "Fabric ModContainer runtime paths differ from its exact loader candidate: " + modId);
                }
                Object origin = invoke(getOrigin, container);
                String kind = String.valueOf(invoke(getKind, origin));
                String parentModId = null;
                String parentSubLocation = null;
                Object parentCandidate = null;
                FabricNestedModLineage.SourceFingerprint nestedSourceFingerprint = null;
                if (kind.equals("NESTED")) {
                    Object rawParentModId = invoke(getParentModId, origin);
                    Object rawParentSubLocation = invoke(getParentSubLocation, origin);
                    if (!(rawParentModId instanceof String parentId)
                            || !(rawParentSubLocation instanceof String subLocation)) {
                        throw new IllegalStateException("Fabric returned an invalid nested Mod origin: " + modId);
                    }
                    parentModId = parentId;
                    parentSubLocation = subLocation;
                    Object rawCandidateLocalPath = invoke(getCandidateLocalPath, candidate);
                    if (candidateOriginPaths != null || !(rawCandidateLocalPath instanceof String candidateLocalPath)) {
                        throw new IllegalStateException("nested Mod source lineage differs from its loader candidate: " + modId);
                    }
                    List<?> parentCandidates = readCandidateCollection(getCandidateParentMods, candidate, modId);
                    Object candidateParentId = parentCandidates.size() == 1
                                    && parentCandidates.get(0) != null
                                    && parentCandidates.get(0).getClass() == modCandidateImplementation
                            ? invoke(getCandidateId, parentCandidates.get(0))
                            : null;
                    parentCandidate = FabricNestedModLineage.requireExactParentCandidate(
                            modId, parentId, subLocation,
                            candidateParentId instanceof String id ? id : null,
                            candidateLocalPath, parentCandidates, modCandidateImplementation);
                    nestedSourceFingerprint = nestedSourceFingerprintForCandidate.apply(candidate);
                    if (nestedSourceFingerprint == null || nestedSourceFingerprint.sha256().length != 32) {
                        throw new IllegalStateException(
                                "nested Mod candidate has no pre-Mixin source SHA-256: " + modId);
                    }
                } else if (!kind.equals("PATH")) {
                    throw new IllegalStateException("Fabric returned an unsupported Mod origin kind: " + kind);
                } else {
                    List<Path> originPaths = readOriginPaths(getOriginPaths, origin, modId);
                    if (candidateOriginPaths == null || !candidateOriginPaths.equals(originPaths)) {
                        throw new IllegalStateException("path Mod source lineage differs from its loader candidate: " + modId);
                    }
                }
                ModInfo info = new ModInfo(
                        modId, modType, codeSourcePaths, kind, parentModId, parentSubLocation,
                        candidate, candidateOriginPaths, parentCandidate, nestedSourceFingerprint);
                containers.add(info);
                containersById.put(modId, info);
                containersByCandidate.put(candidate, info);
            }
            if (containers.isEmpty()) {
                throw new IllegalStateException("Fabric returned an empty Mod inventory");
            }

            KnotClassPath knotClassPath = targetClassPath(
                    targetLoader, delegate, targetType, delegateType);
            List<Path> targetClassPath = knotClassPath.targetPaths();
            Class<?> minecraftGameProviderType = trustedClass(MINECRAFT_GAME_PROVIDER, authenticatedKnotClass);
            Object gameProvider = invoke(fabricLoaderImplementation.getMethod("getGameProvider"), fabricLoader);
            if (gameProvider == null || gameProvider.getClass() != minecraftGameProviderType) {
                throw new IllegalStateException("Fabric selected an unexpected Minecraft game provider");
            }
            Object gameId = invoke(minecraftGameProviderType.getMethod("getGameId"), gameProvider);
            Object gameVersion = invoke(minecraftGameProviderType.getMethod("getNormalizedGameVersion"), gameProvider);
            if (!(gameId instanceof String exactGameId) || !exactGameId.equals("minecraft")
                    || !(gameVersion instanceof String normalizedGameVersion) || normalizedGameVersion.isBlank()) {
                throw new IllegalStateException("Fabric Minecraft game provider returned an incomplete runtime identity");
            }
            MinecraftGameProviderRuntimeArtifacts.Capture providerArtifacts =
                    MinecraftGameProviderRuntimeArtifacts.capture(
                            minecraftGameProviderType, gameProvider, normalizedGameVersion, targetClassPath);
            MinecraftGameProviderRuntimeArtifacts.requireParentClassPathMatch(
                    providerArtifacts.validParentClassPath(), knotClassPath.parentPaths());
            Set<Path> targetClassPathSet = Set.copyOf(targetClassPath);
            List<RuntimeClassOriginSnapshot.ArtifactRoot> roots = new ArrayList<>();
            Set<OriginAssociation> associations = new LinkedHashSet<>();
            NestedVerificationBudget nestedBudget = new NestedVerificationBudget();
            Map<Path, byte[]> nestedOutputDigests = new HashMap<>();
            for (ModInfo mod : containers) {
                if (mod.modId().equals(FABRIC_LOADER_MOD_ID) || mod.modType().equals("builtin")) {
                    continue;
                }
                if (mod.codeSourcePaths().isEmpty()) {
                    throw new IllegalStateException("Fabric Mod has no classpath origins: " + mod.modId());
                }
                for (Path path : mod.codeSourcePaths()) {
                    if (!targetClassPathSet.contains(path)) {
                        throw new IllegalStateException(
                                "Fabric Mod source is absent from the target class path: " + mod.modId() + " " + path);
                    }
                    if (associations.add(new OriginAssociation(mod.modId(), path))) {
                        if (associations.size() > MAX_ORIGIN_ASSOCIATIONS) {
                            throw new IllegalStateException("Fabric Mod/source associations exceeded their bounded capacity");
                        }
                        roots.add(new RuntimeClassOriginSnapshot.ArtifactRoot(mod.modId(), path));
                    }
                }
                if (mod.originKind().equals("NESTED")) {
                    ModInfo parent = containersById.get(mod.parentModId());
                    if (parent == null || parent.codeSourcePaths().isEmpty()) {
                        throw new IllegalStateException(
                                "Fabric nested Mod has no discoverable parent source: " + mod.modId());
                    }
                    ModInfo exactParent = containersByCandidate.get(mod.parentCandidate());
                    if (exactParent != parent) {
                        throw new IllegalStateException("nested Mod parent candidate association is ambiguous: " + mod.modId());
                    }
                    Path nestedArtifact = mod.codeSourcePaths().get(0);
                    byte[] outputDigest = verifyNestedArtifact(parent, mod, nestedBudget);
                    System.err.println("RS_FABRIC_NESTED_ORIGIN_SHA256_BOUND source_sha256="
                            + java.util.HexFormat.of().formatHex(mod.nestedSourceFingerprint().sha256()));
                    if (nestedOutputDigests.putIfAbsent(nestedArtifact, outputDigest) != null) {
                        throw new IllegalStateException("nested Mods share an ambiguous runtime output artifact: " + mod.modId());
                    }
                }
            }
            if (roots.isEmpty()) {
                throw new IllegalStateException("Fabric Mod inventory has no target classpath sources");
            }
            Set<Path> modOrigins = new HashSet<>();
            for (RuntimeClassOriginSnapshot.ArtifactRoot root : roots) modOrigins.add(root.path());
            RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                    roots,
                    targetLoader,
                    targetClassPath,
                    providerArtifacts.runtimeRootsForSnapshot(modOrigins),
                    providerArtifacts.expansionPlan(),
                    knotClassPath.parentPaths(),
                    authenticatedKnotClass.getClassLoader(),
                    RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
            URL knotCodeSource = authenticatedKnotClass.getProtectionDomain() == null
                    || authenticatedKnotClass.getProtectionDomain().getCodeSource() == null
                    ? null
                    : authenticatedKnotClass.getProtectionDomain().getCodeSource().getLocation();
            if (snapshot.parentOriginForLocation(knotCodeSource) == null) {
                throw new IllegalStateException("authenticated Knot class is outside the captured parent class path");
            }
            for (Map.Entry<Path, byte[]> nestedOutput : nestedOutputDigests.entrySet()) {
                byte[] afterSnapshot = sha256Artifact(nestedOutput.getKey(), nestedBudget);
                if (!Arrays.equals(nestedOutput.getValue(), afterSnapshot)) {
                    throw new IllegalStateException(
                            "nested runtime artifact changed while the origin snapshot was captured: " + nestedOutput.getKey());
                }
            }
            return snapshot;
    }

    static FabricNestedModLineage.SourceFingerprint captureNestedCandidateSourceFingerprintFromBytes(
            Object candidate, Class<?> candidateType, ByteBuffer sourceBytes,
            FabricNestedModLineage.Budget sourceBudget)
            throws ReflectiveOperationException {
        if (candidate == null || candidateType == null || candidate.getClass() != candidateType
                || !candidateType.getName().equals(MOD_CANDIDATE_IMPL) || sourceBytes == null) {
            throw new IllegalStateException("nested source fingerprint candidate identity is not authenticated");
        }
        Object rawOriginPaths = invoke(candidateType.getMethod("getOriginPaths"), candidate);
        if (rawOriginPaths != null) return null;
        Field hashField = candidateType.getDeclaredField("hash");
        hashField.setAccessible(true);
        long loaderHash = hashField.getLong(candidate);
        long expectedSize = loaderHash & 0xffff_ffffL;
        long expectedCrc32 = loaderHash >>> 32;
        String modId = String.valueOf(invoke(candidateType.getMethod("getId"), candidate));
        return FabricNestedModLineage.fingerprintCandidateBytes(
                sourceBytes, expectedCrc32, expectedSize, sourceBudget, modId);
    }

    private static List<Path> readCodeSourcePaths(Method getCodeSourcePaths, Object container, String modId)
            throws ReflectiveOperationException {
        Object rawPaths = invoke(getCodeSourcePaths, container);
        if (!(rawPaths instanceof Iterable<?> paths)) {
            throw new IllegalStateException("Fabric Loader returned invalid classpath sources: " + modId);
        }
        LinkedHashSet<Path> uniquePaths = new LinkedHashSet<>();
        int references = 0;
        for (Object rawPath : paths) {
            if (++references > MAX_SOURCE_PATHS_PER_MOD) {
                throw new IllegalStateException("Fabric Mod classpath source list exceeded its bounded capacity: " + modId);
            }
            if (!(rawPath instanceof Path path)) {
                throw new IllegalStateException("Fabric Loader returned a non-path classpath source: " + modId);
            }
            uniquePaths.add(RuntimeClassOriginSnapshot.normalizeOrigin(path));
        }
        return List.copyOf(uniquePaths);
    }

    private static List<Path> readCandidatePaths(Method getPaths, Object candidate, String modId)
            throws ReflectiveOperationException {
        Object rawPaths = invoke(getPaths, candidate);
        if (!(rawPaths instanceof Iterable<?> paths)) {
            throw new IllegalStateException("Fabric candidate returned invalid runtime paths: " + modId);
        }
        return normalizePathList(paths, modId, "candidate runtime");
    }

    private static List<Path> readOptionalCandidatePaths(Method getOriginPaths, Object candidate, String modId)
            throws ReflectiveOperationException {
        Object rawPaths = invoke(getOriginPaths, candidate);
        if (rawPaths == null) return null;
        if (!(rawPaths instanceof Iterable<?> paths)) {
            throw new IllegalStateException("Fabric candidate returned invalid origin paths: " + modId);
        }
        return normalizePathList(paths, modId, "candidate origin");
    }

    private static List<Path> readOriginPaths(Method getOriginPaths, Object origin, String modId)
            throws ReflectiveOperationException {
        Object rawPaths = invoke(getOriginPaths, origin);
        if (!(rawPaths instanceof Iterable<?> paths)) {
            throw new IllegalStateException("Fabric path origin returned invalid paths: " + modId);
        }
        return normalizePathList(paths, modId, "ModOrigin");
    }

    private static List<Path> normalizePathList(Iterable<?> paths, String modId, String sourceDescription) {
        LinkedHashSet<Path> normalizedPaths = new LinkedHashSet<>();
        int count = 0;
        for (Object rawPath : paths) {
            if (++count > MAX_SOURCE_PATHS_PER_MOD || !(rawPath instanceof Path path)) {
                throw new IllegalStateException("Fabric returned invalid " + sourceDescription + " paths: " + modId);
            }
            normalizedPaths.add(RuntimeClassOriginSnapshot.normalizeOrigin(path));
        }
        if (normalizedPaths.isEmpty()) {
            throw new IllegalStateException("Fabric returned empty " + sourceDescription + " paths: " + modId);
        }
        return List.copyOf(normalizedPaths);
    }

    private static List<?> readCandidateCollection(Method getter, Object candidate, String modId)
            throws ReflectiveOperationException {
        Object rawCandidates = invoke(getter, candidate);
        if (!(rawCandidates instanceof Iterable<?> values)) {
            throw new IllegalStateException("Fabric candidate returned an invalid parent collection: " + modId);
        }
        List<Object> result = new ArrayList<>();
        for (Object value : values) {
            if (result.size() >= MAX_SOURCE_PATHS_PER_MOD) {
                throw new IllegalStateException("Fabric candidate parent collection exceeded its limit: " + modId);
            }
            result.add(value);
        }
        return List.copyOf(result);
    }

    private static Class<?> trustedClass(String className, Class<?> authenticatedKnotClass)
            throws ClassNotFoundException {
        ClassLoader trustedLoader = authenticatedKnotClass.getClassLoader();
        Class<?> type = Class.forName(className, false, trustedLoader);
        if (type.getClassLoader() != trustedLoader || !type.getName().equals(className)
                || !sameCodeSource(type, authenticatedKnotClass)) {
            throw new IllegalStateException("Fabric class is not defined by the authenticated Loader: " + className);
        }
        return type;
    }

    private static boolean sameCodeSource(Class<?> candidate, Class<?> trustedAnchor) {
        if (candidate.getProtectionDomain() == null || trustedAnchor.getProtectionDomain() == null
                || candidate.getProtectionDomain().getCodeSource() == null
                || trustedAnchor.getProtectionDomain().getCodeSource() == null) {
            return false;
        }
        return candidate.getProtectionDomain().getCodeSource().getLocation().equals(
                trustedAnchor.getProtectionDomain().getCodeSource().getLocation());
    }

    private static Object activeKnotLauncher(Class<?> authenticatedKnotClass)
            throws ReflectiveOperationException {
        Class<?> launcherBaseType = trustedClass(LAUNCHER_BASE, authenticatedKnotClass);
        Object launcher = invoke(launcherBaseType.getMethod("getLauncher"), null);
        requireAuthenticatedKnotLauncher(authenticatedKnotClass, launcher);
        return launcher;
    }

    private static ClassLoader targetClassLoader(Class<?> authenticatedKnotClass, Object launcher)
            throws ReflectiveOperationException {
        requireAuthenticatedKnotLauncher(authenticatedKnotClass, launcher);
        Class<?> launcherType = trustedClass(LAUNCHER_API, authenticatedKnotClass);
        Object rawLoader = invoke(launcherType.getMethod("getTargetClassLoader"), launcher);
        if (!(rawLoader instanceof ClassLoader targetLoader)) {
            throw new IllegalStateException("Fabric Launcher returned no target ClassLoader");
        }
        Class<?> knotTargetType = trustedClass(KNOT_CLASS_LOADER, authenticatedKnotClass);
        requireSupportedTargetClass(targetLoader.getClass(), knotTargetType);
        return targetLoader;
    }

    static void requireSupportedTargetClass(Class<?> targetClass, Class<?> knotTargetType) {
        if (targetClass == null || knotTargetType == null || targetClass != knotTargetType) {
            throw new IllegalStateException("Fabric Launcher returned a target from an unsupported Class identity");
        }
    }

    static void requireAuthenticatedKnotLauncher(Class<?> authenticatedKnotClass, Object launcher) {
        if (launcher == null || launcher.getClass() != authenticatedKnotClass) {
            throw new IllegalStateException("active Fabric Launcher is not the authenticated Knot");
        }
    }

    private static Object targetClassPathDelegate(
            ClassLoader targetLoader, Class<?> targetType, Class<?> delegateType) throws ReflectiveOperationException {
        if (targetLoader.getClass() != targetType) {
            throw new IllegalStateException("Knot target loader has an unexpected Class identity");
        }
        Field delegateField = targetLoader.getClass().getDeclaredField("delegate");
        delegateField.setAccessible(true);
        Object delegate = delegateField.get(targetLoader);
        if (delegate == null || delegate.getClass() != delegateType) {
            throw new IllegalStateException("Knot target loader has an unexpected classpath delegate");
        }
        return delegate;
    }

    private static KnotClassPath targetClassPath(
            ClassLoader targetLoader, Object delegate, Class<?> targetType, Class<?> delegateType)
            throws ReflectiveOperationException {
        if (targetLoader.getClass() != targetType || delegate == null || delegate.getClass() != delegateType) {
            throw new IllegalStateException("Knot classpath object identity changed during capture");
        }
        ClassLoader urlSourceLoader;
        Class<?> dynamicUrlLoaderType = trustedClass(KNOT_CLASS_LOADER + "$DynamicURLClassLoader", targetType);
        urlSourceLoader = targetLoader.getParent();
        if (urlSourceLoader == null || urlSourceLoader.getClass() != dynamicUrlLoaderType) {
            throw new IllegalStateException("Knot target loader has an unexpected local URL loader");
        }
        if (!(urlSourceLoader instanceof URLClassLoader urls)) {
            throw new IllegalStateException("Knot target classpath is not backed by a URLClassLoader");
        }
        URL[] rawUrls = urls.getURLs();
        if (rawUrls.length == 0 || rawUrls.length > MAX_TARGET_CLASS_PATH_ENTRIES) {
            throw new IllegalStateException("Knot target classpath is empty or exceeded its bounded capacity");
        }
        List<Path> orderedPaths = new ArrayList<>(rawUrls.length);
        Set<Path> orderedPathSet = new HashSet<>();
        for (URL url : rawUrls) {
            Path path = pathFromFileUrl(url);
            Path normalized = RuntimeClassOriginSnapshot.normalizeOrigin(path);
            if (!orderedPathSet.add(normalized)) {
                throw new IllegalStateException("Knot target classpath contains a duplicate URL: " + normalized);
            }
            orderedPaths.add(normalized);
        }

        Field sourcesField = delegate.getClass().getDeclaredField("codeSources");
        sourcesField.setAccessible(true);
        Object rawSources = sourcesField.get(delegate);
        if (!(rawSources instanceof Set<?> sources) || sources.size() != orderedPathSet.size()) {
            throw new IllegalStateException("Knot delegate and URL classpath have different source inventories");
        }
        Set<Path> delegatePathSet = new HashSet<>();
        for (Object source : sources) {
            if (!(source instanceof Path path)) {
                throw new IllegalStateException("Knot delegate contains a non-path classpath source");
            }
            delegatePathSet.add(RuntimeClassOriginSnapshot.normalizeOrigin(path));
        }
        if (!delegatePathSet.equals(orderedPathSet)) {
            throw new IllegalStateException("Knot delegate and URL classpath source paths do not match");
        }
        Field parentSourcesField = delegate.getClass().getDeclaredField("validParentCodeSources");
        if (parentSourcesField.getType() != Set.class || !parentSourcesField.trySetAccessible()) {
            throw new IllegalStateException("pinned Knot delegate parent classpath field changed");
        }
        Object rawParentSources = parentSourcesField.get(delegate);
        if (!(rawParentSources instanceof Set<?> parentSources)
                || parentSources.size() > MAX_TARGET_CLASS_PATH_ENTRIES) {
            throw new IllegalStateException("Knot delegate has an invalid parent classpath inventory");
        }
        List<Path> parentPaths = new ArrayList<>(parentSources.size());
        Set<Path> parentPathSet = new HashSet<>();
        for (Object source : parentSources) {
            if (!(source instanceof Path path)) {
                throw new IllegalStateException("Knot delegate parent classpath contains a non-path source");
            }
            Path normalized = RuntimeClassOriginSnapshot.normalizeOrigin(path);
            if (!parentPathSet.add(normalized)) {
                throw new IllegalStateException("Knot delegate parent classpath contains a duplicate source");
            }
            parentPaths.add(normalized);
        }
        parentPaths.sort(java.util.Comparator.comparing(Path::toString));
        return new KnotClassPath(orderedPaths, parentPaths);
    }

    private static Path pathFromFileUrl(URL url) throws ReflectiveOperationException {
        try {
            URI uri = url.toURI();
            if (!"file".equals(uri.getScheme()) || uri.getAuthority() != null
                    || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalStateException("Knot target classpath contains a non-local URL: " + url);
            }
            return Path.of(uri);
        } catch (Exception error) {
            if (error instanceof IllegalStateException illegalState) throw illegalState;
            throw new IllegalStateException("Knot target classpath contains an invalid file URL: " + url, error);
        }
    }

    private static byte[] verifyNestedArtifact(ModInfo parent, ModInfo child, NestedVerificationBudget budget) {
        FabricNestedModLineage.SourceFingerprint earlySourceFingerprint = child.nestedSourceFingerprint();
        if (earlySourceFingerprint == null || earlySourceFingerprint.sha256().length != 32) {
            throw new IllegalStateException("nested Mod source was not SHA-256-bound during candidate association: "
                    + child.modId());
        }
        if (child.codeSourcePaths().size() != 1) {
            throw new IllegalStateException("nested Fabric Mod has multiple classpath artifacts: " + child.modId());
        }
        Path nestedArtifact = child.codeSourcePaths().get(0);
        if (!Files.isRegularFile(nestedArtifact, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("nested Fabric Mod artifact is not a regular file: " + child.modId());
        }
        long loaderHash;
        try {
            Field hashField = child.candidate().getClass().getDeclaredField("hash");
            hashField.setAccessible(true);
            loaderHash = hashField.getLong(child.candidate());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not read pinned Fabric nested candidate fingerprint: " + child.modId(), error);
        }
        long expectedSize = loaderHash & 0xffffffffL;
        long expectedCrc = loaderHash >>> 32;
        if (expectedSize <= 0 || expectedSize > MAX_NESTED_ARTIFACT_BYTES || expectedCrc < 0
                || earlySourceFingerprint.size() != expectedSize
                || earlySourceFingerprint.crc32() != expectedCrc) {
            throw new IllegalStateException("nested Fabric Mod artifact exceeded its byte budget: " + child.modId());
        }

        int sourceMatches = 0;
        for (Path parentSource : parent.codeSourcePaths()) {
            if (Files.isDirectory(parentSource, LinkOption.NOFOLLOW_LINKS)) {
                Path nestedPath = parentSource.resolve(child.parentSubLocation()).normalize();
                if (!nestedPath.startsWith(parentSource)) {
                    throw new IllegalStateException("nested Mod path escapes its parent source: " + child.modId());
                }
                if (!Files.exists(nestedPath, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Path normalizedNestedPath = RuntimeClassOriginSnapshot.normalizeOrigin(nestedPath);
                if (!normalizedNestedPath.startsWith(parentSource)
                        || !Files.isRegularFile(normalizedNestedPath, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("nested Mod path is not a regular parent artifact: " + child.modId());
                }
                try {
                    try (InputStream parentBytes = Files.newInputStream(normalizedNestedPath)) {
                        ArtifactFingerprint fingerprint = fingerprint(parentBytes, MAX_NESTED_ARTIFACT_BYTES, budget, child.modId());
                        if (fingerprint.size() == expectedSize && fingerprint.crc32() == expectedCrc) {
                            if (!Arrays.equals(fingerprint.sha256(), earlySourceFingerprint.sha256())) {
                                throw new IllegalStateException(
                                        "nested Mod parent entry changed after loader candidate association: " + child.modId());
                            }
                            sourceMatches++;
                        }
                    }
                } catch (IOException error) {
                    throw new IllegalStateException("could not verify nested Mod directory entry: " + child.modId(), error);
                }
            } else if (Files.isRegularFile(parentSource, LinkOption.NOFOLLOW_LINKS)) {
                sourceMatches += verifyNestedArchiveEntry(
                        parentSource, child.parentSubLocation(), expectedCrc, expectedSize,
                        earlySourceFingerprint, child.modId(), budget);
            }
            if (sourceMatches > 1) {
                throw new IllegalStateException("nested Fabric Mod origin is ambiguous: " + child.modId());
            }
        }
        if (sourceMatches != 1) {
            throw new IllegalStateException("nested Fabric Mod candidate fingerprint does not match its exact parent origin: " + child.modId());
        }
        return sha256Artifact(nestedArtifact, budget);
    }

    private static int verifyNestedArchiveEntry(
            Path parentArchive,
            String subLocation,
            long expectedCrc,
            long expectedSize,
            FabricNestedModLineage.SourceFingerprint earlySourceFingerprint,
            String modId,
            NestedVerificationBudget budget) {
        try {
            long archiveSize = Files.size(parentArchive);
            if (archiveSize < 0 || archiveSize > MAX_NESTED_PARENT_ARCHIVE_BYTES) {
                throw new IllegalStateException("nested Mod parent archive exceeded its byte budget: " + modId);
            }
            try (ZipFile archive = new ZipFile(parentArchive.toFile())) {
                ZipEntry match = null;
                int matchingEntries = 0;
                var entries = archive.entries();
                int perArchiveEntries = 0;
                while (entries.hasMoreElements()) {
                    if (++perArchiveEntries > MAX_NESTED_ENTRIES_PER_ARCHIVE) {
                        throw new IllegalStateException("nested Mod parent archive exceeded its entry budget: " + modId);
                    }
                    budget.visitArchiveEntry(modId);
                    ZipEntry entry = entries.nextElement();
                    if (entry.getName().equals(subLocation)) {
                        match = entry;
                        matchingEntries++;
                    }
                }
                if (matchingEntries > 1) {
                    throw new IllegalStateException("nested Mod parent archive contains a duplicate path: " + modId);
                }
                if (match == null || match.isDirectory() || match.getSize() != expectedSize
                        || match.getCrc() != expectedCrc) {
                    return 0;
                }
                try (InputStream parentBytes = archive.getInputStream(match)) {
                    ArtifactFingerprint actual = fingerprint(
                            parentBytes, MAX_NESTED_ARTIFACT_BYTES, budget, modId);
                    if (actual.size() == expectedSize && actual.crc32() == expectedCrc) {
                        if (!Arrays.equals(actual.sha256(), earlySourceFingerprint.sha256())) {
                            throw new IllegalStateException(
                                    "nested Mod parent entry changed after loader candidate association: " + modId);
                        }
                        return 1;
                    }
                    return 0;
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not verify nested Fabric Mod archive entry: " + modId, error);
        }
    }

    private static ArtifactFingerprint fingerprint(
            InputStream input, long maximumBytes, NestedVerificationBudget budget, String modId) throws IOException {
        CRC32 crc = new CRC32();
        MessageDigest sha256;
        try {
            sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is unavailable", impossible);
        }
        byte[] buffer = new byte[8192];
        long size = 0;
        try (input) {
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count == 0) continue;
                size += count;
                if (size > maximumBytes) {
                    throw new IllegalStateException("nested Mod source exceeded its byte budget: " + modId);
                }
                budget.consumeBytes(count, modId);
                crc.update(buffer, 0, count);
                sha256.update(buffer, 0, count);
            }
        }
        return new ArtifactFingerprint(crc.getValue(), size, sha256.digest());
    }

    private static byte[] sha256Artifact(Path artifact, NestedVerificationBudget budget) {
        try {
            long size = Files.size(artifact);
            if (size <= 0 || size > MAX_NESTED_ARTIFACT_BYTES) {
                throw new IllegalStateException("nested runtime artifact exceeded its byte budget: " + artifact);
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            long total = 0;
            try (InputStream input = Files.newInputStream(artifact)) {
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (count == 0) continue;
                    total += count;
                    if (total > MAX_NESTED_ARTIFACT_BYTES) {
                        throw new IllegalStateException("nested runtime artifact changed beyond its byte budget: " + artifact);
                    }
                    budget.consumeBytes(count, artifact.toString());
                    digest.update(buffer, 0, count);
                }
            }
            if (total != size) {
                throw new IllegalStateException("nested runtime artifact changed while it was hashed: " + artifact);
            }
            return digest.digest();
        } catch (IOException error) {
            throw new IllegalStateException("could not hash nested runtime artifact: " + artifact, error);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError("SHA-256 is unavailable", impossible);
        }
    }

    private static Object invoke(Method method, Object receiver, Object... arguments)
            throws ReflectiveOperationException {
        try {
            return method.invoke(receiver, arguments);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof ReflectiveOperationException reflective) {
                throw reflective;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error fatal) {
                throw fatal;
            }
            throw new IllegalStateException("Fabric Loader API call failed: " + method.getName(), cause);
        }
    }

    private record ModInfo(
            String modId,
            String modType,
            List<Path> codeSourcePaths,
            String originKind,
            String parentModId,
            String parentSubLocation,
            Object candidate,
            List<Path> candidateOriginPaths,
            Object parentCandidate,
            FabricNestedModLineage.SourceFingerprint nestedSourceFingerprint) {}

    private record KnotClassPath(List<Path> targetPaths, List<Path> parentPaths) {
        private KnotClassPath {
            targetPaths = List.copyOf(targetPaths);
            parentPaths = List.copyOf(parentPaths);
        }
    }

    private record OriginAssociation(String modId, Path path) {}

    private record ArtifactFingerprint(long crc32, long size, byte[] sha256) {}

    private static final class NestedVerificationBudget {
        private long archiveEntries;
        private long comparedBytes;

        private void visitArchiveEntry(String modId) {
            if (++archiveEntries > MAX_TOTAL_NESTED_ARCHIVE_ENTRIES) {
                throw new IllegalStateException("nested Mod verification exceeded its total entry budget: " + modId);
            }
        }

        private void consumeBytes(int bytes, String modId) {
            if (bytes > MAX_TOTAL_NESTED_COMPARE_BYTES - comparedBytes) {
                throw new IllegalStateException("nested Mod verification exceeded its total byte budget");
            }
            comparedBytes += bytes;
        }
    }
}
