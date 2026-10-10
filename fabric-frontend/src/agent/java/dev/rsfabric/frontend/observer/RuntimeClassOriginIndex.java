package dev.rsfabric.frontend.observer;

import java.io.InputStream;
import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.JarURLConnection;
import java.lang.StackWalker.StackFrame;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/** Bounded startup inventory for packaged classes and their defining loaders. */
final class RuntimeClassOriginIndex {
    record RuntimeLambdaLookupHost(Class<?> lookupClass, long artifactId) {}

    record RuntimeLambdaArtifactSeed(
            Class<?> callerClass,
            long callerArtifactId,
            Class<?> terminalFormatterClass,
            long terminalFormatterArtifactId,
            Class<?> parameterFormatterWarmupClass,
            long parameterFormatterWarmupArtifactId,
            Class<?> shutdownCallbackCancellableClass,
            long shutdownCallbackCancellableArtifactId,
            List<RuntimeLambdaLookupHost> lookupHosts,
            Module lookupModule,
            RuntimeClassOriginIndex originIndex) {
        RuntimeLambdaArtifactSeed {
            lookupHosts = List.copyOf(lookupHosts);
            if (originIndex == null) {
                throw new IllegalArgumentException("early Log4j seed requires its authenticated origin index");
            }
        }

        boolean permitsLookup(Class<?> lookupClass) {
            for (int index = 0; index < lookupHosts.size(); ++index) {
                if (lookupHosts.get(index).lookupClass() == lookupClass) {
                    return true;
                }
            }
            return false;
        }

        boolean permitsLambdaMetafactory(Class<?> directCaller, Class<?> lookupClass) {
            return directCaller == callerClass && permitsLookup(lookupClass);
        }

        boolean permitsSeededLookupSelfPair(Class<?> directCaller, Class<?> lookupClass) {
            if (directCaller == null
                    || directCaller != lookupClass
                    || directCaller.getClassLoader() != callerClass.getClassLoader()
                    || directCaller.getModule() != lookupModule) {
                return false;
            }
            for (RuntimeLambdaLookupHost host : lookupHosts) {
                if (host.lookupClass() == directCaller) {
                    return host.artifactId() > 0;
                }
            }
            return false;
        }

        Set<Long> pinnedBootstrapArtifactIds() {
            Set<Long> artifactIds = new HashSet<>();
            addPositiveArtifactId(artifactIds, callerArtifactId);
            addPositiveArtifactId(artifactIds, terminalFormatterArtifactId);
            addPositiveArtifactId(artifactIds, parameterFormatterWarmupArtifactId);
            addPositiveArtifactId(artifactIds, shutdownCallbackCancellableArtifactId);
            for (RuntimeLambdaLookupHost host : lookupHosts) {
                addPositiveArtifactId(artifactIds, host.artifactId());
            }
            return Set.copyOf(artifactIds);
        }

        private static void addPositiveArtifactId(Set<Long> artifactIds, long artifactId) {
            if (artifactId > 0) {
                artifactIds.add(artifactId);
            }
        }

        boolean permitsFormatterWarmupLambdaMetafactory(Class<?> directCaller, Class<?> lookupClass) {
            if (directCaller == null || directCaller != lookupClass
                    || directCaller.getClassLoader() != callerClass.getClassLoader()
                    || directCaller.getModule() != lookupModule) {
                return false;
            }
            boolean exactEnvironmentIdentity = directCaller.getName().equals(EARLY_LOG4J_ENVIRONMENT_LAMBDA_HOST)
                    && permitsLookup(directCaller);
            boolean exactParameterFormatterIdentity = directCaller == parameterFormatterWarmupClass
                    && parameterFormatterWarmupArtifactId == callerArtifactId;
            if (!exactEnvironmentIdentity && !exactParameterFormatterIdentity) return false;
            for (RuntimeLambdaLookupHost host : lookupHosts) {
                if (host.lookupClass() == directCaller) {
                    return host.artifactId() == callerArtifactId;
                }
            }
            return exactParameterFormatterIdentity;
        }

        boolean permitsShutdownCallbackCancellableWarmup(Class<?> directCaller, Class<?> lookupClass) {
            return directCaller == shutdownCallbackCancellableClass
                    && lookupClass == shutdownCallbackCancellableClass
                    && shutdownCallbackCancellableArtifactId > 0;
        }
    }

    private static final String FABRIC_LOADER_API = "net.fabricmc.loader.api.FabricLoader";
    private static final String PINNED_FABRIC_LOADER_SHA256 =
            "93044e4dd46de5d8136701292f05e868da096d2c9fddb4793e4fdbcc63efc695";
    private static final String PINNED_LOG4J_API_SHA256 =
            "5ccb24ad9f92e768d0bc456d3061a737951262df803e004d2cad096b75a88d60";
    private static final String PINNED_LOG4J_CORE_SHA256 =
            "b4a1796fab7bfc36df015c1b4052459147997e8d215a7199d71d05f9e747e4f4";
    private static final String PINNED_MOJANG_LOGGING_SHA256 =
            "c1756eaf0685da94142bacc84309bb7ccddf65e004638c3299ab645710b5938c";
    private static final String RUNTIME_BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String FABRIC_DEV_LAUNCHER_MAIN = "net.fabricmc.devlaunchinjector.Main";
    private static final int MAXIMUM_CLASS_ENTRY_COUNT = 1_000_000;
    private static final ThreadLocal<Map<String, Path>> SNAPSHOT_CODE_SOURCE_PATHS = new ThreadLocal<>();
    private static final String EARLY_LOG4J_CALLER_CLASS = "org.apache.logging.log4j.util.ServiceLoaderUtil";
    private static final String EARLY_LOG4J_FORMATTER_CLASS =
            "org.apache.logging.log4j.message.ParameterizedNoReferenceMessageFactory";
    private static final String EARLY_LOG4J_ENVIRONMENT_LAMBDA_HOST =
            "org.apache.logging.log4j.util.PropertiesUtil$Environment";
    private static final String EARLY_LOG4J_PARAMETER_FORMATTER_LAMBDA_HOST =
            "org.apache.logging.log4j.message.ParameterFormatter";
    private static final String EARLY_LOG4J_SHUTDOWN_CANCELLABLE_LAMBDA_HOST =
            "org.apache.logging.log4j.core.util.DefaultShutdownCallbackRegistry$RegisteredCancellable";
    private static final List<String> EARLY_LOG4J_LOOKUP_CLASSES = List.of(
            EARLY_LOG4J_ENVIRONMENT_LAMBDA_HOST,
            "org.apache.logging.log4j.util.ProviderUtil",
            "org.apache.logging.log4j.util.ServiceLoaderUtil",
            "org.apache.logging.log4j.util.SortedArrayStringMap",
            "org.apache.logging.log4j.util.StackLocator",
            "org.apache.logging.log4j.util.Strings",
            "org.apache.logging.log4j.core.impl.ThreadContextDataInjector",
            "org.apache.logging.log4j.core.util.WatchManager",
            "com.mojang.logging.LogQueues");
    private static final Set<String> PINNED_RUNTIME_MOD_IDS = Set.of(
            "fabric-api",
            "fabric-api-base",
            "fabric-api-lookup-api-v1",
            "fabric-biome-api-v1",
            "fabric-block-api-v1",
            "fabric-block-view-api-v2",
            "fabric-blockrenderlayer-v1",
            "fabric-client-tags-api-v1",
            "fabric-command-api-v1",
            "fabric-command-api-v2",
            "fabric-commands-v0",
            "fabric-containers-v0",
            "fabric-content-registries-v0",
            "fabric-convention-tags-v1",
            "fabric-crash-report-info-v1",
            "fabric-data-attachment-api-v1",
            "fabric-data-generation-api-v1",
            "fabric-dimensions-v1",
            "fabric-entity-events-v1",
            "fabric-events-interaction-v0",
            "fabric-events-lifecycle-v0",
            "fabric-game-rule-api-v1",
            "fabric-gametest-api-v1",
            "fabric-item-api-v1",
            "fabric-item-group-api-v1",
            "fabric-key-binding-api-v1",
            "fabric-keybindings-v0",
            "fabric-lifecycle-events-v1",
            "fabric-loot-api-v2",
            "fabric-loot-tables-v1",
            "fabric-message-api-v1",
            "fabric-mining-level-api-v1",
            "fabric-model-loading-api-v1",
            "fabric-models-v0",
            "fabric-networking-api-v1",
            "fabric-networking-v0",
            "fabric-object-builder-api-v1",
            "fabric-particles-v1",
            "fabric-recipe-api-v1",
            "fabric-registry-sync-v0",
            "fabric-renderer-api-v1",
            "fabric-renderer-indigo",
            "fabric-renderer-registries-v1",
            "fabric-rendering-data-attachment-v1",
            "fabric-rendering-fluids-v1",
            "fabric-rendering-v0",
            "fabric-rendering-v1",
            "fabric-resource-conditions-api-v1",
            "fabric-resource-loader-v0",
            "fabric-screen-api-v1",
            "fabric-screen-handler-api-v1",
            "fabric-sound-api-v1",
            "fabric-tag-api-v1",
            "fabric-transfer-api-v1",
            "fabric-transitive-access-wideners-v1",
            "fabricloader",
            "mixinextras",
            "rs_fabric_phase8_probe",
            "rs_fabric_frontend_probe");

    private final int maximumEntries;
    private final Set<Path> startupOrigins = new HashSet<>();
    private final Map<Path, Map<String, byte[]>> startupClassEntries = new HashMap<>();
    private final Set<Class<?>> startupLoadedClassIdentities = new HashSet<>();
    private int startupClassEntryCount;
    private volatile Set<Path> modOrigins = new HashSet<>();
    private final Map<Path, Set<String>> modIdsByOrigin = new HashMap<>();
    private final Set<Path> minecraftOrigins = new HashSet<>();
    private final Set<Path> resolvedFabricClassPathOrigins = new HashSet<>();
    private final Set<LoaderIdentity> startupLoaders = new HashSet<>();
    private final Set<LoaderOriginIdentity> startupLoaderOrigins = new HashSet<>();
    private final Set<InfrastructureSource> infrastructureSources = new HashSet<>();
    private final Set<Path> verifiedPinnedFabricLoaderArtifactOrigins = new HashSet<>();
    private final Map<Path, Path> normalizedCodePathInputs = new HashMap<>();
    private final Map<String, Path> refreshedCodeSourcePaths = new HashMap<>();
    private final Set<Path> startupSystemClasspathOrigins = new HashSet<>();
    private final Set<Path> pinnedFabricLoaderOrigins = new HashSet<>();
    private final List<RuntimeLambdaLookupHost> exactRuntimeLambdaHosts = new ArrayList<>();
    private final Set<Path> pinnedBootstrapLoggerArtifactOrigins = new HashSet<>();
    private ClassLoader fabricTargetLoader;
    private boolean fabricLauncherClassPathCaptured;
    private Class<?> fabricLoaderApiClass;
    private FabricClassBytesLookup fabricClassBytesLookup;
    private Supplier<Set<String>> fabricClassTweakerTargets;
    private Set<String> frozenFabricClassTweakerTargets = Set.of();
    private Map<String, byte[]> frozenTweakerClassDigests = Map.of();
    private volatile boolean modOriginsCaptured;
    private int loadedClassCount;

    private RuntimeClassOriginIndex(int maximumEntries) {
        if (maximumEntries < 1) {
            throw new IllegalArgumentException("maximumEntries must be positive");
        }
        this.maximumEntries = maximumEntries;
    }

    static RuntimeClassOriginIndex forTesting(int maximumEntries) {
        RuntimeClassOriginIndex index = new RuntimeClassOriginIndex(maximumEntries);
        index.modOriginsCaptured = true;
        return index;
    }

    static RuntimeClassOriginIndex forTestingWithIncompleteModInventory(int maximumEntries) {
        return new RuntimeClassOriginIndex(maximumEntries);
    }

    static RuntimeClassOriginIndex capture(Instrumentation instrumentation, int maximumEntries) {
        RuntimeClassOriginIndex index = new RuntimeClassOriginIndex(maximumEntries);
        index.captureSystemClasspath();
        Class<?>[] loadedClasses = instrumentation.getAllLoadedClasses();
        index.captureLoadedClasses(loadedClasses);
        index.captureObserverArtifact();
        index.captureSystemLaunchInfrastructure(loadedClasses);
        if (!index.captureFabricModOrigins(loadedClasses, true)) {
            throw new IllegalStateException("Fabric returned no verifiable Mod artifact origins");
        }
        index.refreshStartupLoaders(loadedClasses);
        return index;
    }

    static RuntimeClassOriginIndex captureModOrigins(Instrumentation instrumentation, int maximumEntries) {
        RuntimeClassOriginIndex index = new RuntimeClassOriginIndex(maximumEntries);
        index.captureSystemClasspath();
        Class<?>[] loadedClasses = instrumentation.getAllLoadedClasses();
        index.captureLoadedClasses(loadedClasses);
        index.captureObserverArtifact();
        index.captureSystemLaunchInfrastructure(loadedClasses);
        index.captureFabricModOrigins(loadedClasses, false);
        index.refreshStartupLoaders(loadedClasses);
        return index;
    }

    static RuntimeClassOriginIndex captureProvisionalRuntimeOrigins(
            Instrumentation instrumentation, int maximumEntries, boolean requireRuntimeBridge) {
        RuntimeClassOriginIndex index = new RuntimeClassOriginIndex(maximumEntries);
        Class<?> runtimeBridge = null;
        try {
            runtimeBridge = Class.forName(
                    RUNTIME_BRIDGE_CLASS, false, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException missingRuntimeBridge) {
            if (requireRuntimeBridge) {
                throw new IllegalStateException(
                        "embedded runtime bridge is not available on the system ClassLoader", missingRuntimeBridge);
            }
        }
        Class<?>[] loadedClasses = instrumentation.getAllLoadedClasses();
        index.captureLoadedClasses(loadedClasses);
        index.captureObserverArtifact();
        index.captureSystemLaunchInfrastructure(loadedClasses);
        if (runtimeBridge != null) {
            index.recordRuntimeBridgeInfrastructure(runtimeBridge);
        }
        index.refreshStartupLoaders(loadedClasses);
        return index;
    }

    static RuntimeLambdaArtifactSeed captureEarlyLog4jLambdaSeed(
            Instrumentation instrumentation, int maximumEntries, Object expectedLauncher) {
        RuntimeClassOriginIndex index = new RuntimeClassOriginIndex(maximumEntries);
        Class<?>[] loadedClasses = instrumentation.getAllLoadedClasses();
        index.captureLoadedClasses(loadedClasses);
        Class<?> fabricLoaderType = findFabricLoaderType(loadedClasses);
        if (fabricLoaderType == null) {
            throw new IllegalStateException("Fabric Loader API is unavailable before logger initialization");
        }
        index.recordFabricLoaderInfrastructure(fabricLoaderType);
        try {
            if (!index.captureFabricLauncherClassPath(fabricLoaderType.getClassLoader(), expectedLauncher)) {
                throw new IllegalStateException(
                        "Fabric Launcher classpath is unavailable before logger initialization");
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(
                    "Fabric Launcher classpath could not be authenticated before logger initialization", failure);
        }
        index.refreshStartupLoaders(loadedClasses);
        return index.captureEarlyLog4jLambdaSeed();
    }

    static void warmClassOriginFilesystemPath() {
        Path javaHome = Path.of(System.getProperty("java.home"));
        try (Stream<Path> paths = Files.walk(javaHome, 0)) {
            if (!paths.iterator().hasNext()) {
                throw new IllegalStateException("the Java home directory is unavailable for class-origin warmup");
            }
        } catch (IOException error) {
            throw new IllegalStateException("class-origin filesystem path could not be warmed", error);
        }
    }

    synchronized boolean permits(String internalClassName, ClassLoader loader, ProtectionDomain protectionDomain) {
        if (internalClassName == null || loader == null) {
            return false;
        }
        Path origin = codeSourcePath(protectionDomain);
        if (origin == null
                || !startupOrigins.contains(origin)
                || !startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, new LoaderIdentity(loader)))) {
            return false;
        }
        return matchesStartupClassEntry(origin, internalClassName + ".class");
    }

    synchronized Object[] nativeRuntimeDefinitionRulesSnapshot() {
        Map<String, Path> previousCache = SNAPSHOT_CODE_SOURCE_PATHS.get();
        SNAPSHOT_CODE_SOURCE_PATHS.set(new HashMap<>());
        try {
            return buildNativeRuntimeDefinitionRulesSnapshot();
        } finally {
            if (previousCache == null) {
                SNAPSHOT_CODE_SOURCE_PATHS.remove();
            } else {
                SNAPSHOT_CODE_SOURCE_PATHS.set(previousCache);
            }
        }
    }

    synchronized void includeEarlyLog4jShutdownCancellableLambdaHost(RuntimeLambdaArtifactSeed seed) {
        if (seed == null || seed.shutdownCallbackCancellableClass() == null
                || seed.shutdownCallbackCancellableArtifactId() <= 0) {
            throw new IllegalStateException("exact Log4j shutdown callback warmup identity is missing");
        }
        Class<?> hostClass = seed.shutdownCallbackCancellableClass();
        Path origin = codeSourcePath(hostClass.getProtectionDomain());
        String entryName = hostClass.getName().replace('.', '/') + ".class";
        if (!startupLoadedClassIdentities.contains(hostClass)
                || origin == null
                || !resolvedFabricClassPathOrigins.contains(origin)
                || !pinBootstrapLoggerArtifact(origin)
                || stableRuntimeArtifactId(origin) != seed.shutdownCallbackCancellableArtifactId()
                || !isTrustedPinnedBootstrapLoggerClass(
                        hostClass, Set.of(seed.shutdownCallbackCancellableArtifactId()), seed.lookupModule())
                || !matchesStartupClassEntry(origin, entryName)
                || !hasUniqueResolvedClassOrigin(origin, entryName)) {
            throw new IllegalStateException(
                    "shutdown callback LambdaMetafactory host is absent from the exact frozen Log4j runtime identity");
        }
        exactRuntimeLambdaHosts.clear();
        exactRuntimeLambdaHosts.add(new RuntimeLambdaLookupHost(
                hostClass, seed.shutdownCallbackCancellableArtifactId()));
    }

    private Object[] buildNativeRuntimeDefinitionRulesSnapshot() {
        if (fabricClassBytesLookup != null && !fabricClassTweakerTargetsMatch()) {
            throw new IllegalStateException("Fabric ClassTweaker targets changed before native origin snapshot");
        }
        Map<ClassLoader, Integer> loaderIndexes = new IdentityHashMap<>();
        List<ClassLoader> loaders = new ArrayList<>();
        Map<Path, Integer> artifactIds = new HashMap<>();
        Map<Integer, Path> originsByArtifactId = new HashMap<>();
        for (Path origin : startupOrigins) {
            int artifactId = stableRuntimeArtifactId(origin);
            Path previousOrigin = originsByArtifactId.putIfAbsent(artifactId, origin);
            if (previousOrigin != null && !previousOrigin.equals(origin)) {
                throw new IllegalStateException("native runtime artifact identity hash collision");
            }
            artifactIds.put(origin, artifactId);
        }
        List<Integer> ruleLoaderIndexes = new ArrayList<>();
        List<Integer> ruleArtifactIds = new ArrayList<>();
        List<String> classNames = new ArrayList<>();
        List<byte[]> classDigests = new ArrayList<>();
        List<Integer> lambdaHostLoaderIndexes = new ArrayList<>();
        List<Long> lambdaHostArtifactIds = new ArrayList<>();
        List<String> lambdaHostNames = new ArrayList<>();
        Set<String> lambdaHostKeys = new HashSet<>();
        Map<String, byte[]> fabricTransformedDigests = new HashMap<>();
        Set<String> fabricTransformedNames = new HashSet<>();
        for (LoaderOriginIdentity loaderOrigin : startupLoaderOrigins) {
            ClassLoader loader = loaderOrigin.loader().loader();
            Map<String, byte[]> entries = startupClassEntries.get(loaderOrigin.origin());
            if (loader == null || entries == null) {
                continue;
            }
            Integer loaderIndex = loaderIndexes.get(loader);
            if (loaderIndex == null) {
                loaderIndex = loaders.size();
                loaderIndexes.put(loader, loaderIndex);
                loaders.add(loader);
            }
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                String entryName = entry.getKey();
                if (!entryName.endsWith(".class")) {
                    continue;
                }
                String internalClassName = entryName.substring(0, entryName.length() - ".class".length());
                byte[] expectedDigest;
                if (loader == fabricTargetLoader && fabricClassBytesLookup != null) {
                    if (!fabricTransformedNames.contains(internalClassName)) {
                        expectedDigest = nativeDefinitionDigest(loader, internalClassName);
                        fabricTransformedNames.add(internalClassName);
                        if (expectedDigest != null) {
                            fabricTransformedDigests.put(internalClassName, expectedDigest);
                        }
                    } else {
                        expectedDigest = fabricTransformedDigests.get(internalClassName);
                    }
                } else {
                    expectedDigest = entry.getValue();
                }
                if (expectedDigest == null) {
                    continue;
                }
                if (classNames.size() >= MAXIMUM_CLASS_ENTRY_COUNT) {
                    throw new IllegalStateException("native runtime class-definition snapshot exceeded its bounded capacity");
                }
                ruleLoaderIndexes.add(loaderIndex);
                Integer artifactId = artifactIds.get(loaderOrigin.origin());
                if (artifactId == null) {
                    throw new IllegalStateException("native class rule has no frozen startup artifact identity");
                }
                ruleArtifactIds.add(artifactId);
                classNames.add(internalClassName);
                classDigests.add(expectedDigest.clone());
            }
        }
        if (fabricClassBytesLookup != null && !fabricClassTweakerTargetsMatch()) {
            throw new IllegalStateException("Fabric ClassTweaker targets changed during native origin snapshot");
        }
        if (classNames.isEmpty() || loaders.isEmpty()) {
            throw new IllegalStateException("native runtime class-definition snapshot is empty");
        }
        int[] nativeLoaderIndexes = new int[ruleLoaderIndexes.size()];
        int[] nativeArtifactIds = new int[ruleArtifactIds.size()];
        String[] nativeClassNames = new String[classNames.size()];
        byte[][] nativeClassDigests = new byte[classDigests.size()][];
        for (int index = 0; index < classNames.size(); ++index) {
            nativeLoaderIndexes[index] = ruleLoaderIndexes.get(index);
            nativeArtifactIds[index] = ruleArtifactIds.get(index);
            nativeClassNames[index] = classNames.get(index);
            nativeClassDigests[index] = classDigests.get(index);
        }
        Set<String> bootstrapHostNames = new HashSet<>();
        for (Class<?> loadedClass : startupLoadedClassIdentities) {
            if (loadedClass.isArray() || loadedClass.isPrimitive() || loadedClass.isHidden()) {
                continue;
            }
            ClassLoader loader = loadedClass.getClassLoader();
            String internalName = loadedClass.getName().replace('.', '/');
            if (loader == null) {
                bootstrapHostNames.add(internalName);
                continue;
            }
            if (!isTrustedRuntimeLambdaMetafactoryHost(loadedClass)) {
                continue;
            }
            Integer loaderIndex = loaderIndexes.get(loader);
            if (loaderIndex == null) {
                loaderIndex = loaders.size();
                loaderIndexes.put(loader, loaderIndex);
                loaders.add(loader);
            }
            long artifactId;
            if (loader == ClassLoader.getPlatformClassLoader()) {
                // Platform-loader JRT classes have no file code source. This
                // sentinel is only used for exact host identity; named class
                // definitions still require their separate JRT byte check.
                artifactId = -1L;
            } else {
                Path origin = codeSourcePath(loadedClass.getProtectionDomain());
                LoaderOriginIdentity loaderOrigin = origin == null
                        ? null
                        : new LoaderOriginIdentity(origin, new LoaderIdentity(loader));
                if (origin == null
                        || !startupOrigins.contains(origin)
                        || !startupLoaderOrigins.contains(loaderOrigin)
                        || !matchesStartupClassEntry(origin, internalName + ".class")) {
                    throw new IllegalStateException(
                            "trusted LambdaMetafactory host lacks a frozen loader and artifact identity: "
                                    + internalName);
                }
                artifactId = stableRuntimeArtifactId(origin);
            }
            String hostKey = loaderIndex + "\u0000" + internalName;
            if (lambdaHostKeys.add(hostKey)) {
                if (lambdaHostNames.size() >= maximumEntries) {
                    throw new IllegalStateException(
                            "native LambdaMetafactory host snapshot exceeded its bounded capacity");
                }
                lambdaHostLoaderIndexes.add(loaderIndex);
                lambdaHostArtifactIds.add(artifactId);
                lambdaHostNames.add(internalName);
            }
        }
        for (RuntimeLambdaLookupHost host : exactRuntimeLambdaHosts) {
            Class<?> loadedClass = host.lookupClass();
            ClassLoader loader = loadedClass.getClassLoader();
            Path origin = codeSourcePath(loadedClass.getProtectionDomain());
            String internalName = loadedClass.getName().replace('.', '/');
            String hostKey;
            Integer loaderIndex = loaderIndexes.get(loader);
            if (loader == null || origin == null || !startupOrigins.contains(origin)
                    || !startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, new LoaderIdentity(loader)))
                    || stableRuntimeArtifactId(origin) != host.artifactId()
                    || !matchesStartupClassEntry(origin, internalName + ".class")) {
                throw new IllegalStateException("seeded Log4j shutdown host lost its frozen native origin identity");
            }
            if (loaderIndex == null) {
                loaderIndex = loaders.size();
                loaderIndexes.put(loader, loaderIndex);
                loaders.add(loader);
            }
            hostKey = loaderIndex + "\u0000" + internalName;
            if (lambdaHostKeys.add(hostKey)) {
                if (lambdaHostNames.size() >= maximumEntries) {
                    throw new IllegalStateException("native LambdaMetafactory host snapshot exceeded its bounded capacity");
                }
                lambdaHostLoaderIndexes.add(loaderIndex);
                lambdaHostArtifactIds.add(host.artifactId());
                lambdaHostNames.add(internalName);
            }
        }
        int[] nativeLambdaHostLoaderIndexes = new int[lambdaHostLoaderIndexes.size()];
        long[] nativeLambdaHostArtifactIds = new long[lambdaHostArtifactIds.size()];
        String[] nativeLambdaHostNames = new String[lambdaHostNames.size()];
        for (int index = 0; index < lambdaHostNames.size(); ++index) {
            nativeLambdaHostLoaderIndexes[index] = lambdaHostLoaderIndexes.get(index);
            nativeLambdaHostArtifactIds[index] = lambdaHostArtifactIds.get(index);
            nativeLambdaHostNames[index] = lambdaHostNames.get(index);
        }
        return new Object[] {
            loaders.toArray(new ClassLoader[loaders.size()]),
            nativeLoaderIndexes,
            nativeClassNames,
            nativeClassDigests,
            nativeArtifactIds,
            bootstrapHostNames.toArray(new String[bootstrapHostNames.size()]),
            nativeLambdaHostLoaderIndexes,
            nativeLambdaHostArtifactIds,
            nativeLambdaHostNames
        };
    }

    private boolean isTrustedRuntimeLambdaMetafactoryHost(Class<?> hostClass) {
        if (PostMixinClassFileTransformer.isTrustedJrtLambdaHost(hostClass)) {
            return true;
        }
        return isVerifiedStartupInfrastructureClass(hostClass)
                || isVerifiedFabricLoaderImplementationClass(hostClass)
                || isTrustedFabricLambdaMetafactoryHost(hostClass);
    }

    private synchronized RuntimeLambdaArtifactSeed captureEarlyLog4jLambdaSeed() {
        if (!fabricLauncherClassPathCaptured || fabricTargetLoader == null) {
            throw new IllegalStateException("early Fabric Launcher artifact inventory is incomplete");
        }
        String callerEntry = EARLY_LOG4J_CALLER_CLASS.replace('.', '/') + ".class";
        if (fabricTargetLoader.getResource(callerEntry) == null) {
            return null;
        }
        Class<?> callerClass;
        Class<?> formatterClass;
        Class<?> parameterFormatterClass;
        Class<?> shutdownCallbackCancellableClass;
        List<Class<?>> lookupClasses = new ArrayList<>(EARLY_LOG4J_LOOKUP_CLASSES.size());
        try {
            callerClass = Class.forName(EARLY_LOG4J_CALLER_CLASS, false, fabricTargetLoader);
            String formatterEntry = EARLY_LOG4J_FORMATTER_CLASS.replace('.', '/') + ".class";
            if (fabricTargetLoader.getResource(formatterEntry) == null) {
                throw new IllegalStateException("pinned Log4j formatter class is missing");
            }
            formatterClass = Class.forName(EARLY_LOG4J_FORMATTER_CLASS, false, fabricTargetLoader);
            String parameterFormatterEntry = EARLY_LOG4J_PARAMETER_FORMATTER_LAMBDA_HOST.replace('.', '/') + ".class";
            if (fabricTargetLoader.getResource(parameterFormatterEntry) == null) {
                throw new IllegalStateException("pinned Log4j parameter formatter class is missing");
            }
            parameterFormatterClass =
                    Class.forName(EARLY_LOG4J_PARAMETER_FORMATTER_LAMBDA_HOST, false, fabricTargetLoader);
            String shutdownCancellableEntry =
                    EARLY_LOG4J_SHUTDOWN_CANCELLABLE_LAMBDA_HOST.replace('.', '/') + ".class";
            if (fabricTargetLoader.getResource(shutdownCancellableEntry) == null) {
                throw new IllegalStateException("pinned Log4j shutdown callback class is missing");
            }
            shutdownCallbackCancellableClass =
                    Class.forName(EARLY_LOG4J_SHUTDOWN_CANCELLABLE_LAMBDA_HOST, false, fabricTargetLoader);
            for (String lookupName : EARLY_LOG4J_LOOKUP_CLASSES) {
                String lookupEntry = lookupName.replace('.', '/') + ".class";
                if (fabricTargetLoader.getResource(lookupEntry) == null) {
                    throw new IllegalStateException("pinned Log4j class is missing: " + lookupName);
                }
                lookupClasses.add(Class.forName(lookupName, false, fabricTargetLoader));
            }
        } catch (ClassNotFoundException missingLog4jClass) {
            throw new IllegalStateException("Log4j early lambda identities could not be loaded without initialization",
                    missingLog4jClass);
        }
        Path callerOrigin = codeSourcePath(callerClass.getProtectionDomain());
        if (callerClass.isHidden()
                || callerClass.getClassLoader() != fabricTargetLoader
                || callerOrigin == null
                || !resolvedFabricClassPathOrigins.contains(callerOrigin)
                || modOrigins.contains(callerOrigin)
                || minecraftOrigins.contains(callerOrigin)
                || fabricModIdAtClasspathOriginUnchecked(callerOrigin) != null
                || !pinBootstrapLoggerArtifact(callerOrigin)
                || !isUniqueResolvedLauncherClass(callerOrigin, callerEntry)) {
            throw new IllegalStateException("Log4j direct lambda caller is not one unique launcher artifact");
        }
        String formatterEntry = EARLY_LOG4J_FORMATTER_CLASS.replace('.', '/') + ".class";
        Path formatterOrigin = codeSourcePath(formatterClass.getProtectionDomain());
        if (formatterClass.isHidden()
                || formatterClass.getClassLoader() != fabricTargetLoader
                || formatterClass.getModule() != callerClass.getModule()
                || formatterOrigin == null
                || !formatterOrigin.equals(callerOrigin)
                || !resolvedFabricClassPathOrigins.contains(formatterOrigin)
                || modOrigins.contains(formatterOrigin)
                || minecraftOrigins.contains(formatterOrigin)
                || fabricModIdAtClasspathOriginUnchecked(formatterOrigin) != null
                || !pinBootstrapLoggerArtifact(formatterOrigin)
                || !isUniqueResolvedLauncherClass(formatterOrigin, formatterEntry)) {
            throw new IllegalStateException(
                    "terminal Log4j formatter is not the exact class identity from the pinned API artifact");
        }
        for (int index = 0; index < lookupClasses.size(); ++index) {
            Class<?> lookupClass = lookupClasses.get(index);
            String lookupEntry = EARLY_LOG4J_LOOKUP_CLASSES.get(index).replace('.', '/') + ".class";
            Path lookupOrigin = codeSourcePath(lookupClass.getProtectionDomain());
            if (lookupClass.isHidden()
                    || lookupClass.getClassLoader() != fabricTargetLoader
                    || lookupClass.getModule() != callerClass.getModule()
                    || lookupOrigin == null
                    || !resolvedFabricClassPathOrigins.contains(lookupOrigin)
                    || modOrigins.contains(lookupOrigin)
                    || minecraftOrigins.contains(lookupOrigin)
                    || fabricModIdAtClasspathOriginUnchecked(lookupOrigin) != null
                    || !pinBootstrapLoggerArtifact(lookupOrigin)
                    || !isUniqueResolvedLauncherClass(lookupOrigin, lookupEntry)) {
                throw new IllegalStateException(
                        "Log4j direct lambda Lookup is not from a unique trusted launcher archive: "
                                + EARLY_LOG4J_LOOKUP_CLASSES.get(index));
            }
            lookupClasses.set(index, lookupClass);
        }
        int artifactId = stableRuntimeArtifactId(callerOrigin);
        for (Path origin : resolvedFabricClassPathOrigins) {
            if (!origin.equals(callerOrigin) && stableRuntimeArtifactId(origin) == artifactId) {
                throw new IllegalStateException("Log4j direct lambda artifact identity hash is ambiguous");
            }
        }
        List<RuntimeLambdaLookupHost> lookupHosts = new ArrayList<>(lookupClasses.size());
        for (Class<?> lookupClass : lookupClasses) {
            Path lookupOrigin = codeSourcePath(lookupClass.getProtectionDomain());
            int lookupArtifactId = stableRuntimeArtifactId(lookupOrigin);
            for (Path origin : resolvedFabricClassPathOrigins) {
                if (!origin.equals(lookupOrigin) && stableRuntimeArtifactId(origin) == lookupArtifactId) {
                    throw new IllegalStateException("Log4j Lookup artifact identity hash is ambiguous");
                }
            }
            lookupHosts.add(new RuntimeLambdaLookupHost(lookupClass, lookupArtifactId));
        }
        int formatterArtifactId = stableRuntimeArtifactId(formatterOrigin);
        if (formatterArtifactId != artifactId) {
            throw new IllegalStateException("terminal Log4j formatter artifact identity differs from its caller");
        }
        String parameterFormatterEntry = EARLY_LOG4J_PARAMETER_FORMATTER_LAMBDA_HOST.replace('.', '/') + ".class";
        Path parameterFormatterOrigin = codeSourcePath(parameterFormatterClass.getProtectionDomain());
        if (parameterFormatterClass.isHidden()
                || parameterFormatterClass.getClassLoader() != fabricTargetLoader
                || parameterFormatterClass.getModule() != callerClass.getModule()
                || parameterFormatterOrigin == null
                || !parameterFormatterOrigin.equals(callerOrigin)
                || !resolvedFabricClassPathOrigins.contains(parameterFormatterOrigin)
                || modOrigins.contains(parameterFormatterOrigin)
                || minecraftOrigins.contains(parameterFormatterOrigin)
                || fabricModIdAtClasspathOriginUnchecked(parameterFormatterOrigin) != null
                || !pinBootstrapLoggerArtifact(parameterFormatterOrigin)
                || !isUniqueResolvedLauncherClass(parameterFormatterOrigin, parameterFormatterEntry)) {
            throw new IllegalStateException(
                    "Log4j parameter formatter is not the exact class identity from the pinned API artifact");
        }
        int parameterFormatterArtifactId = stableRuntimeArtifactId(parameterFormatterOrigin);
        if (parameterFormatterArtifactId != artifactId) {
            throw new IllegalStateException("Log4j parameter formatter artifact identity differs from its caller");
        }
        String shutdownCancellableEntry =
                EARLY_LOG4J_SHUTDOWN_CANCELLABLE_LAMBDA_HOST.replace('.', '/') + ".class";
        Path shutdownCancellableOrigin = codeSourcePath(shutdownCallbackCancellableClass.getProtectionDomain());
        if (shutdownCallbackCancellableClass.isHidden()
                || shutdownCallbackCancellableClass.getClassLoader() != fabricTargetLoader
                || shutdownCallbackCancellableClass.getModule() != callerClass.getModule()
                || shutdownCancellableOrigin == null
                || !resolvedFabricClassPathOrigins.contains(shutdownCancellableOrigin)
                || modOrigins.contains(shutdownCancellableOrigin)
                || minecraftOrigins.contains(shutdownCancellableOrigin)
                || fabricModIdAtClasspathOriginUnchecked(shutdownCancellableOrigin) != null
                || !pinBootstrapLoggerArtifact(shutdownCancellableOrigin)
                || !isUniqueResolvedLauncherClass(shutdownCancellableOrigin, shutdownCancellableEntry)) {
            throw new IllegalStateException(
                    "Log4j shutdown callback warmup is not the exact pinned RegisteredCancellable class");
        }
        int shutdownCallbackCancellableArtifactId = stableRuntimeArtifactId(shutdownCancellableOrigin);
        for (Path origin : resolvedFabricClassPathOrigins) {
            if (!origin.equals(shutdownCancellableOrigin)
                    && stableRuntimeArtifactId(origin) == shutdownCallbackCancellableArtifactId) {
                throw new IllegalStateException("Log4j shutdown callback artifact identity hash is ambiguous");
            }
        }
        return new RuntimeLambdaArtifactSeed(
                callerClass,
                artifactId,
                formatterClass,
                formatterArtifactId,
                parameterFormatterClass,
                parameterFormatterArtifactId,
                shutdownCallbackCancellableClass,
                shutdownCallbackCancellableArtifactId,
                lookupHosts,
                callerClass.getModule(),
                this);
    }

    static int stableRuntimeArtifactId(Path origin) {
        byte[] digest = hash(origin.toString().getBytes(StandardCharsets.UTF_8));
        int artifactId = ((digest[0] & 0x7f) << 24)
                | ((digest[1] & 0xff) << 16)
                | ((digest[2] & 0xff) << 8)
                | (digest[3] & 0xff);
        return artifactId == 0 ? 1 : artifactId;
    }

    private boolean isUniqueResolvedLauncherClass(Path origin, String entryName) {
        return startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, new LoaderIdentity(fabricTargetLoader)))
                && matchesStartupClassEntry(origin, entryName)
                && fabricResourceMatchesOrigin(fabricTargetLoader, origin, entryName)
                && hasUniqueResolvedClassOrigin(origin, entryName);
    }

    synchronized Object[] nativeModThreadOriginsSnapshot() {
        if (!modOriginsCaptured) {
            throw new IllegalStateException("native Mod thread-origin snapshot requires a complete Mod inventory");
        }
        Map<ClassLoader, Integer> loaderIndexes = new IdentityHashMap<>();
        List<ClassLoader> loaders = new ArrayList<>();
        List<Integer> classLoaderIndexes = new ArrayList<>();
        List<String> classNames = new ArrayList<>();
        Set<String> seenRules = new HashSet<>();
        for (LoaderOriginIdentity loaderOrigin : startupLoaderOrigins) {
            if (!modOrigins.contains(loaderOrigin.origin())
                    || infrastructureSources.contains(new InfrastructureSource(
                            loaderOrigin.origin(), loaderOrigin.loader()))) {
                continue;
            }
            ClassLoader loader = loaderOrigin.loader().loader();
            Map<String, byte[]> entries = startupClassEntries.get(loaderOrigin.origin());
            if (loader == null || entries == null) {
                continue;
            }
            Integer loaderIndex = loaderIndexes.get(loader);
            if (loaderIndex == null) {
                loaderIndex = loaders.size();
                loaderIndexes.put(loader, loaderIndex);
                loaders.add(loader);
            }
            for (String entryName : entries.keySet()) {
                if (!entryName.endsWith(".class")) {
                    continue;
                }
                String internalName = entryName.substring(0, entryName.length() - ".class".length());
                if (seenRules.add(loaderIndex + "\u0000" + internalName)) {
                    if (classNames.size() >= MAXIMUM_CLASS_ENTRY_COUNT) {
                        throw new IllegalStateException(
                                "native Mod thread-origin snapshot exceeded its bounded capacity");
                    }
                    classLoaderIndexes.add(loaderIndex);
                    classNames.add(internalName);
                }
            }
        }
        if (!modOrigins.isEmpty() && classNames.isEmpty()) {
            throw new IllegalStateException("native Mod thread-origin snapshot has no archived Mod classes");
        }
        int[] nativeLoaderIndexes = new int[classLoaderIndexes.size()];
        String[] nativeClassNames = new String[classNames.size()];
        for (int index = 0; index < classNames.size(); ++index) {
            nativeLoaderIndexes[index] = classLoaderIndexes.get(index);
            nativeClassNames[index] = classNames.get(index);
        }
        return new Object[] {
            loaders.toArray(new ClassLoader[loaders.size()]), nativeLoaderIndexes, nativeClassNames
        };
    }

    private byte[] nativeDefinitionDigest(ClassLoader loader, String internalClassName) {
        if (loader != fabricTargetLoader || fabricClassBytesLookup == null) {
            throw new IllegalStateException("Fabric pre-Mixin digest requested for an unrelated ClassLoader");
        }
        try {
            // Fabric's pre-Mixin output also applies environment stripping and package
            // access fixes. ClassTweaker targets are only one of its built-in transforms.
            byte[] transformedBytes = fabricClassBytesLookup.getClassByteArray(internalClassName.replace('/', '.'));
            return transformedBytes == null ? null : hash(transformedBytes);
        } catch (RuntimeException unavailableInThisEnvironment) {
            if (isEnvironmentStrippedClass(unavailableInThisEnvironment, internalClassName.replace('/', '.'))) {
                return null;
            }
            throw new IllegalStateException(
                    "Fabric Launcher could not snapshot pre-Mixin bytes for " + internalClassName,
                    unavailableInThisEnvironment);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(
                    "Fabric Launcher could not snapshot pre-Mixin bytes for " + internalClassName, failure);
        }
    }

    synchronized Set<Class<?>> startupLoadedClassIdentitiesSnapshot() {
        return Set.copyOf(startupLoadedClassIdentities);
    }

    synchronized boolean isRecordedBootstrapHost(Class<?> hostClass) {
        return hostClass != null
                && hostClass.getClassLoader() == null
                && startupLoadedClassIdentities.contains(hostClass);
    }

    synchronized boolean isTrustedFabricLambdaMetafactoryHost(Class<?> hostClass) {
        if (hostClass == null || hostClass.isHidden() || hostClass.getClassLoader() == null) {
            return false;
        }
        if (startupLoadedClassIdentities.contains(hostClass)) {
            return isTrustedFrozenLoadedLambdaMetafactoryHost(hostClass);
        }
        if (hostClass.getClassLoader() == ClassLoader.getSystemClassLoader()) {
            return isTrustedFrozenSystemClasspathLambdaHost(hostClass);
        }
        if (!fabricLauncherClassPathCaptured) {
            ClassLoader fabricLoaderClassLoader = fabricLoaderApiClass == null
                    ? discoverVerifiedFabricLoaderClassLoader(hostClass.getClassLoader())
                    : fabricLoaderApiClass.getClassLoader();
            if (fabricLoaderClassLoader == null) {
                return false;
            }
            try {
                if (!captureFabricLauncherClassPath(fabricLoaderClassLoader)) {
                    return false;
                }
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return false;
            }
        }

        ClassLoader loader = hostClass.getClassLoader();
        Path origin = codeSourcePath(hostClass.getProtectionDomain());
        String entryName = hostClass.getName().replace('.', '/') + ".class";
        if (origin == null || loader != fabricTargetLoader) {
            return false;
        }
        boolean resolvedFabricOrigin = resolvedFabricClassPathOrigins.contains(origin);
        boolean frozenParentClasspathOrigin = startupSystemClasspathOrigins.contains(origin);
        boolean minecraftOrigin = minecraftOrigins.contains(origin);
        boolean modOrigin = modOrigins.contains(origin);
        if (!resolvedFabricOrigin && !frozenParentClasspathOrigin && !minecraftOrigin && !modOrigin) {
            return false;
        }
        LoaderOriginIdentity loaderOrigin = new LoaderOriginIdentity(origin, new LoaderIdentity(loader));
        if (!startupLoaderOrigins.contains(loaderOrigin)) {
            if (!frozenParentClasspathOrigin || !fabricResourceMatchesOrigin(loader, origin, entryName)) {
                return false;
            }
            // Knot delegates verified parent entries through its target loader. Record
            // that exact loader-origin pair only after its resource resolves to the
            // frozen system classpath artifact.
            recordClassPathOrigin(loader, origin);
        }
        if (!startupLoaderOrigins.contains(loaderOrigin)
                || !matchesStartupClassEntry(origin, entryName)
                || !fabricResourceMatchesOrigin(loader, origin, entryName)
                || (resolvedFabricOrigin && !modOrigin && !hasUniqueResolvedClassOrigin(origin, entryName))
                || (frozenParentClasspathOrigin && !hasUniqueSystemClasspathClassOrigin(origin, entryName))
                || (minecraftOrigin && loader != fabricTargetLoader)) {
            return false;
        }
        if (minecraftOrigin) {
            // A Minecraft host is trusted for JDK LambdaMetafactory output only when
            // Fabric's resolved classpath uniquely owns that class entry and the
            // startup ClassTweaker profile is still unchanged. This is the normal
            // server-artifact path; it does not authorize arbitrary named classes.
            return resolvedFabricOrigin
                    && modOriginsCaptured
                    && fabricClassTweakerTargets != null
                    && fabricClassTweakerTargetsMatch();
        }

        if (modOrigins.contains(origin)) {
            if (!modOriginsCaptured || !allPinnedRuntimeModIds(modIdsByOrigin.getOrDefault(origin, Set.of()))) {
                return false;
            }
            return hasUniqueModClassOrigin(origin, entryName);
        }
        if (fabricModIdAtClasspathOriginUnchecked(origin) != null) {
            return false;
        }
        // Before Fabric has published its complete Mod inventory, an ordinary host
        // is eligible only if it was already on the frozen JVM classpath. A Mod
        // artifact discovered later cannot borrow that provisional classification.
        return modOriginsCaptured || startupSystemClasspathOrigins.contains(origin);
    }

    private boolean isTrustedFrozenLoadedLambdaMetafactoryHost(Class<?> hostClass) {
        ClassLoader loader = hostClass.getClassLoader();
        Path origin = codeSourcePath(hostClass.getProtectionDomain());
        if (origin == null) {
            return false;
        }
        String entryName = hostClass.getName().replace('.', '/') + ".class";
        Map<String, byte[]> entries = startupClassEntries.get(origin);
        LoaderOriginIdentity loaderOrigin = new LoaderOriginIdentity(origin, new LoaderIdentity(loader));
        if (entries == null || !entries.containsKey(entryName) || !startupLoaderOrigins.contains(loaderOrigin)) {
            return false;
        }

        if (loader == ClassLoader.getSystemClassLoader()) {
            return !modOrigins.contains(origin)
                    && (startupSystemClasspathOrigins.contains(origin)
                            || pinnedFabricLoaderOrigins.contains(origin)
                            || infrastructureSources.contains(new InfrastructureSource(
                                    origin, new LoaderIdentity(loader))))
                    && hasUniqueFrozenSystemClassOrigin(origin, entryName);
        }
        if (loader != fabricTargetLoader) {
            return false;
        }

        boolean resolvedFabricOrigin = resolvedFabricClassPathOrigins.contains(origin);
        boolean frozenParentClasspathOrigin = startupSystemClasspathOrigins.contains(origin);
        boolean minecraftOrigin = minecraftOrigins.contains(origin);
        if (modOrigins.contains(origin)) {
            return modOriginsCaptured
                    && allPinnedRuntimeModIds(modIdsByOrigin.getOrDefault(origin, Set.of()))
                    && hasUniqueFrozenModClassOrigin(origin, entryName);
        }
        if (minecraftOrigin) {
            return resolvedFabricOrigin
                    && modOriginsCaptured
                    && fabricClassTweakerTargets != null
                    && fabricClassTweakerTargetsMatch()
                    && hasUniqueFrozenResolvedClassOrigin(origin, entryName);
        }
        if (resolvedFabricOrigin) {
            return modOriginsCaptured
                    && hasUniqueFrozenResolvedClassOrigin(origin, entryName);
        }
        return modOriginsCaptured && frozenParentClasspathOrigin
                && hasUniqueFrozenSystemClassOrigin(origin, entryName);
    }

    private boolean hasUniqueFrozenResolvedClassOrigin(Path expectedOrigin, String entryName) {
        return hasUniqueFrozenClassOrigin(resolvedFabricClassPathOrigins, expectedOrigin, entryName);
    }

    private boolean hasUniqueFrozenSystemClassOrigin(Path expectedOrigin, String entryName) {
        Set<Path> systemOrigins = new HashSet<>(startupSystemClasspathOrigins);
        systemOrigins.addAll(pinnedFabricLoaderOrigins);
        return hasUniqueFrozenClassOrigin(systemOrigins, expectedOrigin, entryName);
    }

    private boolean hasUniqueFrozenClassOrigin(Set<Path> origins, Path expectedOrigin, String entryName) {
        int owners = 0;
        for (Path origin : origins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            if (entries == null || !entries.containsKey(entryName)) {
                continue;
            }
            if (origin.equals(expectedOrigin)) {
                owners++;
            } else {
                return false;
            }
        }
        return owners == 1;
    }

    private boolean hasUniqueFrozenModClassOrigin(Path expectedOrigin, String entryName) {
        Map<String, byte[]> expectedEntries = startupClassEntries.get(expectedOrigin);
        Set<String> expectedModIds = modIdsByOrigin.getOrDefault(expectedOrigin, Set.of());
        if (expectedEntries == null || !expectedEntries.containsKey(entryName) || expectedModIds.isEmpty()) {
            return false;
        }
        for (Path origin : modOrigins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            if (entries != null && entries.containsKey(entryName)
                    && !expectedModIds.equals(modIdsByOrigin.getOrDefault(origin, Set.of()))) {
                return false;
            }
        }
        return true;
    }

    synchronized boolean isTrustedDirectLambdaMetafactoryPair(Class<?> callerClass, Class<?> lookupClass) {
        if (callerClass == null || lookupClass == null || callerClass.isHidden() || lookupClass.isHidden()) {
            return false;
        }
        // ServiceLoaderUtil accepts an explicit Lookup from its caller and uses
        // it for a direct LambdaMetafactory invocation. Artifact equality cannot
        // prove ownership of that public input; only the exact preLaunch seed
        // check may authorize this caller.
        if (EARLY_LOG4J_CALLER_CLASS.equals(callerClass.getName())) {
            return false;
        }
        if (isEarlyLog4jWarmupSelfPair(callerClass, lookupClass)) {
            return false;
        }
        if (callerClass == lookupClass) {
            return true;
        }
        ClassLoader loader = callerClass.getClassLoader();
        if (loader == null || loader != lookupClass.getClassLoader()
                || callerClass.getModule() != lookupClass.getModule()) {
            return false;
        }
        Path callerOrigin = codeSourcePath(callerClass.getProtectionDomain());
        Path lookupOrigin = codeSourcePath(lookupClass.getProtectionDomain());
        if (callerOrigin == null || !callerOrigin.equals(lookupOrigin)) {
            return false;
        }
        String callerEntry = callerClass.getName().replace('.', '/') + ".class";
        String lookupEntry = lookupClass.getName().replace('.', '/') + ".class";
        return hasUniqueStartupClassOrigin(loader, callerOrigin, callerEntry)
                && hasUniqueStartupClassOrigin(loader, lookupOrigin, lookupEntry);
    }

    static boolean isEarlyLog4jWarmupSelfPair(Class<?> callerClass, Class<?> lookupClass) {
        return callerClass != null
                && callerClass == lookupClass
                && (EARLY_LOG4J_ENVIRONMENT_LAMBDA_HOST.equals(callerClass.getName())
                        || EARLY_LOG4J_PARAMETER_FORMATTER_LAMBDA_HOST.equals(callerClass.getName())
                        || EARLY_LOG4J_SHUTDOWN_CANCELLABLE_LAMBDA_HOST.equals(callerClass.getName()));
    }

    private boolean hasUniqueStartupClassOrigin(ClassLoader loader, Path expectedOrigin, String entryName) {
        int owners = 0;
        for (LoaderOriginIdentity identity : startupLoaderOrigins) {
            if (identity.loader().loader() != loader || !identity.origin().equals(expectedOrigin)) {
                continue;
            }
            Map<String, byte[]> entries = startupClassEntries.get(identity.origin());
            if (entries == null || !entries.containsKey(entryName) || !matchesStartupClassEntry(identity.origin(), entryName)) {
                continue;
            }
            owners++;
        }
        if (owners != 1) {
            return false;
        }
        for (LoaderOriginIdentity identity : startupLoaderOrigins) {
            if (identity.loader().loader() != loader || identity.origin().equals(expectedOrigin)) {
                continue;
            }
            Map<String, byte[]> entries = startupClassEntries.get(identity.origin());
            if (entries != null && entries.containsKey(entryName) && matchesStartupClassEntry(identity.origin(), entryName)) {
                return false;
            }
        }
        return true;
    }

    private ClassLoader discoverVerifiedFabricLoaderClassLoader(ClassLoader targetLoader) {
        for (ClassLoader candidateLoader = targetLoader; candidateLoader != null;
                candidateLoader = candidateLoader.getParent()) {
            Class<?> launcherBase;
            try {
                launcherBase = Class.forName(
                        "net.fabricmc.loader.impl.launch.FabricLauncherBase", false, candidateLoader);
            } catch (ClassNotFoundException | LinkageError unavailable) {
                continue;
            }
            if (launcherBase.getClassLoader() != candidateLoader
                    || !isVerifiedFabricLoaderImplementationClass(launcherBase)) {
                continue;
            }
            try {
                Class<?> apiType = Class.forName(FABRIC_LOADER_API, false, candidateLoader);
                Path launcherOrigin = codeSourcePath(launcherBase.getProtectionDomain());
                Path apiOrigin = codeSourcePath(apiType.getProtectionDomain());
                if (apiType.getClassLoader() != candidateLoader
                        || launcherOrigin == null
                        || !launcherOrigin.equals(apiOrigin)
                        || !matchesStartupClassEntry(
                                apiOrigin, FABRIC_LOADER_API.replace('.', '/') + ".class")) {
                    return null;
                }
                recordFabricLoaderInfrastructure(apiType);
                fabricLoaderApiClass = apiType;
                return candidateLoader;
            } catch (ClassNotFoundException | LinkageError | RuntimeException unavailable) {
                return null;
            }
        }
        return null;
    }

    private boolean isTrustedFrozenSystemClasspathLambdaHost(Class<?> hostClass) {
        ClassLoader loader = hostClass.getClassLoader();
        Path origin = codeSourcePath(hostClass.getProtectionDomain());
        String entryName = hostClass.getName().replace('.', '/') + ".class";
        if (origin == null
                || !startupSystemClasspathOrigins.contains(origin)
                || modOrigins.contains(origin)
                || !startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, new LoaderIdentity(loader)))
                || !matchesStartupClassEntry(origin, entryName)
                || !fabricResourceMatchesOrigin(loader, origin, entryName)
                || !hasUniqueSystemClasspathClassOrigin(origin, entryName)
                || minecraftOrigins.contains(origin)) {
            return false;
        }
        return fabricModIdAtClasspathOriginUnchecked(origin) == null;
    }

    private boolean hasUniqueResolvedClassOrigin(Path expectedOrigin, String entryName) {
        int owners = 0;
        for (Path origin : resolvedFabricClassPathOrigins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            // Class ownership is defined by the frozen resolved-classpath snapshot.
            // The caller verifies the selected artifact's live entry separately;
            // reopening every other archive here turns a single lambda admission
            // into filesystem I/O across the entire Modpack.
            if (entries == null || !entries.containsKey(entryName)) {
                continue;
            }
            if (origin.equals(expectedOrigin)) {
                owners++;
            } else {
                return false;
            }
        }
        return owners == 1;
    }

    private boolean hasUniqueModClassOrigin(Path expectedOrigin, String entryName) {
        Map<String, byte[]> expectedEntries = startupClassEntries.get(expectedOrigin);
        Set<String> expectedModIds = modIdsByOrigin.getOrDefault(expectedOrigin, Set.of());
        if (!modOrigins.contains(expectedOrigin)
                || expectedEntries == null
                || !expectedEntries.containsKey(entryName)
                || expectedModIds.isEmpty()
                || !matchesStartupClassEntry(expectedOrigin, entryName)) {
            return false;
        }
        for (Path origin : modOrigins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            if (entries == null || !entries.containsKey(entryName) || !matchesStartupClassEntry(origin, entryName)) {
                if (entries != null && entries.containsKey(entryName)) {
                    return false;
                }
                continue;
            }
            if (!expectedModIds.equals(modIdsByOrigin.getOrDefault(origin, Set.of()))) {
                return false;
            }
        }
        return true;
    }

    private boolean hasUniqueSystemClasspathClassOrigin(Path expectedOrigin, String entryName) {
        int owners = 0;
        Set<Path> verifiedSystemOrigins = new HashSet<>(startupSystemClasspathOrigins);
        verifiedSystemOrigins.addAll(pinnedFabricLoaderOrigins);
        for (Path origin : verifiedSystemOrigins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            // These are the immutable entries captured with the startup classpath.
            // The selected host's current archive entry is checked by the caller.
            if (entries == null || !entries.containsKey(entryName)) {
                continue;
            }
            if (origin.equals(expectedOrigin)) {
                owners++;
            } else {
                return false;
            }
        }
        return owners == 1;
    }

    private String fabricModIdAtClasspathOriginUnchecked(Path origin) {
        try {
            return fabricModIdAtClasspathOrigin(origin);
        } catch (IOException unavailable) {
            return "<unreadable>";
        }
    }

    synchronized String explainLambdaHostTrust(Class<?> hostClass) {
        if (hostClass == null || hostClass.getClassLoader() == null) {
            return "lambda_host=missing-class-or-loader";
        }
        ClassLoader loader = hostClass.getClassLoader();
        Path origin = codeSourcePath(hostClass.getProtectionDomain());
        String entryName = hostClass.getName().replace('.', '/') + ".class";
        return "lambda_origin=" + origin
                + " lambda_loader=" + loader.getClass().getName()
                + " lambda_loader_identity=" + System.identityHashCode(loader)
                + " lambda_system_loader=" + (loader == ClassLoader.getSystemClassLoader())
                + " lambda_target_loader=" + (loader == fabricTargetLoader)
                + " lambda_target_loader_identity=" + (fabricTargetLoader == null
                        ? "<missing>" : System.identityHashCode(fabricTargetLoader))
                + " lambda_target_captured=" + fabricLauncherClassPathCaptured
                + " lambda_mod_origin=" + (origin != null && modOrigins.contains(origin))
                + " lambda_mod_inventory_complete=" + modOriginsCaptured
                + " lambda_recorded_mod_ids=" + (origin == null ? Set.of() : modIdsByOrigin.getOrDefault(origin, Set.of()))
                + " lambda_mod_id=" + (origin == null ? "<unavailable>" : fabricModIdAtClasspathOriginUnchecked(origin))
                + " lambda_resource=" + describeClassResource(loader, entryName)
                + " lambda_resource_matches="
                + (origin != null && fabricResourceMatchesOrigin(loader, origin, entryName))
                + " lambda_unique_fabric_entry="
                + (origin != null && hasUniqueResolvedClassOrigin(origin, entryName))
                + " lambda_unique_mod_entry="
                + (origin != null && hasUniqueModClassOrigin(origin, entryName))
                + " lambda_resolved_fabric_entry="
                + (origin != null && resolvedFabricClassPathOrigins.contains(origin))
                + " lambda_startup_loader="
                + (origin != null && startupLoaderOrigins.contains(
                        new LoaderOriginIdentity(origin, new LoaderIdentity(loader))))
                + " lambda_archive_entry_matches="
                + (origin != null && matchesStartupClassEntry(origin, entryName))
                + " lambda_unique_system_entry="
                + (origin != null && hasUniqueSystemClasspathClassOrigin(origin, entryName));
    }

    private static String describeClassResource(ClassLoader loader, String entryName) {
        URL resource = loader.getResource(entryName);
        if (resource == null) {
            return "<missing>";
        }
        String description = resource.getProtocol() + ":" + resource.toExternalForm();
        try {
            var connection = resource.openConnection();
            if (connection instanceof JarURLConnection jarConnection) {
                description += "[jar=" + jarConnection.getJarFileURL()
                        + ",entry=" + jarConnection.getEntryName()
                        + ",multi_release=" + jarConnection.getJarFile().isMultiRelease() + "]";
            } else {
                description += "[connection=" + connection.getClass().getName() + "]";
            }
        } catch (IOException unavailable) {
            description += "[connection_error=" + unavailable.getClass().getSimpleName() + "]";
        }
        return description;
    }

    synchronized String explainStartupClassOrigin(
            String internalClassName, ClassLoader loader, ProtectionDomain protectionDomain) {
        Path origin = codeSourcePath(protectionDomain);
        if (internalClassName == null || loader == null || origin == null) {
            return "missing-name-loader-or-code-source";
        }
        String entryName = internalClassName.replace('.', '/') + ".class";
        Map<String, byte[]> entries = startupClassEntries.get(origin);
        boolean startupOrigin = startupOrigins.contains(origin);
        boolean startupLoader = startupLoaderOrigins.contains(
                new LoaderOriginIdentity(origin, new LoaderIdentity(loader)));
        boolean capturedEntry = entries != null && entries.containsKey(entryName);
        boolean unchangedEntry = capturedEntry && matchesClassEntry(origin, entries, entryName);
        return "origin=" + origin
                + " startup_origin=" + startupOrigin
                + " startup_loader=" + startupLoader
                + " captured_entry=" + capturedEntry
                + " unchanged_entry=" + unchangedEntry
                + " system_classpath=" + (origin != null && startupSystemClasspathOrigins.contains(origin))
                + " fabric_classpath=" + (origin != null && resolvedFabricClassPathOrigins.contains(origin))
                + " system_loader=" + (loader == ClassLoader.getSystemClassLoader())
                + " fabric_target_loader=" + (loader == fabricTargetLoader)
                + " fabric_target_loader_type="
                + (fabricTargetLoader == null ? "<unavailable>" : fabricTargetLoader.getClass().getName())
                + " candidate_loader_type=" + loader.getClass().getName()
                + " fabric_classpath_captured=" + fabricLauncherClassPathCaptured;
    }

    boolean permits(
            String internalClassName,
            ClassLoader loader,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (internalClassName == null || loader == null || classfileBuffer == null) {
            return false;
        }
        String entryName = internalClassName + ".class";
        Path origin = codeSourcePath(protectionDomain);
        boolean fabricTarget;
        synchronized (this) {
            if (origin == null
                    || !startupOrigins.contains(origin)
                    || !startupLoaderOrigins.contains(
                            new LoaderOriginIdentity(origin, new LoaderIdentity(loader)))
                    || !matchesStartupClassEntry(origin, entryName)) {
                return false;
            }
            fabricTarget = loader == fabricTargetLoader && fabricClassBytesLookup != null;
            if (!fabricTarget) {
                return matchesStartupClassBytes(origin, entryName, classfileBuffer);
            }
        }
        return matchesFabricClassBytes(internalClassName, entryName, origin, loader, classfileBuffer);
    }

    String explainClassDefinitionRejection(
            String internalClassName, ClassLoader loader, ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (internalClassName == null || loader == null || classfileBuffer == null) {
            return "missing-name-loader-or-bytes";
        }
        Path origin = codeSourcePath(protectionDomain);
        if (origin == null) {
            return "missing-code-source";
        }
        String entryName = internalClassName + ".class";
        synchronized (this) {
            if (!startupOrigins.contains(origin)) {
                return "origin-not-in-startup-inventory:" + origin;
            }
            if (!startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, new LoaderIdentity(loader)))) {
                return "loader-origin-not-in-startup-inventory:" + origin;
            }
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            if (entries == null || !entries.containsKey(entryName)) {
                return "class-entry-not-captured-at-startup:" + origin;
            }
            byte[] currentEntryDigest = hashClassEntry(origin, entryName);
            if (currentEntryDigest == null) {
                return "startup-class-entry-could-not-be-read:" + origin;
            }
            if (!MessageDigest.isEqual(entries.get(entryName), currentEntryDigest)) {
                return "startup-class-entry-changed-after-capture:" + origin;
            }
        }
        if (loader != fabricTargetLoader || fabricClassBytesLookup == null) {
            return matchesStartupClassBytes(origin, entryName, classfileBuffer)
                    ? "would-permit-artifact-bytes"
                    : "artifact-class-bytes-do-not-match-origin:" + origin;
        }
        if (!fabricResourceMatchesOrigin(loader, origin, entryName)) {
            return "fabric-resource-origin-mismatch:" + origin;
        }
        if (!fabricClassTweakerTargetsMatch()) {
            return "fabric-class-tweaker-targets-changed";
        }
        byte[] expectedDigest = frozenTweakerClassDigests.get(internalClassName);
        if (expectedDigest == null) {
            try {
                byte[] expectedBytes = fabricClassBytesLookup.getClassByteArray(internalClassName.replace('/', '.'));
                if (expectedBytes == null || !fabricClassTweakerTargetsMatch()) {
                    return "fabric-class-tweaker-output-unavailable-or-targets-changed";
                }
                expectedDigest = hash(expectedBytes);
            } catch (ReflectiveOperationException | RuntimeException unavailable) {
                return "fabric-class-tweaker-output-error:" + unavailable.getClass().getName();
            }
        }
        return MessageDigest.isEqual(expectedDigest, hash(classfileBuffer))
                ? "would-permit-frozen-fabric-bytes"
                : "frozen-fabric-transformer-bytes-do-not-match";
    }

    void installFabricClassBytesForTesting(
            ClassLoader targetLoader,
            FabricClassBytesLookup classBytesLookup,
            Supplier<Set<String>> currentTweakerTargets,
            Set<String> frozenTweakerTargets,
            Map<String, byte[]> frozenTweakerClassBytes) {
        fabricTargetLoader = targetLoader;
        fabricClassBytesLookup = classBytesLookup;
        fabricClassTweakerTargets = currentTweakerTargets;
        frozenFabricClassTweakerTargets = Set.copyOf(frozenTweakerTargets);
        Map<String, byte[]> digests = new HashMap<>();
        for (Map.Entry<String, byte[]> entry : frozenTweakerClassBytes.entrySet()) {
            digests.put(entry.getKey(), hash(entry.getValue()));
        }
        frozenTweakerClassDigests = Map.copyOf(digests);
    }

    synchronized String threadStartViolation(Class<?>[] callerClasses) {
        for (Class<?> caller : callerClasses) {
            if (caller == null
                    || caller.getClassLoader() == null
                    || caller.getClassLoader() == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            Class<?> artifactCaller = archivedNestHostCaller(caller, callerClasses);
            if (artifactCaller == null) {
                return caller.getName();
            }
            Path origin = codeSourcePath(artifactCaller.getProtectionDomain());
            LoaderIdentity loader = new LoaderIdentity(artifactCaller.getClassLoader());
            if (origin != null
                    && infrastructureSources.contains(new InfrastructureSource(origin, loader))) {
                if (matchesStartupClassEntry(origin, artifactCaller.getName().replace('.', '/') + ".class")) {
                    continue;
                }
                return artifactCaller.getName();
            }
            if (!modOriginsCaptured) {
                if (isVerifiedPendingSystemClasspathCaller(artifactCaller, origin, loader)) {
                    continue;
                }
                return artifactCaller.getName();
            }
            if (origin == null || !startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, loader))) {
                return artifactCaller.getName();
            }
            if (!matchesStartupClassEntry(origin, artifactCaller.getName().replace('.', '/') + ".class")) {
                return artifactCaller.getName();
            }
            if (modOrigins.contains(origin)) {
                return artifactCaller.getName();
            }
        }
        return null;
    }

    synchronized String untrustedMixinCaller(
            StackFrame[] callerFrames, MixinMethodProvenanceIndex mixinMethodOrigins) {
        for (StackFrame frame : callerFrames) {
            String mixinClassName = mixinMethodOrigins.owner(frame);
            if (mixinClassName == null) {
                continue;
            }
            Path sourceOrigin = mixinMethodOrigins.sourceOrigin(frame);
            if (!isTrustedMixinClassName(mixinClassName, sourceOrigin)) {
                return describeUntrustedMixin(mixinClassName, sourceOrigin);
            }
        }
        return null;
    }

    private String describeUntrustedMixin(String mixinClassName, Path sourceOrigin) {
        String classEntry = mixinClassName.replace('.', '/') + ".class";
        StringBuilder description = new StringBuilder(256);
        description.append(mixinClassName).append("[resource=")
                .append(sourceOrigin == null ? "<unresolved>" : sourceOrigin)
                .append(", candidates=");
        int candidates = 0;
        for (Path origin : modOrigins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            if (entries == null || !entries.containsKey(classEntry)
                    || !matchesStartupClassEntry(origin, classEntry)) {
                continue;
            }
            if (candidates != 0) {
                description.append(';');
            }
            description.append(origin).append(" ids=")
                    .append(modIdsByOrigin.getOrDefault(origin, Set.of()));
            candidates++;
            if (description.length() >= 2048) {
                description.append(";…");
                break;
            }
        }
        if (candidates == 0) {
            description.append("<none>");
        }
        return description.append(']').toString();
    }

    synchronized boolean isTrustedMixinClassName(String mixinClassName, Path sourceOrigin) {
        return isTrustedMixinClassName(mixinClassName, sourceOrigin, null);
    }

    synchronized boolean isTrustedMixinClassName(
            String mixinClassName, Path sourceOrigin, String expectedModId) {
        if (mixinClassName == null || sourceOrigin == null || !modOriginsCaptured) {
            return false;
        }
        String classEntry = mixinClassName.replace('.', '/') + ".class";
        int matchingOrigins = 0;
        int classEntryOrigins = 0;
        for (Path origin : modOrigins) {
            Map<String, byte[]> entries = startupClassEntries.get(origin);
            if (entries == null
                    || !entries.containsKey(classEntry)
                    || !matchesStartupClassEntry(origin, classEntry)) {
                continue;
            }
            classEntryOrigins++;
            if (!origin.equals(sourceOrigin)) {
                continue;
            }
            Set<String> modIds = modIdsByOrigin.getOrDefault(origin, Set.of());
            if (!allPinnedRuntimeModIds(modIds)
                    || expectedModId != null && !modIds.contains(expectedModId)) {
                return false;
            }
            matchingOrigins++;
        }
        return matchingOrigins == 1 && classEntryOrigins == 1;
    }

    static boolean isTrustedMixinClassName(
            List<PostStopArtifactOrigin> origins,
            String mixinClassName,
            Path sourceOrigin,
            String expectedModId) {
        if (mixinClassName == null || sourceOrigin == null || expectedModId == null) {
            return false;
        }
        String classEntry = mixinClassName.replace('.', '/') + ".class";
        int matchingOrigins = 0;
        int classEntryOrigins = 0;
        Map<Path, PostStopMixinOriginProof> countedOrigins = new HashMap<>();
        for (PostStopArtifactOrigin candidate : origins) {
            if (!candidate.mod()) {
                continue;
            }
            String capturedEntry = candidate.classEntryDigests().get(classEntry);
            if (capturedEntry == null
                    || !matchesPostStopClassEntry(candidate.origin(), candidate.classEntryDigests(), classEntry)) {
                continue;
            }
            PostStopMixinOriginProof previous = countedOrigins.putIfAbsent(
                    candidate.origin(), new PostStopMixinOriginProof(capturedEntry, candidate.modIds()));
            if (previous != null) {
                // Collapse repeated terminal inventories only when their path and
                // frozen digest evidence agree; no ClassLoader identity survives stop.
                if (!previous.classEntryDigest().equals(capturedEntry)
                        || !previous.modIds().equals(candidate.modIds())) {
                    return false;
                }
                continue;
            }
            classEntryOrigins++;
            if (!candidate.origin().equals(sourceOrigin)) {
                continue;
            }
            if (!allPinnedRuntimeModIds(candidate.modIds()) || !candidate.modIds().contains(expectedModId)) {
                return false;
            }
            matchingOrigins++;
        }
        return matchingOrigins == 1 && classEntryOrigins == 1;
    }

    static boolean isPinnedRuntimeModId(String modId) {
        return PINNED_RUNTIME_MOD_IDS.contains(modId);
    }

    private static boolean allPinnedRuntimeModIds(Set<String> modIds) {
        if (modIds.isEmpty()) {
            return false;
        }
        for (String modId : modIds) {
            if (!isPinnedRuntimeModId(modId)) {
                return false;
            }
        }
        return true;
    }

    synchronized String threadStartTargetViolation(Class<? extends Thread> threadClass, Runnable target) {
        String untrustedThread = untrustedThreadTargetClass(threadClass);
        return untrustedThread != null
                ? untrustedThread
                : untrustedThreadTargetClass(target == null ? null : target.getClass());
    }

    private String untrustedThreadTargetClass(Class<?> candidateClass) {
        if (candidateClass == null) {
            return null;
        }
        ClassLoader loader = candidateClass.getClassLoader();
        if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
            return null;
        }
        Class<?> artifactClass = archivedNestHost(candidateClass);
        if (artifactClass == null) {
            return candidateClass.getName();
        }
        Path origin = codeSourcePath(artifactClass.getProtectionDomain());
        LoaderIdentity loaderIdentity = new LoaderIdentity(artifactClass.getClassLoader());
        String classEntry = artifactClass.getName().replace('.', '/') + ".class";
        if (origin == null
                || !startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, loaderIdentity))
                || !matchesStartupClassEntry(origin, classEntry)
                || modOrigins.contains(origin) && !minecraftOrigins.contains(origin)) {
            return artifactClass.getName();
        }
        return null;
    }

    synchronized String trustedThreadStartCaller(Class<?>[] callerClasses) {
        for (Class<?> caller : callerClasses) {
            if (caller == null
                    || caller.getClassLoader() == null
                    || caller.getClassLoader() == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            Class<?> artifactCaller = archivedNestHostCaller(caller, callerClasses);
            if (artifactCaller == null) {
                continue;
            }
            Path origin = codeSourcePath(artifactCaller.getProtectionDomain());
            LoaderIdentity loader = new LoaderIdentity(artifactCaller.getClassLoader());
            if (origin != null
                    && infrastructureSources.contains(new InfrastructureSource(origin, loader))) {
                if (matchesStartupClassEntry(origin, artifactCaller.getName().replace('.', '/') + ".class")) {
                    continue;
                }
                return artifactCaller.getName();
            }
            if (origin != null
                    && startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, loader))
                    && matchesStartupClassEntry(origin, artifactCaller.getName().replace('.', '/') + ".class")
                    && !modOrigins.contains(origin)) {
                return artifactCaller.getName();
            }
        }
        return null;
    }

    String summary() {
        return "loaded_classes=" + loadedClassCount
                + " origins=" + startupOrigins.size()
                + " mod_origins=" + modOrigins.size()
                + " mod_inventory=" + (modOriginsCaptured ? "complete" : "pending")
                + " loaders=" + startupLoaders.size();
    }

    void recordStartupOrigin(Path source) {
        addOrigin(source);
    }

    void recordModOrigin(Path source) {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null) {
            return;
        }
        addOrigin(normalized);
        if (modOrigins.add(normalized) && modOrigins.size() > maximumEntries) {
            throw new IllegalStateException("Mod code-origin inventory exceeded its bounded capacity");
        }
    }

    void recordModIdForOrigin(Path source, String modId) {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null || !modOrigins.contains(normalized) || modId == null || modId.isBlank()) {
            throw new IllegalStateException("Mod identity must refer to an inventoried Mod artifact");
        }
        Set<String> modIds = modIdsByOrigin.get(normalized);
        if (modIds == null) {
            modIds = new HashSet<>();
            modIdsByOrigin.put(normalized, modIds);
        }
        modIds.add(modId);
    }

    void recordMinecraftOrigin(Path source) {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null) {
            throw new IllegalStateException("Minecraft code origin is unavailable");
        }
        addNormalizedOrigin(normalized);
        minecraftOrigins.add(normalized);
    }

    Set<Path> modOriginsSnapshot() {
        return Set.copyOf(modOrigins);
    }

    synchronized boolean refreshModOrigins(Instrumentation instrumentation, Class<?>[] callerClasses) {
        captureSystemLaunchInfrastructure(callerClasses);
        if (modOriginsCaptured) {
            return true;
        }
        Class<?>[] loadedClasses = instrumentation.getAllLoadedClasses();
        captureSystemLaunchInfrastructure(loadedClasses);
        boolean captured = captureFabricModOrigins(loadedClasses);
        return captured;
    }

    boolean modOriginsCaptured() {
        return modOriginsCaptured;
    }

    synchronized boolean isVerifiedStartupInfrastructureClass(Class<?> candidate) {
        if (candidate == null || candidate.getClassLoader() == null) {
            return false;
        }
        Path origin = codeSourcePath(candidate.getProtectionDomain());
        LoaderIdentity loader = new LoaderIdentity(candidate.getClassLoader());
        String entry = candidate.getName().replace('.', '/') + ".class";
        return origin != null
                && infrastructureSources.contains(new InfrastructureSource(origin, loader))
                && matchesStartupClassEntry(origin, entry);
    }

    synchronized boolean isVerifiedFabricLoaderImplementationClass(Class<?> candidate) {
        if (candidate == null
                || candidate.getClassLoader() == null
                || !candidate.getName().startsWith("net.fabricmc.loader.impl.")) {
            return false;
        }
        Path origin = codeSourcePath(candidate.getProtectionDomain());
        String entry = candidate.getName().replace('.', '/') + ".class";
        if (origin == null) {
            return false;
        }
        LoaderOriginIdentity loaderOrigin = new LoaderOriginIdentity(
                origin, new LoaderIdentity(candidate.getClassLoader()));
        if ((!startupLoaderOrigins.contains(loaderOrigin) || !matchesStartupClassEntry(origin, entry))
                && !capturePinnedFabricLoaderSystemArchive(
                        candidate.getClassLoader(), origin, candidate.getName().replace('.', '/'))) {
            return false;
        }
        if (!startupLoaderOrigins.contains(loaderOrigin)
                || !matchesStartupClassEntry(origin, entry)
                || !fabricResourceMatchesOrigin(candidate.getClassLoader(), origin, entry)) {
            return false;
        }
        if (fabricLoaderApiClass != null) {
            return candidate.getClassLoader() == fabricLoaderApiClass.getClassLoader()
                    && origin.equals(codeSourcePath(fabricLoaderApiClass.getProtectionDomain()));
        }
        // The implementation can run before any Fabric API lookup has caused a
        // Mod inventory refresh. Authenticate that early caller directly from the
        // frozen loader artifact's own metadata and API class resource instead of
        // inferring trust from a package prefix or arbitrary startup jar.
        if (!(startupSystemClasspathOrigins.contains(origin) || pinnedFabricLoaderOrigins.contains(origin))
                || !"fabricloader".equals(fabricModIdAtClasspathOriginUnchecked(origin))) {
            return false;
        }
        return fabricResourceMatchesOrigin(
                candidate.getClassLoader(), origin, "net/fabricmc/loader/api/FabricLoader.class");
    }

    synchronized boolean isVerifiedResolvedPinnedFabricLoaderImplementationClass(Class<?> candidate) {
        if (candidate == null
                || candidate.isHidden()
                || candidate.getClassLoader() == null
                || candidate.getClassLoader() != fabricTargetLoader
                || !candidate.getName().startsWith("net.fabricmc.loader.impl.")
                || !fabricLauncherClassPathCaptured
                || fabricLoaderApiClass == null) {
            return false;
        }
        Path origin = codeSourcePath(candidate.getProtectionDomain());
        Path apiOrigin = codeSourcePath(fabricLoaderApiClass.getProtectionDomain());
        String entryName = candidate.getName().replace('.', '/') + ".class";
        if (origin == null
                || !origin.equals(apiOrigin)
                || !resolvedFabricClassPathOrigins.contains(origin)
                || modOrigins.contains(origin)
                || minecraftOrigins.contains(origin)
                || !"fabricloader".equals(fabricModIdAtClasspathOriginUnchecked(origin))
                || !verifiedPinnedFabricLoaderArtifactOrigins.contains(origin)
                        && !cacheVerifiedPinnedFabricLoaderArchive(origin)
                || !matchesStartupClassEntry(origin, entryName)
                || !fabricResourceMatchesOrigin(candidate.getClassLoader(), origin, entryName)
                || !fabricResourceMatchesOrigin(
                        candidate.getClassLoader(), origin, "net/fabricmc/loader/api/FabricLoader.class")
                || !hasUniqueResolvedClassOrigin(origin, entryName)) {
            return false;
        }
        return true;
    }

    private boolean cacheVerifiedPinnedFabricLoaderArchive(Path origin) {
        if (!isPinnedFabricLoaderArchive(origin)) {
            return false;
        }
        verifiedPinnedFabricLoaderArtifactOrigins.add(origin);
        return true;
    }

    synchronized boolean isVerifiedFabricLoaderImplementationClass(
            String internalName, ClassLoader loader, ProtectionDomain protectionDomain, byte[] classBytes) {
        if (internalName == null
                || !internalName.startsWith("net/fabricmc/loader/impl/")
                || loader == null
                || classBytes == null) {
            return false;
        }
        Path origin = codeSourcePath(protectionDomain);
        if (origin == null) {
            return false;
        }
        if (!startupOrigins.contains(origin)
                && !capturePinnedFabricLoaderSystemArchive(loader, origin, internalName)) {
            return false;
        }
        if (!permits(internalName, loader, protectionDomain, classBytes)) {
            return false;
        }
        if (fabricLoaderApiClass != null) {
            return loader == fabricLoaderApiClass.getClassLoader()
                    && origin.equals(codeSourcePath(fabricLoaderApiClass.getProtectionDomain()));
        }
        return (startupSystemClasspathOrigins.contains(origin) || pinnedFabricLoaderOrigins.contains(origin))
                && "fabricloader".equals(fabricModIdAtClasspathOriginUnchecked(origin))
                && fabricResourceMatchesOrigin(
                        loader, origin, "net/fabricmc/loader/api/FabricLoader.class");
    }

    private boolean capturePinnedFabricLoaderSystemArchive(
            ClassLoader loader, Path origin, String internalName) {
        if (loader != ClassLoader.getSystemClassLoader()
                || !isPinnedFabricLoaderArchive(origin)
                || !"fabricloader".equals(fabricModIdAtClasspathOriginUnchecked(origin))) {
            return false;
        }
        String entryName = internalName + ".class";
        // Fabric's Dev Launcher appends this exact, version-pinned Loader jar
        // to the system loader after agent premain. Keep it distinct from the
        // startup classpath while freezing its archive and loader identity.
        Path normalized = normalizeCapturedCodePath(origin);
        if (normalized == null) {
            return false;
        }
        recordClassPathOrigin(loader, normalized);
        pinnedFabricLoaderOrigins.add(normalized);
        return pinnedFabricLoaderOrigins.contains(normalized)
                && matchesStartupClassEntry(normalized, entryName)
                && hasUniqueSystemClasspathClassOrigin(normalized, entryName)
                && fabricResourceMatchesOrigin(loader, normalized, entryName);
    }

    static boolean isPinnedFabricLoaderArchive(Path origin) {
        if (origin == null
                || !Files.isRegularFile(origin, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(origin)) {
            return false;
        }
        try {
            long size = Files.size(origin);
            if (size <= 0 || size > 64L * 1024L * 1024L
                    || !"fabricloader".equals(fabricModIdAtClasspathOrigin(origin))) {
                return false;
            }
            return PINNED_FABRIC_LOADER_SHA256.equals(HexFormat.of().formatHex(hashFile(origin)));
        } catch (IOException unavailable) {
            return false;
        }
    }

    private boolean pinBootstrapLoggerArtifact(Path origin) {
        Path normalized = normalizeCapturedCodePath(origin);
        if (normalized == null) {
            return false;
        }
        if (pinnedBootstrapLoggerArtifactOrigins.contains(normalized)) {
            return true;
        }
        if (!isPinnedBootstrapLoggerArtifact(normalized)) {
            return false;
        }
        pinnedBootstrapLoggerArtifactOrigins.add(normalized);
        return true;
    }

    static boolean isPinnedBootstrapLoggerArtifact(Path origin) {
        if (origin == null
                || !Files.isRegularFile(origin, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(origin)) {
            return false;
        }
        String expectedDigest = switch (origin.getFileName().toString()) {
            case "log4j-api-2.19.0.jar" -> PINNED_LOG4J_API_SHA256;
            case "log4j-core-2.19.0.jar" -> PINNED_LOG4J_CORE_SHA256;
            case "logging-1.1.1.jar" -> PINNED_MOJANG_LOGGING_SHA256;
            default -> null;
        };
        if (expectedDigest == null) {
            return false;
        }
        try {
            long size = Files.size(origin);
            return size > 0
                    && size <= 64L * 1024L * 1024L
                    && expectedDigest.equals(HexFormat.of().formatHex(hashFile(origin)));
        } catch (IOException unavailable) {
            return false;
        }
    }

    synchronized boolean isTrustedPinnedBootstrapLoggerClass(
            Class<?> candidate, Set<Long> artifactIds, Module expectedModule) {
        if (candidate == null
                || candidate.isHidden()
                || !isPinnedBootstrapLoggerClassName(candidate.getName())
                || candidate.getClassLoader() != fabricTargetLoader
                || expectedModule == null
                || candidate.getModule() != expectedModule) {
            return false;
        }
        Path origin = codeSourcePath(candidate.getProtectionDomain());
        String entryName = candidate.getName().replace('.', '/') + ".class";
        if (origin == null
                || !pinnedBootstrapLoggerArtifactOrigins.contains(origin)
                || !artifactIds.contains((long) stableRuntimeArtifactId(origin))
                || !resolvedFabricClassPathOrigins.contains(origin)
                || modOrigins.contains(origin)
                || minecraftOrigins.contains(origin)
                || fabricModIdAtClasspathOriginUnchecked(origin) != null) {
            return false;
        }
        LoaderOriginIdentity loaderOrigin = new LoaderOriginIdentity(origin, new LoaderIdentity(fabricTargetLoader));
        if (!startupLoaderOrigins.contains(loaderOrigin)) {
            if (!fabricResourceMatchesOrigin(fabricTargetLoader, origin, entryName)) {
                return false;
            }
            recordClassPathOrigin(fabricTargetLoader, origin);
        }
        return startupLoaderOrigins.contains(loaderOrigin)
                && matchesStartupClassEntry(origin, entryName)
                && fabricResourceMatchesOrigin(fabricTargetLoader, origin, entryName)
                && hasUniqueResolvedClassOrigin(origin, entryName);
    }

    synchronized boolean isTrustedPinnedBootstrapLoggerPair(
            Class<?> caller, Class<?> lookupClass, Set<Long> artifactIds, Module expectedModule) {
        if (caller == null
                || lookupClass == null
                || caller.isHidden()
                || lookupClass.isHidden()
                || caller == lookupClass
                || caller.getClassLoader() != lookupClass.getClassLoader()
                || caller.getModule() != lookupClass.getModule()
                || caller.getModule() != expectedModule) {
            return false;
        }
        Path callerOrigin = codeSourcePath(caller.getProtectionDomain());
        Path lookupOrigin = codeSourcePath(lookupClass.getProtectionDomain());
        return callerOrigin != null
                && callerOrigin.equals(lookupOrigin)
                && isTrustedPinnedBootstrapLoggerClass(caller, artifactIds, expectedModule)
                && isTrustedPinnedBootstrapLoggerClass(lookupClass, artifactIds, expectedModule);
    }

    private static boolean isPinnedBootstrapLoggerClassName(String className) {
        return className.startsWith("org.apache.logging.log4j.")
                || className.startsWith("com.mojang.logging.");
    }

    List<PostStopArtifactOrigin> postStopArtifactOriginsSnapshot() {
        Map<Path, PostStopArtifactOrigin> result = new HashMap<>();
        for (LoaderOriginIdentity identity : startupLoaderOrigins) {
            Path origin = identity.origin();
            result.putIfAbsent(origin, postStopArtifactOrigin(
                    origin,
                    modOrigins.contains(origin) && !minecraftOrigins.contains(origin),
                    modIdsByOrigin.getOrDefault(origin, Set.of())));
        }
        return result.values().stream()
                .sorted(Comparator.comparing(candidate -> candidate.origin().toString()))
                .toList();
    }

    List<PostStopArtifactOrigin> postStopMixinArtifactOriginsSnapshot() {
        if (!modOriginsCaptured) {
            return List.of();
        }
        List<PostStopArtifactOrigin> result = new ArrayList<>(modOrigins.size());
        for (Path origin : modOrigins) {
            result.add(postStopArtifactOrigin(origin, true, modIdsByOrigin.getOrDefault(origin, Set.of())));
        }
        result.sort(Comparator.comparing(candidate -> candidate.origin().toString()));
        return List.copyOf(result);
    }

    private PostStopArtifactOrigin postStopArtifactOrigin(Path origin, boolean mod, Set<String> modIds) {
        Map<String, String> immutableDigests = new HashMap<>();
        for (Map.Entry<String, byte[]> entry : startupClassEntries.getOrDefault(origin, Map.of()).entrySet()) {
            immutableDigests.put(entry.getKey(), HexFormat.of().formatHex(entry.getValue()));
        }
        return new PostStopArtifactOrigin(origin, mod, Set.copyOf(modIds), Map.copyOf(immutableDigests));
    }

    static List<PostStopArtifactOrigin> terminalArtifactOrigins(
            RuntimeClassOriginIndex startup, RuntimeClassOriginIndex thread, RuntimeClassOriginIndex lifecycle) {
        // The final startup inventory is complete before the runtime guard arms. The
        // earlier thread inventory is only provisional and can contain partial Mod IDs
        // for the same artifact/loader pair, so it must not make a trusted final origin
        // ambiguous after SERVER_STOPPED. Fall back only when no final baseline exists.
        RuntimeClassOriginIndex authoritative = startup != null
                ? startup
                : thread != null ? thread : lifecycle;
        return authoritative == null ? List.of() : authoritative.postStopArtifactOriginsSnapshot();
    }

    static List<PostStopArtifactOrigin> terminalMixinArtifactOrigins(
            RuntimeClassOriginIndex startup, RuntimeClassOriginIndex thread, RuntimeClassOriginIndex lifecycle) {
        RuntimeClassOriginIndex authoritative = startup != null
                ? startup
                : thread != null ? thread : lifecycle;
        return authoritative == null ? List.of() : authoritative.postStopMixinArtifactOriginsSnapshot();
    }

    static boolean hasTrustedNonModStartupClass(List<PostStopArtifactOrigin> origins, Class<?> hostClass) {
        ClassLoader loader = hostClass.getClassLoader();
        if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
            return true;
        }
        Path origin = codeSourcePath(hostClass.getProtectionDomain());
        if (origin == null) {
            return false;
        }
        String classEntry = hostClass.getName().replace('.', '/') + ".class";
        for (PostStopArtifactOrigin candidate : origins) {
            if (!candidate.mod()
                    && candidate.origin().equals(origin)
                    && matchesPostStopClassEntry(candidate.origin(), candidate.classEntryDigests(), classEntry)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasTrustedNonModStartupPair(
            List<PostStopArtifactOrigin> origins, Class<?> callerClass, Class<?> lookupClass) {
        if (callerClass == null || lookupClass == null || callerClass.isHidden() || lookupClass.isHidden()) {
            return false;
        }
        if (isEarlyLog4jWarmupSelfPair(callerClass, lookupClass)) {
            return false;
        }
        if (callerClass == lookupClass) {
            return hasTrustedNonModStartupClass(origins, lookupClass);
        }
        ClassLoader loader = callerClass.getClassLoader();
        if (loader == null || loader != lookupClass.getClassLoader()
                || callerClass.getModule() != lookupClass.getModule()) {
            return false;
        }
        Path callerOrigin = codeSourcePath(callerClass.getProtectionDomain());
        Path lookupOrigin = codeSourcePath(lookupClass.getProtectionDomain());
        return callerOrigin != null
                && callerOrigin.equals(lookupOrigin)
                && hasTrustedNonModStartupClass(origins, callerClass)
                && hasTrustedNonModStartupClass(origins, lookupClass);
    }

    static String firstModOrUnknownCaller(List<PostStopArtifactOrigin> origins, Class<?>[] callerClasses) {
        for (Class<?> caller : callerClasses) {
            if (caller == null) {
                continue;
            }
            ClassLoader loader = caller.getClassLoader();
            if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            Class<?> artifactCaller = archivedNestHostCaller(caller, callerClasses);
            if (artifactCaller == null) {
                return caller.getName();
            }
            Path origin = codeSourcePath(artifactCaller.getProtectionDomain());
            PostStopArtifactOrigin matched = null;
            for (PostStopArtifactOrigin candidate : origins) {
                if (origin != null
                        && candidate.origin().equals(origin)
                        && matchesPostStopClassEntry(
                                candidate.origin(),
                                candidate.classEntryDigests(),
                                artifactCaller.getName().replace('.', '/') + ".class")) {
                    matched = candidate;
                    break;
                }
            }
            if (matched == null || matched.mod()) {
                return caller.getName();
            }
        }
        return null;
    }

    static String firstUntrustedMixinCaller(
            List<PostStopArtifactOrigin> origins,
            StackFrame[] callerFrames,
            MixinMethodProvenanceIndex mixinMethodOrigins) {
        for (StackFrame frame : callerFrames) {
            String mixinClassName = mixinMethodOrigins.owner(frame);
            if (mixinClassName == null) {
                continue;
            }
            Path sourceOrigin = mixinMethodOrigins.sourceOrigin(frame);
            if (sourceOrigin == null) {
                return mixinClassName;
            }
            String classEntry = mixinClassName.replace('.', '/') + ".class";
            int matchingOrigins = 0;
            int classEntryOrigins = 0;
            for (PostStopArtifactOrigin candidate : origins) {
                if (candidate.mod()
                        && candidate.classEntryDigests().containsKey(classEntry)
                        && matchesPostStopClassEntry(candidate.origin(), candidate.classEntryDigests(), classEntry)) {
                    classEntryOrigins++;
                    if (!candidate.origin().equals(sourceOrigin)) {
                        continue;
                    }
                    if (!allPinnedRuntimeModIds(candidate.modIds())
                            || ++matchingOrigins > 1) {
                        return mixinClassName;
                    }
                }
            }
            if (matchingOrigins != 1 || classEntryOrigins != 1) {
                return mixinClassName;
            }
        }
        return null;
    }

    static boolean hasOnlyBootstrapOrPlatformCallers(Class<?>[] callerClasses) {
        for (Class<?> caller : callerClasses) {
            if (caller == null) {
                continue;
            }
            ClassLoader loader = caller.getClassLoader();
            if (loader != null && loader != ClassLoader.getPlatformClassLoader()) {
                return false;
            }
        }
        return true;
    }

    static String firstModOrUnknownThreadTarget(
            List<PostStopArtifactOrigin> origins, Class<? extends Thread> threadClass, Runnable target) {
        String untrustedThreadClass = firstModOrUnknownTargetClass(origins, threadClass);
        if (untrustedThreadClass != null) {
            return untrustedThreadClass;
        }
        return target == null ? null : firstModOrUnknownTargetClass(origins, target.getClass());
    }

    private static String firstModOrUnknownTargetClass(
            List<PostStopArtifactOrigin> origins, Class<?> candidateClass) {
        if (candidateClass == null) {
            return null;
        }
        ClassLoader loader = candidateClass.getClassLoader();
        if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
            return null;
        }
        Class<?> artifactClass = archivedNestHost(candidateClass);
        if (artifactClass == null) {
            return candidateClass.getName();
        }
        Path origin = codeSourcePath(artifactClass.getProtectionDomain());
        for (PostStopArtifactOrigin candidate : origins) {
            if (origin != null
                    && candidate.origin().equals(origin)
                    && matchesPostStopClassEntry(
                            candidate.origin(),
                            candidate.classEntryDigests(),
                            artifactClass.getName().replace('.', '/') + ".class")) {
                return candidate.mod() ? artifactClass.getName() : null;
            }
        }
        return candidateClass.getName();
    }

    private static Class<?> archivedNestHostCaller(Class<?> caller, Class<?>[] callerClasses) {
        if (!caller.isHidden()) {
            return caller;
        }
        Class<?> nestHost = caller.getNestHost();
        if (nestHost == caller || nestHost.isHidden()) {
            return null;
        }
        for (Class<?> candidate : callerClasses) {
            if (candidate == nestHost) {
                return nestHost;
            }
        }
        return null;
    }

    private static Class<?> archivedNestHost(Class<?> candidateClass) {
        if (!candidateClass.isHidden()) {
            return candidateClass;
        }
        Class<?> nestHost = candidateClass.getNestHost();
        return nestHost == candidateClass || nestHost.isHidden() ? null : nestHost;
    }

    void recordStartupLoader(ClassLoader loader, Path origin) {
        Path normalized = normalize(origin);
        if (normalized == null || !startupOrigins.contains(normalized) || loader == null) {
            throw new IllegalStateException("startup loader-origin pair is not backed by an inventoried origin");
        }
        addLoader(loader);
        addLoaderOrigin(normalized, loader);
    }

    void recordInfrastructureSource(Path source, ClassLoader loader) {
        if (loader == null) {
            throw new IllegalStateException("observer infrastructure needs a packaged origin and ClassLoader");
        }
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null) {
            throw new IllegalStateException("observer infrastructure needs a packaged origin and ClassLoader");
        }
        recordClassPathOrigin(loader, normalized);
        infrastructureSources.add(new InfrastructureSource(normalized, new LoaderIdentity(loader)));
    }

    void refreshStartupLoaders(Class<?>[] loadedClasses) {
        for (Class<?> loadedClass : loadedClasses) {
            ClassLoader loader = loadedClass.getClassLoader();
            if (loader == null) {
                continue;
            }
            Path origin = codeSourcePathForLoaderRefresh(loadedClass.getProtectionDomain());
            if (origin != null && startupOrigins.contains(origin)) {
                addLoader(loader);
                addLoaderOrigin(origin, loader);
            }
        }
    }

    private Path codeSourcePathForLoaderRefresh(ProtectionDomain protectionDomain) {
        if (protectionDomain == null || protectionDomain.getCodeSource() == null) {
            return null;
        }
        URL location = protectionDomain.getCodeSource().getLocation();
        if (location == null || !location.getProtocol().equals("file")) {
            return null;
        }
        String key = location.toExternalForm();
        Path cached = refreshedCodeSourcePaths.get(key);
        if (cached != null) {
            return cached;
        }
        Path resolved = codeSourcePath(protectionDomain);
        if (resolved != null) {
            refreshedCodeSourcePaths.put(key, resolved);
        }
        return resolved;
    }

    private void captureSystemClasspath() {
        String classpath = PostMixinObserverAgent.startupSystemClasspath();
        if (classpath == null) {
            throw new IllegalStateException("the agent did not freeze the JVM startup system classpath");
        }
        for (String entry : classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
            if (!entry.isBlank()) {
                recordSystemClasspathOrigin(Path.of(entry));
            }
        }
    }

    void recordSystemClasspathOrigin(Path source) {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null) {
            throw new IllegalStateException("the JVM startup classpath contains an unavailable code source");
        }
        startupSystemClasspathOrigins.add(normalized);
        recordClassPathOrigin(ClassLoader.getSystemClassLoader(), normalized);
    }

    private boolean isVerifiedPendingSystemClasspathCaller(
            Class<?> caller, Path origin, LoaderIdentity loader) {
        return origin != null
                && startupSystemClasspathOrigins.contains(origin)
                && !modOrigins.contains(origin)
                && !minecraftOrigins.contains(origin)
                && startupLoaderOrigins.contains(new LoaderOriginIdentity(origin, loader))
                && matchesStartupClassEntry(origin, caller.getName().replace('.', '/') + ".class");
    }

    private void captureObserverArtifact() {
        Class<?> observerClass = RuntimeClassOriginIndex.class;
        Path origin = codeSourcePath(observerClass.getProtectionDomain());
        if (origin == null) {
            throw new IllegalStateException("observer agent has no verifiable packaged code origin");
        }
        recordInfrastructureSource(origin, observerClass.getClassLoader());
    }

    private void captureSystemLaunchInfrastructure(Class<?>[] loadedClasses) {
        captureSystemInfrastructureClass(loadedClasses, RUNTIME_BRIDGE_CLASS);
        captureSystemInfrastructureClass(loadedClasses, FABRIC_DEV_LAUNCHER_MAIN);
    }

    private void captureSystemInfrastructureClass(Class<?>[] loadedClasses, String className) {
        Class<?> infrastructureClass = selectSystemDefinedClass(
                loadedClasses, className, ClassLoader.getSystemClassLoader());
        if (infrastructureClass == null) {
            return;
        }
        Path origin = codeSourcePath(infrastructureClass.getProtectionDomain());
        if (origin == null) {
            throw new IllegalStateException("runtime infrastructure has no verifiable code source: " + className);
        }
        recordClassPathOrigin(infrastructureClass.getClassLoader(), origin);
        if (!matchesStartupClassEntry(origin, className.replace('.', '/') + ".class")) {
            throw new IllegalStateException("runtime infrastructure entry does not match its archived class bytes: "
                    + className);
        }
        recordInfrastructureSource(origin, infrastructureClass.getClassLoader());
    }

    private void recordRuntimeBridgeInfrastructure(Class<?> runtimeBridge) {
        if (!RUNTIME_BRIDGE_CLASS.equals(runtimeBridge.getName())
                || runtimeBridge.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("runtime bridge is not the pinned system-loader class");
        }
        Path origin = codeSourcePath(runtimeBridge.getProtectionDomain());
        if (origin == null) {
            throw new IllegalStateException("runtime bridge has no verifiable code source");
        }
        String bridgeEntry = runtimeBridge.getName().replace('.', '/') + ".class";
        recordClassPathOrigin(runtimeBridge.getClassLoader(), origin);
        if (!matchesStartupClassEntry(origin, bridgeEntry)) {
            throw new IllegalStateException("runtime bridge class bytes do not match its captured artifact");
        }
        recordInfrastructureSource(origin, runtimeBridge.getClassLoader());
    }

    static Class<?> selectSystemDefinedClass(
            Class<?>[] loadedClasses, String className, ClassLoader systemClassLoader) {
        Class<?> systemDefinition = null;
        boolean nonSystemDefinition = false;
        for (Class<?> loadedClass : loadedClasses) {
            if (!className.equals(loadedClass.getName())) {
                continue;
            }
            if (loadedClass.getClassLoader() != systemClassLoader) {
                nonSystemDefinition = true;
                continue;
            }
            if (systemDefinition != null && systemDefinition != loadedClass) {
                throw new IllegalStateException(
                        "multiple system runtime infrastructure classes have been defined: " + className);
            }
            systemDefinition = loadedClass;
        }
        if (systemDefinition == null && nonSystemDefinition) {
            throw new IllegalStateException(
                    "runtime infrastructure class was not defined by the system ClassLoader: " + className);
        }
        return systemDefinition;
    }

    void captureLoadedClasses(Class<?>[] loadedClasses) {
        loadedClassCount = loadedClasses.length;
        if (loadedClasses.length > maximumEntries) {
            throw new IllegalStateException("startup loaded-class identity inventory exceeded its bounded capacity");
        }
        for (Class<?> loadedClass : loadedClasses) {
            startupLoadedClassIdentities.add(loadedClass);
            ClassLoader loader = loadedClass.getClassLoader();
            if (loader != null) {
                addLoader(loader);
            }
        }
    }

    boolean captureFabricModOrigins(Class<?>[] loadedClasses) {
        return captureFabricModOrigins(loadedClasses, false);
    }

    private boolean captureFabricModOrigins(Class<?>[] loadedClasses, boolean freezeClassTransformations) {
        Class<?> fabricLoaderType = null;
        for (Class<?> loadedClass : loadedClasses) {
            if (!FABRIC_LOADER_API.equals(loadedClass.getName())) {
                continue;
            }
            if (fabricLoaderType != null && fabricLoaderType != loadedClass) {
                throw new IllegalStateException("multiple FabricLoader API classes have been defined");
            }
            fabricLoaderType = loadedClass;
        }
        return fabricLoaderType != null
                && captureFabricModOrigins(fabricLoaderType, loadedClasses, freezeClassTransformations);
    }

    static Class<?> findFabricLoaderType(Class<?>[] loadedClasses) {
        for (Class<?> loadedClass : loadedClasses) {
            if (FABRIC_LOADER_API.equals(loadedClass.getName())) {
                return loadedClass;
            }
        }
        return null;
    }

    private boolean captureFabricModOrigins(
            Class<?> fabricLoaderType, Class<?>[] loadedClasses, boolean freezeClassTransformations) {
        fabricLoaderApiClass = fabricLoaderType;
        try {
            // The exact Fabric Loader artifact is already identified by the loaded API
            // class and its CodeSource. Snapshot it before consulting launcher state so
            // early ModDiscoverer workers can be authenticated while getLauncher() is
            // still null and the complete Mod list is not available yet.
            recordFabricLoaderInfrastructure(fabricLoaderType);
            if (!captureFabricLauncherClassPath(fabricLoaderType.getClassLoader())) {
                modOriginsCaptured = false;
                return false;
            }
            Object fabricLoader = invokeMethodHandle(publicMethodHandle(fabricLoaderType, "getInstance"));
            if (freezeClassTransformations) {
                freezeFabricClassTweaker(fabricLoader);
            }
            Object mods = invokeMethodHandle(publicMethodHandle(fabricLoaderType, "getAllMods"), fabricLoader);
            if (!(mods instanceof Iterable<?> modContainers)) {
                throw new IllegalStateException("Fabric Loader returned a non-iterable ModContainer collection");
            }
            List<Object> modContainerList = new ArrayList<>();
            for (Object modContainer : modContainers) {
                modContainerList.add(modContainer);
            }
            Class<?> modContainerType = Class.forName(
                    "net.fabricmc.loader.api.ModContainer",
                    false,
                    fabricLoaderType.getClassLoader());
            Class<?> modOriginType = Class.forName(
                    "net.fabricmc.loader.api.metadata.ModOrigin",
                    false,
                    fabricLoaderType.getClassLoader());
            Class<?> modMetadataType = Class.forName(
                    "net.fabricmc.loader.api.metadata.ModMetadata",
                    false,
                    fabricLoaderType.getClassLoader());
            MethodHandle rootPaths = publicMethodHandle(modContainerType, "getRootPaths");
            MethodHandle getOrigin = publicMethodHandle(modContainerType, "getOrigin");
            MethodHandle originPaths = publicMethodHandle(modOriginType, "getPaths");
            MethodHandle originKind = publicMethodHandle(modOriginType, "getKind");
            MethodHandle originParentModId = publicMethodHandle(modOriginType, "getParentModId");
            MethodHandle originParentSubLocation = publicMethodHandle(modOriginType, "getParentSubLocation");
            MethodHandle getMetadata = publicMethodHandle(modContainerType, "getMetadata");
            MethodHandle getId = publicMethodHandle(modMetadataType, "getId");
            Set<String> containerIds = new HashSet<>();
            Map<String, Object> containersById = new HashMap<>();
            for (Object modContainer : modContainerList) {
                Object metadata = invokeMethodHandle(getMetadata, modContainer);
                Object rawId = invokeMethodHandle(getId, metadata);
                if (!(rawId instanceof String modId) || modId.isBlank() || !containerIds.add(modId)) {
                    throw new IllegalStateException("Fabric Loader returned a missing or duplicate Mod ID");
                }
                containersById.put(modId, modContainer);
            }
            boolean foundMod = false;
            boolean complete = true;
            for (Object modContainer : modContainerList) {
                Object metadata = invokeMethodHandle(getMetadata, modContainer);
                Object rawId = invokeMethodHandle(getId, metadata);
                if (!(rawId instanceof String modId) || modId.isBlank()) {
                    throw new IllegalStateException("Fabric Loader returned a Mod with no stable ID");
                }
                boolean minecraftContainer = modId.equals("minecraft");
                Set<Path> containerOrigins = new HashSet<>();
                MethodHandle codeSourcePaths = publicMethodHandle(modContainer.getClass(), "getCodeSourcePaths");
                Object origin = invokeMethodHandle(getOrigin, modContainer);
                Object rawOriginKind = invokeMethodHandle(originKind, origin);
                String kind = rawOriginKind == null ? "" : rawOriginKind.toString();
                boolean modHasOrigin;
                if (kind.equals("PATH")) {
                    modHasOrigin = addModPaths(
                            rootPaths, modContainer, modId, "rootPaths", containerOrigins, !minecraftContainer);
                    modHasOrigin |= addModPaths(
                            codeSourcePaths, modContainer, modId, "codeSourcePaths", containerOrigins,
                            !minecraftContainer);
                    modHasOrigin |= addModPaths(
                            originPaths, origin, modId, "originPaths", containerOrigins, !minecraftContainer);
                } else if (kind.equals("NESTED")) {
                    // A nested ZipFS root's URI names both the outer jar and nested entry.
                    // It is not a standalone filesystem archive origin, so use only the
                    // resolved code-source paths that the launcher will actually load.
                    modHasOrigin = addModPaths(
                            codeSourcePaths, modContainer, modId, "nestedCodeSourcePaths", containerOrigins, true);
                    Object rawParentId = invokeMethodHandle(originParentModId, origin);
                    Object rawParentSubLocation = invokeMethodHandle(originParentSubLocation, origin);
                    if (!(rawParentId instanceof String parentId)
                            || !(rawParentSubLocation instanceof String parentSubLocation)
                            || !containerIds.contains(parentId)
                            || !hasSafeNestedModPath(parentSubLocation)) {
                        throw new IllegalStateException(
                                "Fabric Loader returned an unverifiable nested Mod parent location: " + modId);
                    }
                    Object parentContainer = containersById.get(parentId);
                    if (parentContainer == null || !nestedModExistsInParent(
                                    rootPaths, parentContainer, parentSubLocation)
                            || !nestedModRootHasId(rootPaths, modContainer, modId)) {
                        throw new IllegalStateException(
                                "Fabric Loader nested Mod identity did not match its parent or child metadata: "
                                        + modId);
                    }
                    System.err.printf(
                            "RS_FABRIC_NESTED_MOD_ORIGIN_CAPTURED id=%s parent=%s sublocation=%s source_paths=%d%n",
                            modId,
                            parentId,
                            parentSubLocation,
                            containerOrigins.size());
                    modHasOrigin |= !containerOrigins.isEmpty();
                } else {
                    throw new IllegalStateException("Fabric Loader returned an unsupported ModOrigin kind: " + kind);
                }
                if (minecraftContainer) {
                    for (Path originPath : containerOrigins) {
                        recordMinecraftOrigin(originPath);
                    }
                } else {
                    for (Path originPath : containerOrigins) {
                        recordModIdForOrigin(originPath, modId);
                    }
                }
                foundMod |= modHasOrigin;
                complete &= modHasOrigin;
            }
            recordResolvedFabricModClassPathOrigins(containerIds);
            recordMinecraftInfrastructure(loadedClasses);
            if (foundMod && complete) {
                recordModOriginsForFabricTargetLoader();
                modOrigins = Set.copyOf(modOrigins);
                modOriginsCaptured = true;
            } else {
                modOriginsCaptured = false;
            }
            return modOriginsCaptured;
        } catch (NoClassDefFoundError notReady) {
            return false;
        } catch (IOException error) {
            throw new IllegalStateException("could not authenticate the resolved Fabric Mod classpath", error);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(
                    "could not inventory the startup Fabric Modpack: " + error.getClass().getName()
                            + (error.getMessage() == null ? "" : ": " + error.getMessage()),
                    error);
        }
    }

    private boolean captureFabricLauncherClassPath(ClassLoader fabricApiLoader)
            throws ReflectiveOperationException {
        return captureFabricLauncherClassPath(fabricApiLoader, null);
    }

    private boolean captureFabricLauncherClassPath(ClassLoader fabricApiLoader, Object expectedLauncher)
            throws ReflectiveOperationException {
        Class<?> launcherBaseType = Class.forName(
                "net.fabricmc.loader.impl.launch.FabricLauncherBase", false, fabricApiLoader);
        Object launcher = invokeMethodHandle(publicMethodHandle(launcherBaseType, "getLauncher"));
        if (launcher == null) {
            return false;
        }
        if (expectedLauncher != null && launcher != expectedLauncher) {
            throw new IllegalStateException("early inventory did not receive the active Fabric Launcher instance");
        }
        Class<?> launcherType = Class.forName(
                "net.fabricmc.loader.impl.launch.FabricLauncher", false, fabricApiLoader);
        if (!launcherType.isInstance(launcher)) {
            throw new IllegalStateException("Fabric Loader returned an invalid active launcher");
        }
        MethodHandle getTargetClassLoader = publicMethodHandle(launcherType, "getTargetClassLoader");
        Object rawTargetLoader = invokeMethodHandle(getTargetClassLoader, launcher);
        if (!(rawTargetLoader instanceof ClassLoader targetLoader)) {
            throw new IllegalStateException("Fabric Launcher returned no target ClassLoader");
        }
        MethodHandle getClassByteArray = publicMethodHandle(
                launcherType, "getClassByteArray", String.class, boolean.class);
        fabricTargetLoader = targetLoader;
        fabricClassBytesLookup = new LauncherClassBytesLookup(launcher, getClassByteArray);
        Object rawClassPath = invokeMethodHandle(publicMethodHandle(launcherType, "getClassPath"), launcher);
        if (!(rawClassPath instanceof Collection<?> classPath)) {
            throw new IllegalStateException("Fabric Launcher returned an invalid resolved classpath");
        }
        for (Object source : classPath) {
            if (!(source instanceof Path path)) {
                throw new IllegalStateException("Fabric Launcher returned a non-path classpath entry");
            }
            recordClassPathOrigin(targetLoader, path);
            Path normalized = normalizeCapturedCodePath(path);
            if (normalized == null) {
                throw new IllegalStateException("Fabric Launcher classpath could not be normalized");
            }
            resolvedFabricClassPathOrigins.add(normalized);
        }
        fabricLauncherClassPathCaptured = !classPath.isEmpty();
        return fabricLauncherClassPathCaptured;
    }

    private static MethodHandle publicMethodHandle(Class<?> owner, String name, Class<?>... parameterTypes)
            throws ReflectiveOperationException {
        return MethodHandles.publicLookup().unreflect(owner.getMethod(name, parameterTypes));
    }

    private static Object invokeMethodHandle(MethodHandle method, Object... arguments)
            throws ReflectiveOperationException {
        try {
            return method.invokeWithArguments(arguments);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (ReflectiveOperationException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new ReflectiveOperationException("Fabric public API invocation failed", failure);
        }
    }

    private void freezeFabricClassTweaker(Object fabricLoader) throws ReflectiveOperationException {
        Object classTweaker = invokeMethodHandle(publicMethodHandle(fabricLoader.getClass(), "getClassTweaker"), fabricLoader);
        if (classTweaker == null) {
            throw new IllegalStateException("Fabric Loader returned no ClassTweaker");
        }
        MethodHandle getTargets = publicMethodHandle(classTweaker.getClass(), "getTargets");
        Supplier<Set<String>> currentTargets = new CurrentClassTweakerTargets(classTweaker, getTargets);
        Set<String> frozenTargets = currentTargets.get();
        if (frozenTargets.size() > maximumEntries) {
            throw new IllegalStateException("Fabric ClassTweaker target inventory exceeded its bounded capacity");
        }
        if (frozenTargets.isEmpty()) {
            // Initialize FabricTransformer's static runtime policy before any class admission can query it.
            byte[] transformerWarmup = fabricClassBytesLookup.getClassByteArray(
                    "net.fabricmc.loader.impl.FabricLoaderImpl");
            if (transformerWarmup == null) {
                throw new IllegalStateException("Fabric Launcher could not warm its pre-Mixin class transformer");
            }
        }
        TweakerOutputSnapshot initialOutputs = captureTweakerOutputs(frozenTargets);
        if (!currentTargets.get().equals(frozenTargets)) {
            throw new IllegalStateException("Fabric ClassTweaker targets changed while the startup profile was captured");
        }
        TweakerOutputSnapshot verifiedOutputs = captureTweakerOutputs(frozenTargets);
        if (!currentTargets.get().equals(frozenTargets) || !initialOutputs.equalsDigests(verifiedOutputs)) {
            throw new IllegalStateException("Fabric ClassTweaker outputs changed while the startup profile was captured");
        }
        fabricClassTweakerTargets = currentTargets;
        frozenFabricClassTweakerTargets = frozenTargets;
        frozenTweakerClassDigests = initialOutputs.digests();
    }

    void captureFabricClassTweakerProfileForTesting(
            Supplier<Set<String>> currentTargets, FabricClassBytesLookup classBytesLookup) {
        fabricClassBytesLookup = classBytesLookup;
        Set<String> frozenTargets = currentTargets.get();
        TweakerOutputSnapshot initialOutputs = captureTweakerOutputs(frozenTargets);
        if (!currentTargets.get().equals(frozenTargets)) {
            throw new IllegalStateException("Fabric ClassTweaker targets changed while the startup profile was captured");
        }
        TweakerOutputSnapshot verifiedOutputs = captureTweakerOutputs(frozenTargets);
        if (!currentTargets.get().equals(frozenTargets) || !initialOutputs.equalsDigests(verifiedOutputs)) {
            throw new IllegalStateException("Fabric ClassTweaker outputs changed while the startup profile was captured");
        }
        frozenFabricClassTweakerTargets = frozenTargets;
        frozenTweakerClassDigests = initialOutputs.digests();
        fabricClassTweakerTargets = currentTargets;
    }

    private TweakerOutputSnapshot captureTweakerOutputs(Set<String> targets) {
        Map<String, byte[]> digests = new HashMap<>();
        Set<String> environmentStripped = new HashSet<>();
        for (String target : targets) {
            String binaryClassName = target.replace('/', '.');
            final byte[] transformedBytes;
            try {
                transformedBytes = fabricClassBytesLookup.getClassByteArray(binaryClassName);
            } catch (RuntimeException transformationFailure) {
                if (isEnvironmentStrippedClass(transformationFailure, binaryClassName)) {
                    environmentStripped.add(target);
                    continue;
                }
                throw new IllegalStateException(
                        "Fabric Launcher could not snapshot ClassTweaker target " + target,
                        transformationFailure);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException(
                        "Fabric Launcher could not snapshot ClassTweaker target " + target, failure);
            }
            if (transformedBytes == null) {
                throw new IllegalStateException("Fabric Launcher could not snapshot ClassTweaker target " + target);
            }
            digests.put(target, hash(transformedBytes));
        }
        return new TweakerOutputSnapshot(Map.copyOf(digests), Set.copyOf(environmentStripped));
    }

    private static boolean isEnvironmentStrippedClass(Throwable failure, String binaryClassName) {
        return failure instanceof RuntimeException
                && failure.getMessage() != null
                && failure.getMessage().startsWith("Cannot load class " + binaryClassName + " in environment type ");
    }

    private record TweakerOutputSnapshot(Map<String, byte[]> digests, Set<String> environmentStripped) {
        private boolean equalsDigests(TweakerOutputSnapshot other) {
            if (!digests.keySet().equals(other.digests.keySet())
                    || !environmentStripped.equals(other.environmentStripped)) {
                return false;
            }
            for (String target : digests.keySet()) {
                if (!MessageDigest.isEqual(digests.get(target), other.digests.get(target))) {
                    return false;
                }
            }
            return true;
        }
    }

    private static final class CurrentClassTweakerTargets implements Supplier<Set<String>> {
        private final Object classTweaker;
        private final MethodHandle getTargets;

        private CurrentClassTweakerTargets(Object classTweaker, MethodHandle getTargets) {
            this.classTweaker = classTweaker;
            this.getTargets = getTargets;
        }

        @Override
        public Set<String> get() {
            return readClassTweakerTargets(classTweaker, getTargets);
        }
    }

    private static Set<String> readClassTweakerTargets(Object classTweaker, MethodHandle getTargets) {
        try {
            Object rawTargets = invokeMethodHandle(getTargets, classTweaker);
            if (!(rawTargets instanceof Set<?> targets)) {
                throw new IllegalStateException("Fabric ClassTweaker returned an invalid target set");
            }
            Set<String> normalized = new HashSet<>();
            for (Object rawTarget : targets) {
                if (!(rawTarget instanceof String target) || target.isBlank()) {
                    throw new IllegalStateException("Fabric ClassTweaker returned an invalid target name");
                }
                normalized.add(target.replace('.', '/'));
            }
            return Set.copyOf(normalized);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not snapshot Fabric ClassTweaker targets", error);
        }
    }

    private void recordFabricLoaderInfrastructure(Class<?> fabricLoaderType) {
        if (fabricLoaderApiClass != null && fabricLoaderApiClass != fabricLoaderType) {
            throw new IllegalStateException("multiple FabricLoader API class identities were observed");
        }
        fabricLoaderApiClass = fabricLoaderType;
        Path origin = codeSourcePath(fabricLoaderType.getProtectionDomain());
        if (origin == null) {
            throw new IllegalStateException("Fabric Loader API has no verifiable code source");
        }
        recordClassPathOrigin(fabricLoaderType.getClassLoader(), origin);
        String apiClassEntry = fabricLoaderType.getName().replace('.', '/') + ".class";
        if (!matchesStartupClassEntry(origin, apiClassEntry)) {
            throw new IllegalStateException("Fabric Loader API entry does not match its archived class bytes");
        }
        recordInfrastructureSource(origin, fabricLoaderType.getClassLoader());
    }

    private void recordMinecraftInfrastructure(Class<?>[] loadedClasses) {
        Class<?> minecraftMain = null;
        for (Class<?> loadedClass : loadedClasses) {
            if (loadedClass.getName().equals("net.minecraft.server.Main")) {
                minecraftMain = loadedClass;
                break;
            }
        }
        if (minecraftMain == null) {
            return;
        }
        Path origin = codeSourcePath(minecraftMain.getProtectionDomain());
        if (origin == null || !minecraftOrigins.contains(origin)) {
            return;
        }
        recordClassPathOrigin(minecraftMain.getClassLoader(), origin);
        if (!matchesStartupClassEntry(origin, "net/minecraft/server/Main.class")) {
            throw new IllegalStateException("Minecraft entry does not match its archived class bytes");
        }
        recordInfrastructureSource(origin, minecraftMain.getClassLoader());
    }

    void recordModOriginsForFabricTargetLoader() {
        if (fabricTargetLoader == null) {
            throw new IllegalStateException("verified Fabric Mod origins have no target ClassLoader");
        }
        for (Path origin : modOrigins) {
            recordClassPathOrigin(fabricTargetLoader, origin);
        }
    }

    void recordClassPathOrigin(ClassLoader loader, Path source) {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null) {
            throw new IllegalStateException("Fabric Knot classpath contains an unavailable code source");
        }
        addNormalizedOrigin(normalized);
        addLoader(loader);
        addLoaderOrigin(normalized, loader);
    }

    void recordFabricLauncherClassPathForTesting(ClassLoader loader, Path... sources) {
        fabricTargetLoader = loader;
        for (Path source : sources) {
            recordClassPathOrigin(loader, source);
            resolvedFabricClassPathOrigins.add(normalizeCapturedCodePath(source));
        }
        fabricLauncherClassPathCaptured = true;
    }

    void installFabricTargetLoaderForTesting(ClassLoader loader) {
        fabricTargetLoader = loader;
        fabricLauncherClassPathCaptured = true;
    }

    void installFabricLoaderApiClassForTesting(Class<?> apiClass) {
        if (apiClass == null || apiClass.getClassLoader() == null) {
            throw new IllegalArgumentException("test Fabric Loader API class must have an application ClassLoader");
        }
        Path origin = codeSourcePath(apiClass.getProtectionDomain());
        if (origin == null) {
            throw new IllegalArgumentException("test Fabric Loader API class has no code source");
        }
        recordClassPathOrigin(apiClass.getClassLoader(), origin);
        fabricLoaderApiClass = apiClass;
    }

    private void recordResolvedFabricModClassPathOrigins(Set<String> loadedModIds) throws IOException {
        for (Path origin : resolvedFabricClassPathOrigins) {
            recordResolvedFabricModClassPathOrigin(origin, loadedModIds);
        }
    }

    boolean recordResolvedFabricModClassPathOrigin(Path source, Set<String> loadedModIds) throws IOException {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null || !resolvedFabricClassPathOrigins.contains(normalized)) {
            throw new IllegalStateException("only a captured Fabric Launcher classpath entry can gain Mod identity");
        }
        String modId = fabricModIdAtClasspathOrigin(normalized);
        if (modId == null || !loadedModIds.contains(modId)) {
            return false;
        }
        Set<Path> containerOrigins = new HashSet<>();
        recordModPathOrigin(normalized, containerOrigins, true);
        recordModIdForOrigin(normalized, modId);
        return true;
    }

    private static String fabricModIdAtClasspathOrigin(Path origin) throws IOException {
        if (Files.isDirectory(origin)) {
            return fabricModIdAtRoot(origin);
        }
        if (!Files.isRegularFile(origin)) {
            return null;
        }
        try (JarFile jar = new JarFile(origin.toFile(), false)) {
            JarEntry metadata = jar.getJarEntry("fabric.mod.json");
            if (metadata == null) {
                return null;
            }
            if (metadata.getSize() > 1_048_576L) {
                throw new IOException("Fabric Mod metadata exceeded its bounded size");
            }
            try (InputStream input = jar.getInputStream(metadata)) {
                return parseFabricModId(input);
            }
        }
    }

    private static String fabricModIdAtRoot(Path root) throws IOException {
        Path metadata = root.resolve("fabric.mod.json");
        if (!Files.isRegularFile(metadata)) {
            return null;
        }
        if (Files.size(metadata) > 1_048_576L) {
            throw new IOException("Fabric Mod metadata exceeded its bounded size");
        }
        try (InputStream input = Files.newInputStream(metadata)) {
            return parseFabricModId(input);
        }
    }

    private static String parseFabricModId(InputStream input) throws IOException {
        byte[] jsonBytes = input.readNBytes(1_048_577);
        if (jsonBytes.length > 1_048_576) {
            throw new IOException("Fabric Mod metadata exceeded its bounded size");
        }
        String json;
        try {
            json = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(jsonBytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException invalidUtf8) {
            throw new IOException("Fabric Mod metadata is not valid UTF-8", invalidUtf8);
        }
        return new FabricModMetadataIdReader(json).read();
    }

    private static final class FabricModMetadataIdReader {
        private final String json;
        private int position;

        private FabricModMetadataIdReader(String json) {
            this.json = json;
        }

        private String read() throws IOException {
            skipWhitespace();
            expect('{');
            String id = null;
            boolean foundId = false;
            skipWhitespace();
            while (!take('}')) {
                if (foundId && id == null) {
                    throw new IOException("Fabric Mod metadata has a non-string ID");
                }
                String key = readString();
                skipWhitespace();
                expect(':');
                skipWhitespace();
                if (key.equals("id")) {
                    if (foundId) {
                        throw new IOException("Fabric Mod metadata contains duplicate root IDs");
                    }
                    foundId = true;
                    if (peek() != '"') {
                        throw new IOException("Fabric Mod metadata has a non-string ID");
                    }
                    id = readString();
                } else {
                    skipValue();
                }
                skipWhitespace();
                if (take('}')) {
                    break;
                }
                expect(',');
                skipWhitespace();
            }
            skipWhitespace();
            if (position != json.length()) {
                throw new IOException("Fabric Mod metadata has trailing JSON content");
            }
            return id == null || id.isBlank() ? null : id;
        }

        private void skipValue() throws IOException {
            char current = peek();
            if (current == '"') {
                readString();
                return;
            }
            if (current == '{') {
                position++;
                skipWhitespace();
                if (take('}')) return;
                while (true) {
                    readString();
                    skipWhitespace();
                    expect(':');
                    skipWhitespace();
                    skipValue();
                    skipWhitespace();
                    if (take('}')) return;
                    expect(',');
                    skipWhitespace();
                }
            }
            if (current == '[') {
                position++;
                skipWhitespace();
                if (take(']')) return;
                while (true) {
                    skipValue();
                    skipWhitespace();
                    if (take(']')) return;
                    expect(',');
                    skipWhitespace();
                }
            }
            int start = position;
            while (position < json.length()
                    && json.charAt(position) != ','
                    && json.charAt(position) != ']'
                    && json.charAt(position) != '}'
                    && !Character.isWhitespace(json.charAt(position))) {
                position++;
            }
            String scalar = json.substring(start, position);
            if (!(scalar.equals("true") || scalar.equals("false") || scalar.equals("null")
                    || scalar.matches("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?"))) {
                throw new IOException("Fabric Mod metadata contains an invalid JSON value");
            }
        }

        private String readString() throws IOException {
            expect('"');
            StringBuilder value = new StringBuilder();
            while (position < json.length()) {
                char current = json.charAt(position++);
                if (current == '"') return value.toString();
                if (current < 0x20) {
                    throw new IOException("Fabric Mod metadata contains a control character in a string");
                }
                if (current != '\\') {
                    value.append(current);
                    continue;
                }
                if (position >= json.length()) {
                    throw new IOException("Fabric Mod metadata contains an unfinished string escape");
                }
                char escaped = json.charAt(position++);
                switch (escaped) {
                    case '"', '\\', '/' -> value.append(escaped);
                    case 'b' -> value.append('\b');
                    case 'f' -> value.append('\f');
                    case 'n' -> value.append('\n');
                    case 'r' -> value.append('\r');
                    case 't' -> value.append('\t');
                    case 'u' -> value.append(readUnicodeEscape());
                    default -> throw new IOException("Fabric Mod metadata contains an invalid string escape");
                }
            }
            throw new IOException("Fabric Mod metadata contains an unterminated string");
        }

        private char readUnicodeEscape() throws IOException {
            if (position + 4 > json.length()) {
                throw new IOException("Fabric Mod metadata contains an incomplete Unicode escape");
            }
            int value = 0;
            for (int index = 0; index < 4; ++index) {
                int digit = Character.digit(json.charAt(position++), 16);
                if (digit < 0) {
                    throw new IOException("Fabric Mod metadata contains an invalid Unicode escape");
                }
                value = (value << 4) | digit;
            }
            return (char) value;
        }

        private void skipWhitespace() {
            while (position < json.length() && Character.isWhitespace(json.charAt(position))) {
                position++;
            }
        }

        private boolean take(char value) {
            if (position < json.length() && json.charAt(position) == value) {
                position++;
                return true;
            }
            return false;
        }

        private void expect(char value) throws IOException {
            if (!take(value)) {
                throw new IOException("Fabric Mod metadata JSON structure is invalid");
            }
        }

        private char peek() throws IOException {
            if (position >= json.length()) {
                throw new IOException("Fabric Mod metadata JSON ended unexpectedly");
            }
            return json.charAt(position);
        }
    }

    static boolean hasSafeNestedModPath(String subLocation) {
        if (subLocation == null || subLocation.isBlank() || subLocation.indexOf('\\') >= 0) {
            return false;
        }
        try {
            Path path = Path.of(subLocation);
            Path normalized = path.normalize();
            return !path.isAbsolute()
                    && normalized.getNameCount() > 0
                    && !normalized.getName(0).toString().equals("..")
                    && !normalized.toString().isBlank();
        } catch (RuntimeException malformedPath) {
            return false;
        }
    }

    private static boolean nestedModExistsInParent(
            MethodHandle rootPaths, Object parentContainer, String parentSubLocation)
            throws ReflectiveOperationException {
        Object rawPaths = invokeMethodHandle(rootPaths, parentContainer);
        if (!(rawPaths instanceof Collection<?> paths)) {
            return false;
        }
        int matchingPaths = 0;
        for (Object rawPath : paths) {
            if (!(rawPath instanceof Path parentRoot)) {
                return false;
            }
            Path nestedPath = parentRoot.resolve(parentSubLocation).normalize();
            if (nestedPath.startsWith(parentRoot.normalize()) && Files.isRegularFile(nestedPath)) {
                matchingPaths++;
            }
        }
        return matchingPaths == 1;
    }

    private static boolean nestedModRootHasId(
            MethodHandle rootPaths, Object modContainer, String expectedModId)
            throws ReflectiveOperationException, IOException {
        Object rawPaths = invokeMethodHandle(rootPaths, modContainer);
        if (!(rawPaths instanceof Collection<?> paths)) {
            return false;
        }
        for (Object rawPath : paths) {
            if (rawPath instanceof Path root && expectedModId.equals(fabricModIdAtRoot(root))) {
                return true;
            }
        }
        return false;
    }

    private Path normalizeCapturedCodePath(Path source) {
        if (source == null) {
            return null;
        }
        if (isZipArchiveRoot(source)) {
            return normalizeZipArchiveRoot(source);
        }
        Path input = source.toAbsolutePath().normalize();
        if (normalizedCodePathInputs.containsKey(input)) {
            return normalizedCodePathInputs.get(input);
        }
        Path normalized = normalize(input);
        if (normalized != null) {
            normalizedCodePathInputs.put(input, normalized);
        }
        return normalized;
    }

    private static boolean isZipArchiveRoot(Path source) {
        return "/".equals(source.toString())
                && "jar".equals(source.getFileSystem().provider().getScheme());
    }

    private static Path normalizeZipArchiveRoot(Path source) {
        try {
            String location = source.toUri().getRawSchemeSpecificPart();
            int archiveBoundary = location.indexOf("!/");
            if (archiveBoundary < 0) {
                return null;
            }
            URI rawArchiveUri = URI.create(location.substring(0, archiveBoundary));
            if (!"file".equals(rawArchiveUri.getScheme())) {
                return null;
            }
            URI archiveUri = new URI(
                    rawArchiveUri.getScheme(),
                    rawArchiveUri.getAuthority(),
                    rawArchiveUri.getPath(),
                    null,
                    null);
            return normalize(Path.of(archiveUri));
        } catch (RuntimeException | URISyntaxException malformedZipRoot) {
            return null;
        }
    }

    private boolean addModPaths(
            MethodHandle method,
            Object source,
            String modId,
            String sourceKind,
            Set<Path> containerOrigins,
            boolean recordAsMod)
            throws ReflectiveOperationException {
        Object paths = invokeMethodHandle(method, source);
        if (!(paths instanceof Collection<?> collection)) {
            throw new IllegalStateException("Fabric Loader returned invalid Mod origin paths");
        }
        boolean added = false;
        for (Object path : collection) {
            if (!(path instanceof Path sourcePath)) {
                throw new IllegalStateException("Fabric Loader returned a non-path Mod code origin");
            }
            addModPathOrigin(sourcePath, modId, sourceKind, containerOrigins, recordAsMod);
            added = true;
        }
        return added;
    }

    void addModPathOrigin(
            Path source,
            String modId,
            String sourceKind,
            Set<Path> containerOrigins,
            boolean recordAsMod) {
        addModPathOrigin(source, modId, sourceKind, containerOrigins, recordAsMod, true);
    }

    private void addModPathOrigin(
            Path source,
            String modId,
            String sourceKind,
            Set<Path> containerOrigins,
            boolean recordAsMod,
            boolean includeDevelopmentClasses) {
        Path normalized = normalizeCapturedCodePath(source);
        if (normalized == null) {
            throw new IllegalStateException("Fabric Loader returned an unavailable Mod code origin: mod="
                    + modId + " source=" + sourceKind + " path=" + source
                    + " filesystem=" + source.getFileSystem().provider().getScheme());
        }
        recordModPathOrigin(normalized, containerOrigins, recordAsMod);
        if (!includeDevelopmentClasses || !sourceKind.equals("rootPaths")) {
            return;
        }
        Path developmentClasses = developmentClassesForResourceRoot(normalized);
        if (developmentClasses != null) {
            Path normalizedDevelopmentClasses = normalizeCapturedCodePath(developmentClasses);
            if (normalizedDevelopmentClasses == null) {
                throw new IllegalStateException("Fabric development Mod classes origin is unavailable: mod="
                        + modId + " path=" + developmentClasses);
            }
            recordModPathOrigin(normalizedDevelopmentClasses, containerOrigins, recordAsMod);
        }
    }

    private void recordModPathOrigin(Path origin, Set<Path> containerOrigins, boolean recordAsMod) {
        addNormalizedOrigin(origin);
        containerOrigins.add(origin);
        if (recordAsMod && modOrigins.add(origin) && modOrigins.size() > maximumEntries) {
            throw new IllegalStateException("Mod code-origin inventory exceeded its bounded capacity");
        }
    }

    static Path developmentClassesForResourceRoot(Path resourceRoot) {
        Path sourceSet = resourceRoot.getFileName();
        Path resourcesDirectory = resourceRoot.getParent();
        Path buildDirectory = resourcesDirectory == null ? null : resourcesDirectory.getParent();
        Path resourcesDirectoryName = resourcesDirectory == null ? null : resourcesDirectory.getFileName();
        if (sourceSet == null
                || resourcesDirectory == null
                || resourcesDirectoryName == null
                || !resourcesDirectoryName.toString().equals("resources")
                || buildDirectory == null) {
            return null;
        }
        Path developmentClasses = buildDirectory.resolve("classes").resolve("java").resolve(sourceSet);
        return Files.isDirectory(developmentClasses) ? developmentClasses : null;
    }

    private void addOrigin(Path source) {
        Path normalized = normalize(source);
        addNormalizedOrigin(normalized);
    }

    private void addNormalizedOrigin(Path normalized) {
        if (normalized == null || startupOrigins.contains(normalized)) {
            return;
        }
        if (startupOrigins.size() >= maximumEntries) {
            throw new IllegalStateException("startup code-origin inventory exceeded its bounded capacity");
        }
        Map<String, byte[]> classEntries = snapshotClassEntries(
                normalized, MAXIMUM_CLASS_ENTRY_COUNT - startupClassEntryCount);
        startupClassEntryCount += classEntries.size();
        startupClassEntries.put(normalized, classEntries);
        startupOrigins.add(normalized);
    }

    private boolean matchesStartupClassEntry(Path origin, String entryName) {
        Map<String, byte[]> entries = startupClassEntries.get(origin);
        return entries != null && matchesClassEntry(origin, entries, entryName);
    }

    private boolean matchesStartupClassBytes(Path origin, String entryName, byte[] classfileBuffer) {
        Map<String, byte[]> entries = startupClassEntries.get(origin);
        if (entries == null) {
            return false;
        }
        byte[] expectedHash = entries.get(entryName);
        if (expectedHash == null) {
            return false;
        }
        return MessageDigest.isEqual(expectedHash, hash(classfileBuffer))
                && matchesClassEntry(origin, entries, entryName);
    }

    private boolean matchesFabricClassBytes(
            String internalClassName,
            String entryName,
            Path origin,
            ClassLoader loader,
            byte[] classfileBuffer) {
        if (loader != fabricTargetLoader
                || fabricClassTweakerTargets == null
                || !fabricResourceMatchesOrigin(loader, origin, entryName)
                || !fabricClassTweakerTargetsMatch()) {
            return false;
        }

        byte[] expectedDigest = frozenTweakerClassDigests.get(internalClassName);
        if (expectedDigest == null) {
            if (frozenFabricClassTweakerTargets.contains(internalClassName)) {
                return false;
            }
            try {
                byte[] expectedBytes = fabricClassBytesLookup.getClassByteArray(
                        internalClassName.replace('/', '.'));
                if (expectedBytes == null || !fabricClassTweakerTargetsMatch()) {
                    return false;
                }
                expectedDigest = hash(expectedBytes);
            } catch (Exception unavailable) {
                return false;
            }
        }
        return MessageDigest.isEqual(expectedDigest, hash(classfileBuffer));
    }

    private boolean fabricClassTweakerTargetsMatch() {
        try {
            Set<String> liveTargets = fabricClassTweakerTargets.get();
            return liveTargets != null && liveTargets.equals(frozenFabricClassTweakerTargets);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private boolean fabricResourceMatchesOrigin(ClassLoader loader, Path origin, String entryName) {
        URL resource = loader.getResource(entryName);
        if (resource == null) {
            return false;
        }
        try {
            if (resource.getProtocol().equals("jar")) {
                var connection = resource.openConnection();
                if (!(connection instanceof JarURLConnection jarConnection)) {
                    return false;
                }
                if (!entryName.equals(jarConnection.getEntryName())
                        && !isRuntimeMultiReleaseEntry(jarConnection, entryName)) {
                    return false;
                }
                Path resolvedOrigin = fileUrlPath(jarConnection.getJarFileURL());
                return resolvedOrigin != null
                        && resolvedOrigin.equals(origin)
                        && matchesStartupClassEntry(origin, entryName);
            }
            if (resource.getProtocol().equals("file")) {
                Path resolvedClass = Path.of(resource.toURI()).toRealPath();
                Path normalizedOrigin = origin.toRealPath();
                if (!resolvedClass.startsWith(normalizedOrigin)) {
                    return false;
                }
                String resolvedEntry = normalizedOrigin.relativize(resolvedClass).toString()
                        .replace(resolvedClass.getFileSystem().getSeparator(), "/");
                return entryName.equals(resolvedEntry) && matchesStartupClassEntry(origin, entryName);
            }
        } catch (Exception unavailable) {
            return false;
        }
        return false;
    }

    private static boolean isRuntimeMultiReleaseEntry(JarURLConnection connection, String logicalEntry)
            throws IOException {
        if (!connection.getJarFile().isMultiRelease()) {
            return false;
        }
        String entry = connection.getEntryName();
        String prefix = "META-INF/versions/";
        if (entry == null || !entry.startsWith(prefix)) {
            return false;
        }
        int versionEnd = entry.indexOf('/', prefix.length());
        if (versionEnd < 0 || !entry.substring(versionEnd + 1).equals(logicalEntry)) {
            return false;
        }
        try {
            int version = Integer.parseInt(entry.substring(prefix.length(), versionEnd));
            return version >= 9 && version <= Runtime.version().feature();
        } catch (NumberFormatException invalidVersion) {
            return false;
        }
    }

    private static Path fileUrlPath(URL url) throws Exception {
        String fileUrl = url.toExternalForm();
        while (fileUrl.startsWith("jar:")) {
            fileUrl = fileUrl.substring("jar:".length());
        }
        int archiveBoundary = fileUrl.indexOf("!/");
        if (archiveBoundary >= 0) {
            fileUrl = fileUrl.substring(0, archiveBoundary);
        }
        URL resolvedFileUrl = new URL(fileUrl);
        if (!resolvedFileUrl.getProtocol().equals("file")) {
            return null;
        }
        return Path.of(resolvedFileUrl.toURI()).toRealPath();
    }

    private static boolean matchesClassEntry(
            Path origin, Map<String, byte[]> entries, String entryName) {
        byte[] expectedHash = entries.get(entryName);
        if (expectedHash == null) {
            return false;
        }
        byte[] currentHash = hashClassEntry(origin, entryName);
        return currentHash != null && MessageDigest.isEqual(expectedHash, currentHash);
    }

    private static boolean matchesPostStopClassEntry(
            Path origin, Map<String, String> capturedDigests, String entryName) {
        String expectedDigest = capturedDigests.get(entryName);
        if (expectedDigest == null) {
            return false;
        }
        byte[] currentDigest = hashClassEntry(origin, entryName);
        return currentDigest != null && expectedDigest.equals(HexFormat.of().formatHex(currentDigest));
    }

    private static Map<String, byte[]> snapshotClassEntries(Path origin, int remainingCapacity) {
        Map<String, byte[]> entries = new HashMap<>();
        if (Files.isDirectory(origin)) {
            try (Stream<Path> files = Files.walk(origin)) {
                var iterator = files.iterator();
                while (iterator.hasNext()) {
                    Path file = iterator.next();
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                        continue;
                    }
                    String entry = origin.relativize(file).toString().replace(file.getFileSystem()
                            .getSeparator(), "/");
                    if (entry.endsWith(".class")) {
                        addClassHash(entries, entry, hashFile(file), remainingCapacity);
                    }
                }
            } catch (IOException error) {
                throw new IllegalStateException("could not snapshot startup class directory " + origin, error);
            }
            return Map.copyOf(entries);
        }
        if (!Files.isRegularFile(origin, LinkOption.NOFOLLOW_LINKS)) {
            return Map.of();
        }
        try (JarFile archive = new JarFile(origin.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
            Set<String> logicalClassEntries = new HashSet<>();
            Enumeration<JarEntry> archiveEntries = archive.entries();
            while (archiveEntries.hasMoreElements()) {
                String entry = archiveEntries.nextElement().getName();
                if (!entry.endsWith(".class")) {
                    continue;
                }
                String multiReleasePrefix = "META-INF/versions/";
                if (entry.startsWith(multiReleasePrefix)) {
                    int versionSeparator = entry.indexOf('/', multiReleasePrefix.length());
                    if (versionSeparator >= 0) {
                        String version = entry.substring(multiReleasePrefix.length(), versionSeparator);
                        try {
                            if (Integer.parseInt(version) > Runtime.version().feature()) {
                                continue;
                            }
                        } catch (NumberFormatException malformedVersion) {
                            continue;
                        }
                        entry = entry.substring(versionSeparator + 1);
                    }
                }
                addClassName(logicalClassEntries, entry, remainingCapacity);
            }
            for (String entryName : logicalClassEntries) {
                JarEntry selectedEntry = archive.getJarEntry(entryName);
                if (selectedEntry != null) {
                    try (InputStream input = archive.getInputStream(selectedEntry)) {
                        addClassHash(entries, entryName, hash(input), remainingCapacity);
                    }
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not snapshot startup class archive " + origin, error);
        }
        return Map.copyOf(entries);
    }

    private static byte[] hashClassEntry(Path origin, String entryName) {
        if (Files.isDirectory(origin)) {
            Path classFile = origin.resolve(entryName).normalize();
            if (!classFile.startsWith(origin) || !Files.isRegularFile(classFile, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            try {
                return hashFile(classFile);
            } catch (IOException error) {
                return null;
            }
        }
        try (JarFile archive = new JarFile(origin.toFile(), false, JarFile.OPEN_READ, Runtime.version())) {
            JarEntry entry = archive.getJarEntry(entryName);
            if (entry == null) {
                return null;
            }
            try (InputStream input = archive.getInputStream(entry)) {
                return hash(input);
            }
        } catch (IOException error) {
            return null;
        }
    }

    private static void addClassName(Set<String> entries, String entry, int remainingCapacity) {
        if (!entry.endsWith(".class") || !entries.add(entry)) {
            return;
        }
        if (entries.size() > remainingCapacity) {
            throw new IllegalStateException("startup class-entry inventory exceeded its bounded capacity");
        }
    }

    private static void addClassHash(
            Map<String, byte[]> entries, String entry, byte[] hash, int remainingCapacity) {
        if (!entry.endsWith(".class") || entries.containsKey(entry)) {
            return;
        }
        if (entries.size() >= remainingCapacity) {
            throw new IllegalStateException("startup class-entry inventory exceeded its bounded capacity");
        }
        entries.put(entry, hash);
    }

    private static byte[] hashFile(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            return hash(input);
        }
    }

    private static byte[] hash(InputStream input) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            digest.update(buffer, 0, read);
        }
        return digest.digest();
    }

    private static byte[] hash(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
    }

    @FunctionalInterface
    interface FabricClassBytesLookup {
        byte[] getClassByteArray(String className) throws ReflectiveOperationException;
    }

    private static final class LauncherClassBytesLookup implements FabricClassBytesLookup {
        private final Object launcher;
        private final MethodHandle getClassByteArray;

        private LauncherClassBytesLookup(Object launcher, MethodHandle getClassByteArray) {
            this.launcher = launcher;
            this.getClassByteArray = getClassByteArray;
        }

        @Override
        public byte[] getClassByteArray(String className) throws ReflectiveOperationException {
            Object bytes = invokeMethodHandle(getClassByteArray, launcher, className, true);
            return bytes instanceof byte[] classBytes ? classBytes : null;
        }
    }

    private static Path normalize(Path source) {
        if (source == null || !Files.exists(source)) {
            return null;
        }
        try {
            return source.toRealPath();
        } catch (IOException error) {
            throw new IllegalStateException("could not resolve startup code origin " + source, error);
        }
    }

    private void addLoader(ClassLoader loader) {
        LoaderIdentity identity = new LoaderIdentity(loader);
        if (startupLoaders.contains(identity)) {
            return;
        }
        if (startupLoaders.size() >= maximumEntries) {
            throw new IllegalStateException("startup ClassLoader inventory exceeded its bounded capacity");
        }
        startupLoaders.add(identity);
    }

    private void addLoaderOrigin(Path origin, ClassLoader loader) {
        LoaderOriginIdentity identity = new LoaderOriginIdentity(origin, new LoaderIdentity(loader));
        if (startupLoaderOrigins.contains(identity)) {
            return;
        }
        if (startupLoaderOrigins.size() >= maximumEntries) {
            throw new IllegalStateException("startup ClassLoader-origin inventory exceeded its bounded capacity");
        }
        startupLoaderOrigins.add(identity);
    }

    private static Path codeSourcePath(ProtectionDomain protectionDomain) {
        if (protectionDomain == null) {
            return null;
        }
        CodeSource codeSource = protectionDomain.getCodeSource();
        if (codeSource == null) {
            return null;
        }
        URL location = codeSource.getLocation();
        if (location == null || !location.getProtocol().equals("file")) {
            return null;
        }
        Map<String, Path> snapshotCache = SNAPSHOT_CODE_SOURCE_PATHS.get();
        String locationKey = location.toExternalForm();
        if (snapshotCache != null && snapshotCache.containsKey(locationKey)) {
            return snapshotCache.get(locationKey);
        }
        Path origin;
        try {
            origin = Path.of(location.toURI()).toRealPath();
        } catch (Exception ignored) {
            origin = null;
        }
        if (snapshotCache != null) {
            snapshotCache.put(locationKey, origin);
        }
        return origin;
    }

    private record LoaderIdentity(ClassLoader loader) {
        @Override
        public boolean equals(Object other) {
            return other instanceof LoaderIdentity identity && loader == identity.loader;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(loader);
        }
    }

    private record InfrastructureSource(Path origin, LoaderIdentity loader) {}

    private record LoaderOriginIdentity(Path origin, LoaderIdentity loader) {}

    record PostStopArtifactOrigin(
            Path origin,
            boolean mod,
            Set<String> modIds,
            Map<String, String> classEntryDigests) {}

    private record PostStopMixinOriginProof(String classEntryDigest, Set<String> modIds) {}
}
