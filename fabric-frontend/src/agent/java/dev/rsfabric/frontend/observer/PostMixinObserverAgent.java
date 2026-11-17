package dev.rsfabric.frontend.observer;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EffectivePropertiesEvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.AuthenticatedBindEvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.ServerSetupEvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.SessionPathEvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Version;
import dev.rsfabric.bridge.FullJavaReadinessProviderRuntime;
import java.io.IOException;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.charset.Charset;
import java.nio.file.OpenOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;
import java.lang.StackWalker;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;
import java.net.URL;
import java.nio.ByteBuffer;
import java.security.ProtectionDomain;
import java.net.InetAddress;

/** Captures metadata for class-definition bytes without modifying them. */
public final class PostMixinObserverAgent {
    private static final String OUTPUT_PROPERTY = "rsfabric.observer.output";
    private static final String PREFIXES_PROPERTY = "rsfabric.observer.includePrefixes";
    private static final String PROBE_CLASS_PROPERTY = "rsfabric.observer.probeClass";
    private static final String MARKER_PROPERTY = "rsfabric.observer.marker";
    private static final String MAXIMUM_PROPERTY = "rsfabric.observer.maxClasses";
    private static final String RUNTIME_ORIGIN_CAPTURE_PROPERTY = "rsfabric.observer.runtimeGuard";
    private static final String PHASE8_SOURCE_REQUIREMENT_PROPERTY = "rsfabric.phase8.sourceRequirementProbe";
    private static final String PHASE8_LOCAL_BOOLEAN_REF_INTERNAL_NAME =
            "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalBooleanRefImpl";
    private static final String PHASE8_GENERATED_CLASS_REQUIREMENT_BRIDGE =
            "dev.rsfabric.bridge.Phase8GeneratedClassRequirementBridge";
    private static final String WORLD_AUTHORITY_FD_PROPERTY = "rsfabric.worldAuthority.fd";
    private static final String READINESS_PROTOCOL_PROPERTY = "rsfabric.readiness.protocol";
    private static final String LEVEL_STORAGE_CLASS = "net.minecraft.world.level.storage.LevelStorage";
    private static final String LEVEL_STORAGE_SESSION_CLASS = LEVEL_STORAGE_CLASS + "$Session";
    private static final String LEVEL_STORAGE_LEVEL_SAVE_CLASS = LEVEL_STORAGE_CLASS + "$LevelSave";
    private static final String INTERMEDIARY_LEVEL_STORAGE_CLASS = "net.minecraft.class_32";
    private static final String INTERMEDIARY_LEVEL_STORAGE_SESSION_CLASS =
            "net.minecraft.class_32$class_5143";
    private static final String INTERMEDIARY_LEVEL_STORAGE_LEVEL_SAVE_CLASS =
            "net.minecraft.class_32$class_7411";
    private static final int WORLD_AUTHORITY_LEVEL_STORAGE_VALIDATED = 1;
    private static final int WORLD_AUTHORITY_SESSION_VALIDATED = 2;
    private static final int WORLD_AUTHORITY_LEVEL_SAVE_VALIDATED = 4;
    private static final int WORLD_AUTHORITY_ALL_CLASSES_VALIDATED =
            WORLD_AUTHORITY_LEVEL_STORAGE_VALIDATED
                    | WORLD_AUTHORITY_SESSION_VALIDATED
                    | WORLD_AUTHORITY_LEVEL_SAVE_VALIDATED;
    private static final String SESSION_PATH_NATIVE_VERIFIER = "$rsfabric$verifyConstructedSessionPath$8_3";
    private static final String SESSION_PATH_NATIVE_VERIFIER_DESCRIPTOR =
            "(Ljava/lang/Object;ILjava/lang/Class;Z)V";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String MIXINEXTRAS_RECEIPT_BRIDGE =
            "dev.rsfabric.noop.RuntimeDefinitionSourceReceiptBridge";
    private static final StackWalker RUNTIME_ORIGIN_CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final Function<Stream<StackWalker.StackFrame>, StackWalker.StackFrame>
            FIRST_RUNTIME_ORIGIN_CALLER = new Function<>() {
                @Override
                public StackWalker.StackFrame apply(Stream<StackWalker.StackFrame> frames) {
                    return frames.skip(1).findFirst().orElse(null);
                }
            };
    private static final Function<Stream<StackWalker.StackFrame>, List<StackWalker.StackFrame>>
            MIXINEXTRAS_RUNTIME_ORIGIN_CALLERS = new Function<>() {
                @Override
                public List<StackWalker.StackFrame> apply(Stream<StackWalker.StackFrame> frames) {
                    return frames.skip(1).limit(4).toList();
                }
            };
    private static final Function<Stream<StackWalker.StackFrame>, List<StackWalker.StackFrame>>
            MIXINEXTRAS_BRIDGE_RUNTIME_ORIGIN_CALLERS = new Function<>() {
                @Override
                public List<StackWalker.StackFrame> apply(Stream<StackWalker.StackFrame> frames) {
                    return frames.skip(2).limit(4).toList();
                }
            };
    private static final RuntimeClassOriginSnapshotRegistry RUNTIME_ORIGIN_SNAPSHOTS =
            new RuntimeClassOriginSnapshotRegistry();
    private static final RuntimeDefinitionSourceReceiptRegistry RUNTIME_DEFINITION_SOURCE_RECEIPTS =
            new RuntimeDefinitionSourceReceiptRegistry();
    private static final Map<Object, Object> MOD_CANDIDATES_BY_CONTAINER = new IdentityHashMap<>();
    private static final Map<Object, FabricNestedModLineage.SourceFingerprint> NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE =
            new IdentityHashMap<>();
    private static final Map<Object, FabricNestedModLineage.SourceFingerprint> NESTED_REMAP_INPUTS_BY_CANDIDATE =
            new IdentityHashMap<>();
    private static final FabricNestedModLineage.Budget NESTED_SOURCE_BUDGET =
            new FabricNestedModLineage.Budget();
    private static final FabricNestedModLineage.Budget NESTED_REMAP_INPUT_BUDGET =
            new FabricNestedModLineage.Budget();
    private static final ThreadLocal<Boolean> TRUSTED_GAME_CLASSPATH_EXPANSION = new ThreadLocal<>();
    private static volatile boolean runtimeOriginSnapshotCaptureEnabled;
    private static volatile boolean worldAuthoritySessionPathEnabled;
    private static volatile Version readinessProtocolVersion = Version.LEGACY_V1;
    private static volatile int worldAuthorityDescriptor = -1;
    private static final Object WORLD_AUTHORITY_CLASS_VALIDATION_LOCK = new Object();
    private static ClassLoader worldAuthorityValidatedKnotLoader;
    private static int worldAuthorityValidatedClassMask;
    private static boolean worldAuthorityHookReportStarted;
    private static volatile Instrumentation runtimeOriginCaptureInstrumentation;
    private static volatile Object phase8SourceRequirementCapability;
    private static volatile SessionPathEvidenceProvider sessionPathEvidenceProvider;
    private static volatile AuthenticatedBindEvidenceProvider authenticatedBindEvidenceProvider;
    private static volatile ServerSetupEvidenceProvider serverSetupEvidenceProvider;
    private static volatile Path activeObservationReport;
    private static volatile PostMixinClassFileTransformer activePostMixinTransformer;
    private static final Object OBSERVATION_REPORT_WRITE_LOCK = new Object();
    private static final int MAXIMUM_GAME_TRANSFORMER_SOURCE_BYTES = 16 * 1024 * 1024;

    private PostMixinObserverAgent() {}

    /** Called from the instrumented, pinned Knot.init callsite before Mod entrypoint dispatch. */
    public static void captureRuntimeClassOriginSnapshotFromKnotInit() {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return;
        }
        if (!FabricRuntimeOriginSnapshotTransformer.runtimeOriginCaptureHooksInstalled()) {
            throw new IllegalStateException("Knot classpath and candidate-source hooks were not installed before Mod dispatch");
        }
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(FIRST_RUNTIME_ORIGIN_CALLER);
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.launch.knot.Knot")
                || !caller.getMethodName().equals("init")
                || !caller.getDescriptor().equals("([Ljava/lang/String;)Ljava/lang/ClassLoader;")) {
            throw new IllegalStateException("runtime class-origin capture was not called from Fabric Knot.init");
        }
        RuntimeClassOriginSnapshot snapshot;
        try {
            snapshot = FabricRuntimeOriginSnapshotCapture.capture(
                    caller.getDeclaringClass(), PostMixinObserverAgent::candidateForContainer,
                    PostMixinObserverAgent::nestedSourceFingerprintForCandidate,
                    RUNTIME_ORIGIN_SNAPSHOTS::publish);
        } finally {
            synchronized (MOD_CANDIDATES_BY_CONTAINER) {
                MOD_CANDIDATES_BY_CONTAINER.clear();
                NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.clear();
                NESTED_REMAP_INPUTS_BY_CANDIDATE.clear();
            }
        }
        System.err.println(snapshot.readyMarker());
    }

    /** Called at guarded Fabric Loader classpath mutation entries while the delegate monitor is held. */
    public static void assertRuntimeClassPathMutationAllowedFromKnotClassDelegate(
            Path path, String[] prefixes, int mutation) {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return;
        }
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate")
                || !(caller.getMethodName().equals("addCodeSource")
                        && caller.getDescriptor().equals("(Ljava/nio/file/Path;)V")
                        && mutation == 2 && prefixes == null
                        || caller.getMethodName().equals("setAllowedPrefixes")
                        && caller.getDescriptor().equals("(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                        && mutation == 1
                        || caller.getMethodName().equals("setValidParentClassPath")
                        && caller.getDescriptor().equals("(Ljava/util/Collection;)V"))) {
            throw new IllegalStateException("runtime classpath guard was not called from a trusted KnotClassDelegate mutator");
        }
        if (caller.getMethodName().equals("setValidParentClassPath")) {
            throw new SecurityException("Minecraft provider may not change Knot parent classpath policy after capture");
        }
        RuntimeClassPathExpansionPlan.Mutation expectedMutation = mutation == 1
                ? RuntimeClassPathExpansionPlan.Mutation.ALLOWED_PREFIXES
                : RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE;
        RuntimeClassPathExpansionPlan.Invocation invocation =
                mutation == 1 && isDirectProviderAllowedPrefixesCall()
                        ? RuntimeClassPathExpansionPlan.Invocation.DIRECT_PROVIDER_PREFIX
                        : RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH;
        assertRuntimeClassPathMutationAllowed(
                RUNTIME_ORIGIN_SNAPSHOTS,
                MutationEntry.DELEGATE,
                path,
                prefixes,
                expectedMutation,
                invocation,
                null);
    }

    private static boolean isDirectProviderAllowedPrefixesCall() {
        List<StackWalker.StackFrame> frames = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                stream -> stream.skip(2).limit(4).toList());
        return isTrustedFrame(frames, 0,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate", "setAllowedPrefixes",
                        "(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                && isTrustedFrame(frames, 1,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "setAllowedPrefixes",
                        "(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                && isTrustedFrame(frames, 2,
                        "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", "unlockClassPath",
                        "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V")
                && isTrustedFrame(frames, 3,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "init",
                        "([Ljava/lang/String;)Ljava/lang/ClassLoader;");
    }

    /** Parent delegation is fixed at startup and cannot change after publishing the origin snapshot. */
    public static void assertRuntimeParentClassPathMutationAllowedFromKnotClassDelegate() {
        if (!runtimeOriginSnapshotCaptureEnabled) return;
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate")
                || !caller.getMethodName().equals("setValidParentClassPath")
                || !caller.getDescriptor().equals("(Ljava/util/Collection;)V")) {
            throw new IllegalStateException("parent classpath guard was not called from the pinned Knot delegate");
        }
        assertRuntimeClassPathMutationAllowed(RUNTIME_ORIGIN_SNAPSHOTS, MutationEntry.PARENT_POLICY);
    }

    /** Returns the actual delegate monitor for an atomic Knot.addToClassPath operation. */
    public static Object runtimeClassPathMutationLockFromKnot(Object knot) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.launch.knot.Knot")
                || !caller.getMethodName().equals("addToClassPath")
                || !caller.getDescriptor().equals("(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                || knot == null || knot.getClass() != caller.getDeclaringClass()) {
            throw new IllegalStateException("classpath mutation lock was not requested by the authenticated Knot");
        }
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return knot;
        }
        try {
            Object launcher = activeKnotLauncher(caller.getDeclaringClass());
            if (launcher != knot) {
                throw new IllegalStateException("Knot is not the active Fabric Launcher");
            }
            Object targetLoader = activeKnotTargetClassLoader(caller.getDeclaringClass());
            return activeKnotTargetClassPathDelegate(targetLoader, caller.getDeclaringClass());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not lock the active Knot classpath delegate", error);
        }
    }

    /** Called before Knot.addToClassPath changes either prefixes or code sources. */
    public static void assertRuntimeClassPathMutationAllowedFromKnot(Path path, String[] prefixes) {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return;
        }
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.launch.knot.Knot")
                || !caller.getMethodName().equals("addToClassPath")
                || !caller.getDescriptor().equals("(Ljava/nio/file/Path;[Ljava/lang/String;)V")) {
            throw new IllegalStateException("runtime classpath guard was not called from Knot.addToClassPath");
        }
        assertRuntimeClassPathMutationAllowed(
                RUNTIME_ORIGIN_SNAPSHOTS,
                MutationEntry.KNOT,
                path,
                prefixes,
                RuntimeClassPathExpansionPlan.Mutation.CODE_SOURCE,
                RuntimeClassPathExpansionPlan.Invocation.KNOT_ADD_TO_CLASS_PATH,
                null);
    }

    /** Returns the delegate monitor used by Knot for the nested URLClassLoader mutation sink. */
    public static Object runtimeClassPathMutationLockFromDynamicUrlLoader(Object urlLoader) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassLoader$DynamicURLClassLoader")
                || !caller.getMethodName().equals("addURL")
                || !caller.getDescriptor().equals("(Ljava/net/URL;)V")
                || urlLoader == null
                || urlLoader.getClass() != caller.getDeclaringClass()) {
            throw new IllegalStateException("URL classpath lock was not requested by the authenticated Knot sink");
        }
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return urlLoader;
        }
        try {
            Class<?> targetLoaderType = trustedFabricClass(
                    "net.fabricmc.loader.impl.launch.knot.KnotClassLoader", caller.getDeclaringClass());
            Object targetLoader = activeKnotTargetClassLoader(caller.getDeclaringClass());
            if (targetLoader.getClass() != targetLoaderType || ((ClassLoader) targetLoader).getParent() != urlLoader) {
                throw new IllegalStateException("URL classpath sink is not the active Knot target loader parent");
            }
            return activeKnotTargetClassPathDelegate(targetLoader, caller.getDeclaringClass());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not lock the active Knot URL classpath sink", error);
        }
    }

    /** Called before Knot's public URLClassLoader sink mutates its URL list. */
    public static void assertRuntimeClassPathMutationAllowedFromDynamicUrlLoader(URL url) {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return;
        }
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassLoader$DynamicURLClassLoader")
                || !caller.getMethodName().equals("addURL")
                || !caller.getDescriptor().equals("(Ljava/net/URL;)V")
                || url == null) {
            throw new IllegalStateException("URL classpath guard was not called from the trusted Knot sink");
        }
        assertRuntimeClassPathMutationAllowed(
                RUNTIME_ORIGIN_SNAPSHOTS, MutationEntry.DYNAMIC_URL_LOADER, null, null, null, null, url);
    }

    /** Commits a planned origin only after the pinned URLClassLoader sink returned normally. */
    public static void completeRuntimeClassPathAdditionFromDynamicUrlLoader(URL url) {
        if (!runtimeOriginSnapshotCaptureEnabled || !RUNTIME_ORIGIN_SNAPSHOTS.isPublished()) return;
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassLoader$DynamicURLClassLoader")
                || !caller.getMethodName().equals("addURL")
                || !caller.getDescriptor().equals("(Ljava/net/URL;)V")
                || url == null) {
            throw new SecurityException("runtime classpath completion was not called by the trusted URL sink");
        }
        if (!RUNTIME_ORIGIN_SNAPSHOTS.snapshot().runtimeClassPathExpansionPlan().completeDynamicUrl(url)) {
            throw new SecurityException("Knot URL addition did not complete its authorized provider artifact");
        }
    }

    /** Opens a same-thread, one-callsite window for MinecraftGameProvider's pinned classpath unlock. */
    public static void beginTrustedGameClassPathExpansionFromKnot() {
        requireDirectKnotInitCaller("begin the game classpath expansion window");
        if (!RUNTIME_ORIGIN_SNAPSHOTS.isPublished()) {
            throw new IllegalStateException("game classpath expansion began before the Mod origin snapshot");
        }
        if (Boolean.TRUE.equals(TRUSTED_GAME_CLASSPATH_EXPANSION.get())) {
            throw new IllegalStateException("trusted game classpath expansion is already active");
        }
        RUNTIME_ORIGIN_SNAPSHOTS.snapshot().runtimeClassPathExpansionPlan().open();
        TRUSTED_GAME_CLASSPATH_EXPANSION.set(Boolean.TRUE);
    }

    /** Closes the game classpath window immediately after Fabric's exact provider call returns. */
    public static void endTrustedGameClassPathExpansionFromKnot() {
        requireDirectKnotInitCaller("end the game classpath expansion window");
        if (!Boolean.TRUE.equals(TRUSTED_GAME_CLASSPATH_EXPANSION.get())) {
            throw new IllegalStateException("trusted game classpath expansion is not active");
        }
        try {
            RUNTIME_ORIGIN_SNAPSHOTS.snapshot().runtimeClassPathExpansionPlan().close();
        } finally {
            TRUSTED_GAME_CLASSPATH_EXPANSION.remove();
        }
    }

    /** Closes a failed provider call without replacing its original exception with a completion error. */
    public static void abortTrustedGameClassPathExpansionFromKnot() {
        requireDirectKnotInitCaller("abort the game classpath expansion window");
        if (!Boolean.TRUE.equals(TRUSTED_GAME_CLASSPATH_EXPANSION.get())) {
            throw new IllegalStateException("trusted game classpath expansion is not active");
        }
        try {
            RUNTIME_ORIGIN_SNAPSHOTS.snapshot().runtimeClassPathExpansionPlan().abort();
        } finally {
            TRUSTED_GAME_CLASSPATH_EXPANSION.remove();
        }
    }

    /** Captures the nested Mod payload Fabric stores after parsing its parent archive entry. */
    public static void recordNestedCandidateSourceBytes(Object candidate, ByteBuffer sourceBytes) {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return;
        }
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.discovery.ModCandidateImpl")
                || !caller.getMethodName().equals("setData")
                || !caller.getDescriptor().equals("(Ljava/nio/ByteBuffer;)V")) {
            throw new IllegalStateException("nested Mod source capture was not called from trusted candidate discovery");
        }
        try {
            Class<?> candidateType = trustedFabricClass(
                    "net.fabricmc.loader.impl.discovery.ModCandidateImpl", caller.getDeclaringClass());
            if (candidate == null || candidate.getClass() != candidateType || sourceBytes == null) {
                throw new IllegalStateException("nested Mod source capture has an unexpected candidate identity");
            }
            synchronized (MOD_CANDIDATES_BY_CONTAINER) {
                FabricNestedModLineage.SourceFingerprint fingerprint =
                        FabricRuntimeOriginSnapshotCapture.captureNestedCandidateSourceFingerprintFromBytes(
                                candidate, candidateType, sourceBytes, NESTED_SOURCE_BUDGET);
                if (fingerprint != null) {
                    FabricNestedModLineage.SourceFingerprint existing =
                            NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.get(candidate);
                    if (existing != null) {
                        if (existing.size() != fingerprint.size() || existing.crc32() != fingerprint.crc32()
                                || !Arrays.equals(existing.sha256(), fingerprint.sha256())) {
                            throw new IllegalStateException(
                                    "Fabric returned different source bytes for one nested Mod candidate");
                        }
                    } else {
                        if (NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.size() >= 4096) {
                            throw new IllegalStateException(
                                    "nested Mod candidate source inventory exceeded its bounded capacity");
                        }
                        NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.put(candidate, fingerprint);
                    }
                }
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not fingerprint the bytes consumed for a nested Mod candidate", error);
        }
    }

    /** Verifies the exact file Fabric materialized for TinyRemapper from a nested candidate. */
    public static void verifyNestedCandidateMaterialization(
            Object candidate, Path materializedInput, boolean temporary) {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            return;
        }
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.discovery.ModCandidateImpl")
                || !caller.getMethodName().equals("copyToDir")
                || !caller.getDescriptor().equals(
                        "(Ljava/nio/file/Path;Z)Ljava/nio/file/Path;")) {
            throw new IllegalStateException("nested Mod materialization was not returned by trusted Fabric Loader");
        }
        if (RUNTIME_ORIGIN_SNAPSHOTS.isPublished()) {
            return;
        }
        boolean cleanupOnFailure = temporary;
        try {
            Class<?> candidateType = trustedFabricClass(
                    "net.fabricmc.loader.impl.discovery.ModCandidateImpl", caller.getDeclaringClass());
            if (candidate == null || candidate.getClass() != candidateType || materializedInput == null) {
                throw new IllegalStateException("nested Mod materialization has an unexpected candidate identity");
            }
            synchronized (MOD_CANDIDATES_BY_CONTAINER) {
                Object originPaths = candidateType.getMethod("getOriginPaths").invoke(candidate);
                if (originPaths != null) {
                    return;
                }
                // A false-mode output is a persistent Loader cache artifact. Remove it on
                // a rejected pre-snapshot verification too, so the next startup can recopy it.
                cleanupOnFailure = true;
                FabricNestedModLineage.SourceFingerprint source =
                        NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.get(candidate);
                if (source == null) {
                    throw new IllegalStateException(
                            "nested Mod was materialized without authenticated source bytes");
                }
                String modId = String.valueOf(candidateType.getMethod("getId").invoke(candidate));
                FabricNestedModLineage.SourceFingerprint materialized =
                        FabricNestedModLineage.verifyCandidateMaterialization(
                                materializedInput, source, NESTED_REMAP_INPUT_BUDGET, modId, cleanupOnFailure);
                FabricNestedModLineage.SourceFingerprint previous =
                        NESTED_REMAP_INPUTS_BY_CANDIDATE.get(candidate);
                if (previous != null && (previous.size() != materialized.size()
                        || previous.crc32() != materialized.crc32()
                        || !Arrays.equals(previous.sha256(), materialized.sha256()))) {
                    throw new IllegalStateException(
                            "Fabric materialized different inputs for one nested Mod candidate");
                }
                NESTED_REMAP_INPUTS_BY_CANDIDATE.put(candidate, materialized);
            }
        } catch (ReflectiveOperationException | RuntimeException | Error error) {
            FabricNestedModLineage.deleteMaterializationAfterFailure(materializedInput, cleanupOnFailure, error);
            if (error instanceof ReflectiveOperationException reflectionError) {
                throw new IllegalStateException(
                        "could not verify the authenticated nested Mod remap input", reflectionError);
            }
            if (error instanceof RuntimeException runtimeError) throw runtimeError;
            throw (Error) error;
        }
    }

    /** Called by FabricLoaderImpl.addMod after a ModContainerImpl has constructed successfully. */
    public static void recordModContainerCandidate(Object container, Object candidate) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.FabricLoaderImpl")
                || !caller.getMethodName().equals("addMod")
                || !caller.getDescriptor().equals(
                        "(Lnet/fabricmc/loader/impl/discovery/ModCandidateImpl;)V")) {
            throw new IllegalStateException("Mod candidate association was not created by trusted Fabric Loader");
        }
        if (RUNTIME_ORIGIN_SNAPSHOTS.isPublished()) {
            throw new IllegalStateException("Fabric attempted to add a Mod candidate after origin inventory freeze");
        }
        try {
            Class<?> containerType = trustedFabricClass(
                    "net.fabricmc.loader.impl.ModContainerImpl", caller.getDeclaringClass());
            Class<?> candidateType = trustedFabricClass(
                    "net.fabricmc.loader.impl.discovery.ModCandidateImpl", caller.getDeclaringClass());
            if (container == null || container.getClass() != containerType
                    || candidate == null || candidate.getClass() != candidateType) {
                throw new IllegalStateException("Fabric ModContainer association has unexpected object identities");
            }
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("pinned Fabric ModCandidateImpl type is unavailable", error);
        }
        synchronized (MOD_CANDIDATES_BY_CONTAINER) {
            if (MOD_CANDIDATES_BY_CONTAINER.size() >= 4096
                    || MOD_CANDIDATES_BY_CONTAINER.containsKey(container)
                    || MOD_CANDIDATES_BY_CONTAINER.containsValue(candidate)) {
                throw new IllegalStateException("Fabric ModContainer candidate association is duplicate or over capacity");
            }
            try {
                Object originPaths = candidate.getClass().getMethod("getOriginPaths").invoke(candidate);
                if (originPaths == null && (!NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.containsKey(candidate)
                        || !NESTED_REMAP_INPUTS_BY_CANDIDATE.containsKey(candidate))) {
                    throw new IllegalStateException(
                            "nested Mod candidate reached container construction without a verified remap input");
                }
                if (originPaths != null && (NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.containsKey(candidate)
                        || NESTED_REMAP_INPUTS_BY_CANDIDATE.containsKey(candidate))) {
                    throw new IllegalStateException("plain Mod candidate was recorded as nested");
                }
                MOD_CANDIDATES_BY_CONTAINER.put(container, candidate);
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("could not fingerprint the authenticated nested Mod candidate", error);
            }
        }
    }

    private static Object candidateForContainer(Object container) {
        synchronized (MOD_CANDIDATES_BY_CONTAINER) {
            Object candidate = MOD_CANDIDATES_BY_CONTAINER.get(container);
            if (candidate == null) {
                throw new IllegalStateException("Fabric ModContainer has no authenticated loader candidate");
            }
            return candidate;
        }
    }

    private static FabricNestedModLineage.SourceFingerprint nestedSourceFingerprintForCandidate(Object candidate) {
        synchronized (MOD_CANDIDATES_BY_CONTAINER) {
            return NESTED_SOURCE_FINGERPRINTS_BY_CANDIDATE.get(candidate);
        }
    }

    private static boolean isTrustedFabricClass(StackWalker.StackFrame caller, String className) {
        if (!caller.getClassName().equals(className)) return false;
        try {
            return trustedFabricClass(className, caller.getDeclaringClass()) == caller.getDeclaringClass();
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return false;
        }
    }

    private static Class<?> trustedFabricClass(String className, Class<?> anchor)
            throws ClassNotFoundException {
        ClassLoader trustedLoader = anchor.getClassLoader();
        if (trustedLoader != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("Fabric Loader classes must be defined by the system loader");
        }
        Class<?> type = Class.forName(className, false, trustedLoader);
        if (type.getClassLoader() != trustedLoader || !type.getName().equals(className)
                || !sameCodeSource(type, anchor)) {
            throw new IllegalStateException("Fabric class is not from the authenticated Loader artifact: " + className);
        }
        return type;
    }

    private static boolean sameCodeSource(Class<?> candidate, Class<?> anchor) {
        if (candidate.getProtectionDomain() == null || anchor.getProtectionDomain() == null
                || candidate.getProtectionDomain().getCodeSource() == null
                || anchor.getProtectionDomain().getCodeSource() == null) {
            return false;
        }
        return candidate.getProtectionDomain().getCodeSource().getLocation().equals(
                anchor.getProtectionDomain().getCodeSource().getLocation());
    }

    private static Object activeKnotLauncher(Class<?> anchor) throws ReflectiveOperationException {
        Class<?> launcherBase = trustedFabricClass(
                "net.fabricmc.loader.impl.launch.FabricLauncherBase", anchor);
        Object launcher = launcherBase.getMethod("getLauncher").invoke(null);
        Class<?> knotType = trustedFabricClass("net.fabricmc.loader.impl.launch.knot.Knot", anchor);
        if (launcher == null || launcher.getClass() != knotType) {
            throw new IllegalStateException("the active Fabric Launcher is not the pinned Knot class");
        }
        return launcher;
    }

    private static Object activeKnotTargetClassLoader(Class<?> anchor) throws ReflectiveOperationException {
        Object launcher = activeKnotLauncher(anchor);
        Class<?> launcherApi = trustedFabricClass("net.fabricmc.loader.impl.launch.FabricLauncher", anchor);
        Object target = launcherApi.getMethod("getTargetClassLoader").invoke(launcher);
        if (!(target instanceof ClassLoader)) {
            throw new IllegalStateException("Fabric Launcher has no target ClassLoader");
        }
        return target;
    }

    private static Object activeKnotTargetClassPathDelegate(Object targetLoader, Class<?> anchor)
            throws ReflectiveOperationException {
        Class<?> delegateType = trustedFabricClass(
                "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate", anchor);
        var delegateField = targetLoader.getClass().getDeclaredField("delegate");
        delegateField.setAccessible(true);
        Object delegate = delegateField.get(targetLoader);
        if (delegate == null || delegate.getClass() != delegateType) {
            throw new IllegalStateException("Knot target loader has an unexpected classpath delegate");
        }
        return delegate;
    }

    static void assertRuntimeClassPathMutationAllowed(
            RuntimeClassOriginSnapshotRegistry registry, MutationEntry mutationEntry) {
        assertRuntimeClassPathMutationAllowed(registry, mutationEntry, null, null, null, null, null);
    }

    private static void assertRuntimeClassPathMutationAllowed(
            RuntimeClassOriginSnapshotRegistry registry,
            MutationEntry mutationEntry,
            Path path,
            String[] prefixes,
            RuntimeClassPathExpansionPlan.Mutation operation,
            RuntimeClassPathExpansionPlan.Invocation invocation,
            URL url) {
        if (registry.isPublished()) {
            if (!trustedGameClassPathExpansionAllowed(mutationEntry)) {
                String marker = "RS_FABRIC_RUNTIME_CLASS_PATH_ADDITION_DENIED reason=origin_snapshot_sealed";
                System.err.println(marker);
                throw new IllegalStateException(marker);
            }
            RuntimeClassPathExpansionPlan expansionPlan = registry.snapshot().runtimeClassPathExpansionPlan();
            switch (mutationEntry) {
                case KNOT -> expansionPlan.requireKnotAddToClassPath(path, prefixes);
                case DELEGATE -> expansionPlan.authorizeDelegateMutation(path, prefixes, operation, invocation);
                case DYNAMIC_URL_LOADER -> {
                    if (!expansionPlan.authorizeDynamicUrl(url)) {
                        throw new SecurityException("Knot URL addition did not match an authorized provider artifact");
                    }
                }
                case PARENT_POLICY -> throw new SecurityException(
                        "Minecraft provider may not change Knot parent classpath policy after origin capture");
            }
        }
    }

    private static boolean trustedGameClassPathExpansionAllowed(MutationEntry mutationEntry) {
        if (!Boolean.TRUE.equals(TRUSTED_GAME_CLASSPATH_EXPANSION.get())) {
            return false;
        }
        List<StackWalker.StackFrame> frames = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                stream -> stream.skip(3).limit(8).toList());
        return switch (mutationEntry) {
            case KNOT -> isTrustedGameUnlockFrames(frames, 0);
            case DELEGATE -> isTrustedDelegateMutationFrames(frames);
            case DYNAMIC_URL_LOADER -> isTrustedDynamicUrlMutationFrames(frames);
            case PARENT_POLICY -> false;
        };
    }

    private static boolean isTrustedGameUnlockFrames(List<StackWalker.StackFrame> frames, int start) {
        return isTrustedFrame(frames, start,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "addToClassPath",
                        "(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                && isTrustedFrame(frames, start + 1,
                        "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", "unlockClassPath",
                        "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V")
                && isTrustedFrame(frames, start + 2,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "init",
                        "([Ljava/lang/String;)Ljava/lang/ClassLoader;");
    }

    private static boolean isTrustedDelegateMutationFrames(List<StackWalker.StackFrame> frames) {
        if (frames.isEmpty()) return false;
        StackWalker.StackFrame mutator = frames.get(0);
        String method = mutator.getMethodName();
        String descriptor = mutator.getDescriptor();
        boolean knownMutator = method.equals("addCodeSource")
                        && descriptor.equals("(Ljava/nio/file/Path;)V")
                || method.equals("setAllowedPrefixes")
                        && descriptor.equals("(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                || method.equals("setValidParentClassPath")
                        && descriptor.equals("(Ljava/util/Collection;)V");
        if (!knownMutator
                || !isTrustedFabricClass(mutator, "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate")) {
            return false;
        }
        if (method.equals("setAllowedPrefixes")) {
            boolean directProviderPrefixSetup = isTrustedFrame(frames, 1,
                            "net.fabricmc.loader.impl.launch.knot.Knot", "setAllowedPrefixes",
                            "(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                    && isTrustedFrame(frames, 2,
                            "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", "unlockClassPath",
                            "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V")
                    && isTrustedFrame(frames, 3,
                            "net.fabricmc.loader.impl.launch.knot.Knot", "init",
                            "([Ljava/lang/String;)Ljava/lang/ClassLoader;");
            return directProviderPrefixSetup || isTrustedWrappedKnotClassPathAddition(frames, 1);
        }
        return isTrustedWrappedKnotClassPathAddition(frames, 1);
    }

    private static boolean isTrustedDynamicUrlMutationFrames(List<StackWalker.StackFrame> frames) {
        return frames.size() >= 7
                && isTrustedFrame(frames, 0,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassLoader$DynamicURLClassLoader",
                        "addURL", "(Ljava/net/URL;)V")
                && isTrustedFrame(frames, 1,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassLoader", "addUrlFwd",
                        "(Ljava/net/URL;)V")
                && isTrustedFrame(frames, 2,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate", "addCodeSource",
                        "(Ljava/nio/file/Path;)V")
                && isTrustedWrappedKnotClassPathAddition(frames, 3);
    }

    private static boolean isTrustedWrappedKnotClassPathAddition(List<StackWalker.StackFrame> frames, int start) {
        return isTrustedFrame(frames, start,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "$rsfabric$addToClassPath",
                        "(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                && isTrustedFrame(frames, start + 1,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "addToClassPath",
                        "(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                && isTrustedFrame(frames, start + 2,
                        "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", "unlockClassPath",
                        "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V")
                && isTrustedFrame(frames, start + 3,
                        "net.fabricmc.loader.impl.launch.knot.Knot", "init",
                        "([Ljava/lang/String;)Ljava/lang/ClassLoader;");
    }

    private static boolean isTrustedFrame(
            List<StackWalker.StackFrame> frames, int index, String className, String methodName, String descriptor) {
        if (index < 0 || index >= frames.size()) return false;
        StackWalker.StackFrame frame = frames.get(index);
        return frame.getMethodName().equals(methodName)
                && frame.getDescriptor().equals(descriptor)
                && isTrustedFabricClass(frame, className);
    }

    private static void requireDirectKnotInitCaller(String operation) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.launch.knot.Knot")
                || !caller.getMethodName().equals("init")
                || !caller.getDescriptor().equals("([Ljava/lang/String;)Ljava/lang/ClassLoader;")) {
            throw new IllegalStateException(operation + " was not called from the pinned Knot.init callsite");
        }
    }

    private static void requireDirectKnotDelegateCaller(
            String methodName, String descriptor, String operation) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller,
                        "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate")
                || !caller.getMethodName().equals(methodName)
                || !caller.getDescriptor().equals(descriptor)) {
            throw new SecurityException(operation + " was not called by the pinned Knot class delegate");
        }
    }

    /** Captures the exact GameTransformer input while preserving the bytes parsed by its ClassReader. */
    public static InputStream captureGameTransformerClassSourceFromPinnedGameTransformer(
            InputStream source, Path origin, String binaryName) throws IOException {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (caller == null
                || !isTrustedFabricClass(caller, "net.fabricmc.loader.impl.game.patch.GameTransformer")
                || !caller.getMethodName().equals("readClassNode")
                || !caller.getDescriptor().equals(FabricRuntimeOriginSnapshotTransformer
                        .GAME_TRANSFORMER_READ_CLASS_DESCRIPTOR)) {
            throw new SecurityException("game class source capture was not called by pinned GameTransformer");
        }
        if (!runtimeOriginSnapshotCaptureEnabled) return source;
        if (source == null || origin == null) {
            throw new IOException("pinned GameTransformer returned an incomplete class source");
        }
        byte[] exactBytes;
        try (InputStream input = source; ByteArrayOutputStream output = new ByteArrayOutputStream(8192)) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count == 0) continue;
                total += count;
                if (total > MAXIMUM_GAME_TRANSFORMER_SOURCE_BYTES) {
                    throw new IOException("pinned GameTransformer source exceeds its capture bound");
                }
                output.write(buffer, 0, count);
            }
            exactBytes = output.toByteArray();
        }
        if (exactBytes.length == 0) {
            throw new IOException("pinned GameTransformer returned an empty class source");
        }
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.captureGameTransformerSource(origin, binaryName, exactBytes);
        return new ByteArrayInputStream(exactBytes);
    }

    /** Opens a one-shot source receipt for the exact target-loader request in Knot.tryLoadClass. */
    public static Object beginRuntimeClassDefinitionSourceFromKnot(
            Object delegate, ClassLoader loader, String binaryName) {
        requireDirectKnotDelegateCaller(
                "tryLoadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", "begin a class-definition receipt");
        if (!runtimeOriginSnapshotCaptureEnabled) return null;
        return RUNTIME_DEFINITION_SOURCE_RECEIPTS.begin(delegate, loader, binaryName);
    }

    /** Captures the exact pre-Mixin bytes sent into Mixin for the active Knot class-load frame. */
    public static void captureRuntimePreMixinClassDefinitionSourceFromKnot(
            Object delegate, String binaryName, byte[] bytes) {
        requireDirectKnotDelegateCaller(
                "getPreMixinClassByteArray", "(Ljava/lang/String;Z)[B", "capture pre-Mixin class bytes");
        if (!runtimeOriginSnapshotCaptureEnabled) return;
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.capturePreMixinBytes(delegate, binaryName, bytes);
    }

    /** Captures the exact resource and bytes returned by Knot's pinned raw class lookup. */
    public static void captureRuntimeRawClassDefinitionSourceFromKnot(
            Object delegate, String resourceName, URL resource, byte[] bytes) {
        requireDirectKnotDelegateCaller(
                "getRawClassByteArray", "(Ljava/lang/String;Z)[B", "capture raw class-definition bytes");
        if (!runtimeOriginSnapshotCaptureEnabled) return;
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.captureRaw(delegate, resourceName, resource, bytes);
    }

    /** Captures the exact bytes returned by Knot after its Fabric and Mixin transforms. */
    public static void captureRuntimePostMixinClassDefinitionSourceFromKnot(
            Object delegate, String binaryName, byte[] bytes) {
        requireDirectKnotDelegateCaller(
                "getPostMixinClassByteArray", "(Ljava/lang/String;Z)[B", "capture post-Mixin class bytes");
        if (!runtimeOriginSnapshotCaptureEnabled) return;
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.captureDefinitionBytes(delegate, binaryName, bytes);
    }

    /** Applies the world-session guard to the exact bytes returned by Knot after Fabric and Mixin. */
    public static byte[] transformWorldAuthorityClassBytesFromKnot(
            Object delegate, ClassLoader knotLoader, String binaryName, byte[] postMixinBytes) {
        requireDirectKnotDelegateCaller(
                "getPostMixinClassByteArray", "(Ljava/lang/String;Z)[B", "guard the post-Mixin world-session class");
        int classValidationBit = worldAuthorityClassValidationBit(binaryName);
        if (!worldAuthoritySessionPathEnabled || classValidationBit == 0) {
            return postMixinBytes;
        }
        if (delegate == null
                || knotLoader == null
                || delegate.getClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !delegate.getClass().getName().equals(
                        "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate")) {
            throw new SecurityException("world-session guard was called from an unexpected Knot identity");
        }
        boolean trustedKnotLoader;
        try {
            trustedKnotLoader = WorldAuthoritySessionTransformer.isTrustedKnotLoader(knotLoader);
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("cannot resolve the trusted Knot class identity", error);
        }
        if (!trustedKnotLoader) {
            throw new SecurityException("world-session guard was called from an unexpected Knot identity");
        }
        NativeReadinessEvidenceSink.setExpectedKnotLoader(knotLoader);
        byte[] guardedBytes;
        if (classValidationBit == WORLD_AUTHORITY_LEVEL_STORAGE_VALIDATED) {
            try {
                guardedBytes = WorldAuthoritySessionTransformer.transformLevelStorage(
                        postMixinBytes, worldAuthorityDescriptor, true);
            } catch (java.lang.instrument.IllegalClassFormatException error) {
                throw new IllegalStateException("post-Mixin Minecraft LevelStorage shape is not pinned", error);
            }
        } else {
            try {
                WorldAuthoritySessionTransformer.verifyPinnedWorldPathClass(
                        binaryName.replace('.', '/'), postMixinBytes);
            } catch (java.lang.instrument.IllegalClassFormatException error) {
                throw new IllegalStateException(
                        "post-Mixin Minecraft world-path code is not pinned: " + binaryName, error);
            }
            guardedBytes = postMixinBytes;
        }
        if (recordValidatedWorldAuthorityClass(knotLoader, classValidationBit)) {
            reportVerifiedSessionHookInstallation();
            System.err.println("RS_FABRIC_WORLD_AUTHORITY_POST_MIXIN_SESSION_HOOK_VERIFIED");
            System.err.printf(
                    "RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=%d loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_identity=verified_knot%n",
                    worldAuthorityDescriptor);
        }
        return guardedBytes;
    }

    private static int worldAuthorityClassValidationBit(String name) {
        if (LEVEL_STORAGE_CLASS.equals(name)
                || "net/minecraft/world/level/storage/LevelStorage".equals(name)) {
            return WORLD_AUTHORITY_LEVEL_STORAGE_VALIDATED;
        }
        if (INTERMEDIARY_LEVEL_STORAGE_CLASS.equals(name)
                || INTERMEDIARY_LEVEL_STORAGE_CLASS.replace('.', '/').equals(name)) {
            return WORLD_AUTHORITY_LEVEL_STORAGE_VALIDATED;
        }
        if (LEVEL_STORAGE_SESSION_CLASS.equals(name)
                || "net/minecraft/world/level/storage/LevelStorage$Session".equals(name)) {
            return WORLD_AUTHORITY_SESSION_VALIDATED;
        }
        if (INTERMEDIARY_LEVEL_STORAGE_SESSION_CLASS.equals(name)
                || INTERMEDIARY_LEVEL_STORAGE_SESSION_CLASS.replace('.', '/').equals(name)) {
            return WORLD_AUTHORITY_SESSION_VALIDATED;
        }
        if (LEVEL_STORAGE_LEVEL_SAVE_CLASS.equals(name)
                || "net/minecraft/world/level/storage/LevelStorage$LevelSave".equals(name)) {
            return WORLD_AUTHORITY_LEVEL_SAVE_VALIDATED;
        }
        if (INTERMEDIARY_LEVEL_STORAGE_LEVEL_SAVE_CLASS.equals(name)
                || INTERMEDIARY_LEVEL_STORAGE_LEVEL_SAVE_CLASS.replace('.', '/').equals(name)) {
            return WORLD_AUTHORITY_LEVEL_SAVE_VALIDATED;
        }
        return 0;
    }

    private static boolean recordValidatedWorldAuthorityClass(ClassLoader knotLoader, int validationBit) {
        synchronized (WORLD_AUTHORITY_CLASS_VALIDATION_LOCK) {
            if (worldAuthorityValidatedKnotLoader == null) {
                worldAuthorityValidatedKnotLoader = knotLoader;
            } else if (worldAuthorityValidatedKnotLoader != knotLoader) {
                throw new SecurityException("world-storage classes changed their verified Knot loader");
            }
            worldAuthorityValidatedClassMask |= validationBit;
            if (worldAuthorityValidatedClassMask != WORLD_AUTHORITY_ALL_CLASSES_VALIDATED
                    || worldAuthorityHookReportStarted) {
                return false;
            }
            worldAuthorityHookReportStarted = true;
            return true;
        }
    }

    private static void requireAllWorldAuthorityClassesValidated(ClassLoader knotLoader) {
        synchronized (WORLD_AUTHORITY_CLASS_VALIDATION_LOCK) {
            if (!worldAuthoritySessionPathEnabled
                    || worldAuthorityValidatedKnotLoader != knotLoader
                    || worldAuthorityValidatedClassMask != WORLD_AUTHORITY_ALL_CLASSES_VALIDATED
                    || !worldAuthorityHookReportStarted) {
                throw new SecurityException("all post-Mixin world-path classes were not validated before Session use");
            }
        }
    }

    static void reportVerifiedSessionHookInstallation() {
        requireEvidenceCallbackCaller(
                "transformWorldAuthorityClassBytesFromKnot",
                "(Ljava/lang/Object;Ljava/lang/ClassLoader;Ljava/lang/String;[B)[B",
                PostMixinObserverAgent.class);
        SessionPathEvidenceProvider provider = sessionPathEvidenceProvider;
        if (!worldAuthoritySessionPathEnabled || provider == null) {
            throw new IllegalStateException("session-path evidence provider is not initialized");
        }
        provider.reportVerifiedHookInstallation();
    }

    static void reportVerifiedSessionPath() {
        requireEvidenceCallbackCaller(
                "verifyConstructedSessionPath",
                "(Ljava/lang/Object;ILjava/lang/Class;Z)V",
                WorldAuthoritySessionTransformer.class);
        SessionPathEvidenceProvider provider = sessionPathEvidenceProvider;
        if (!worldAuthoritySessionPathEnabled || provider == null) {
            throw new IllegalStateException("session-path evidence provider is not initialized");
        }
        provider.reportVerifiedSessionPath();
        System.err.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_PATH_VERIFIED");
    }

    static void verifyAndReportConstructedSessionPath(
            Object session, int descriptor, Class<?> levelStorageClass) {
        if (descriptor != worldAuthorityDescriptor || !worldAuthoritySessionPathEnabled) {
            throw new SecurityException("constructed world Session verification used an unexpected descriptor");
        }
        requireAllWorldAuthorityClassesValidated(levelStorageClass.getClassLoader());
        verifySessionPathCallbackOrigin(levelStorageClass);
        WorldAuthoritySessionTransformer.verifyConstructedSessionPath(
                session, descriptor, levelStorageClass, true);
    }

    private static void requireEvidenceCallbackCaller(
            String methodName, String descriptor, Class<?> expectedCallerClass) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || caller.getDeclaringClass() != expectedCallerClass
                || !caller.getMethodName().equals(methodName)
                || !caller.getDescriptor().equals(descriptor)) {
            throw new SecurityException("readiness evidence callback came from an unexpected Java caller");
        }
    }

    private static void verifySessionPathCallbackOrigin(Class<?> levelStorageClass) {
        List<StackWalker.StackFrame> callers = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.skip(2).limit(2).toList());
        boolean directCreateSession = callers.size() == 1
                && isCreateSessionFrame(callers.get(0), levelStorageClass);
        boolean nativeVerifierFromCreateSession = callers.size() == 2
                && callers.get(0).isNativeMethod()
                && callers.get(0).getDeclaringClass() == levelStorageClass
                && callers.get(0).getMethodName().equals(SESSION_PATH_NATIVE_VERIFIER)
                && callers.get(0).getDescriptor().equals(SESSION_PATH_NATIVE_VERIFIER_DESCRIPTOR)
                && isCreateSessionFrame(callers.get(1), levelStorageClass);
        if (!directCreateSession && !nativeVerifierFromCreateSession) {
            throw new SecurityException("constructed Session evidence did not come from LevelStorage.createSession");
        }
    }

    private static boolean isCreateSessionFrame(StackWalker.StackFrame frame, Class<?> levelStorageClass) {
        if (frame.getDeclaringClass() != levelStorageClass) return false;
        if (LEVEL_STORAGE_CLASS.equals(frame.getClassName())) {
            return "createSession".equals(frame.getMethodName())
                    && CREATE_SESSION_DESCRIPTOR.equals(frame.getDescriptor());
        }
        return INTERMEDIARY_LEVEL_STORAGE_CLASS.equals(frame.getClassName())
                && "method_52236".equals(frame.getMethodName())
                && "(Ljava/lang/String;)Lnet/minecraft/class_32$class_5143;".equals(frame.getDescriptor());
    }

    private static void initializeReadinessProviders() {
        Map<Capability, EvidenceProvider> providers = FullJavaReadinessProviderRuntime
                .loadRegisteredProviders(ClassLoader.getSystemClassLoader());
        EvidenceProvider registeredSessionPath = providers.get(Capability.SESSION_PATH);
        if (!(registeredSessionPath instanceof SessionPathEvidenceProvider sessionPathProvider)) {
            throw new IllegalStateException("the registered session-path provider has no typed evidence callbacks");
        }
        EvidenceProvider registeredEffectiveProperties = providers.get(Capability.EFFECTIVE_PROPERTIES);
        if (!(registeredEffectiveProperties instanceof EffectivePropertiesEvidenceProvider propertiesProvider)) {
            throw new IllegalStateException(
                    "the registered effective-properties provider has no typed evidence callbacks");
        }
        EvidenceProvider registeredAuthenticatedBind = providers.get(Capability.AUTHENTICATED_BIND);
        if (!(registeredAuthenticatedBind instanceof AuthenticatedBindEvidenceProvider bindProvider)) {
            throw new IllegalStateException("the registered authenticated-bind provider has no typed evidence callbacks");
        }
        EvidenceProvider registeredServerSetup = providers.get(Capability.SERVER_SETUP);
        if (!(registeredServerSetup instanceof ServerSetupEvidenceProvider setupProvider)) {
            throw new IllegalStateException("the registered server-setup provider has no typed evidence callbacks");
        }
        if (providers.size() != 4) {
            throw new IllegalStateException(
                    "runtime bindings for every registered FullJava readiness capability must be installed together");
        }
        Version protocol = Version.parse(System.getProperty(
                READINESS_PROTOCOL_PROPERTY, Version.LEGACY_V1.configValue()));
        readinessProtocolVersion = protocol;
        NativeReadinessEvidenceSink.initialize(protocol);
        EvidenceSink sink = new NativeReadinessEvidenceSink(protocol);
        sessionPathProvider.attach(sink);
        propertiesProvider.attach(sink);
        bindProvider.attach(sink);
        setupProvider.attach(sink);
        if (protocol == Version.AUTHENTICATED_V2) {
            dev.rsfabric.bridge.ServerPropertiesEvidence.registerEffectivePropertiesProvider(propertiesProvider);
        }
        sessionPathEvidenceProvider = sessionPathProvider;
        authenticatedBindEvidenceProvider = bindProvider;
        serverSetupEvidenceProvider = setupProvider;
    }

    /** Called only by the injected post-bind point in the pinned setupServer method. */
    public static void reportVerifiedAuthenticatedBind(
            Object server, Object networkIo, InetAddress requestedAddress, int requestedPort) {
        if (readinessProtocolVersion != Version.AUTHENTICATED_V2) {
            throw new IllegalStateException("authenticated-bind evidence is only valid for authenticated-v2");
        }
        List<StackWalker.StackFrame> callers = authenticatedReadinessBridgeCallers(
                "reportVerifiedAuthenticatedBind",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/net/InetAddress;I)V");
        StackWalker.StackFrame caller = callers.size() == 5 ? callers.get(4) : null;
        boolean trustedKnotCaller = false;
        if (caller != null) {
            try {
                trustedKnotCaller = WorldAuthoritySessionTransformer.isTrustedKnotLoader(
                        caller.getDeclaringClass().getClassLoader());
            } catch (ClassNotFoundException ignored) {
                trustedKnotCaller = false;
            }
        }
        if (caller == null
                || !isPinnedDedicatedServerSetup(caller)
                || !trustedKnotCaller
                || server == null
                || server.getClass() != caller.getDeclaringClass()
                || networkIo == null
                || requestedPort < 0
                || requestedPort > 65535) {
            throw new SecurityException("authenticated bind did not come from the pinned Minecraft setupServer call");
        }
        AuthenticatedBindEvidenceProvider provider = authenticatedBindEvidenceProvider;
        if (provider == null) {
            throw new IllegalStateException("authenticated-bind readiness provider is not initialized");
        }
        Object verifiedNetworkIo = serverNetworkIo(server, caller.getDeclaringClass().getClassLoader());
        if (verifiedNetworkIo != networkIo) {
            throw new SecurityException("Minecraft setupServer bound through a different ServerNetworkIo instance");
        }
        Object channel = singleServerChannel(networkIo, caller.getDeclaringClass().getClassLoader());
        provider.reportVerifiedAuthenticatedBind(channel, requestedAddress, requestedPort);
    }

    /** Called only at a return from the exact pinned MinecraftDedicatedServer setup method. */
    public static void reportVerifiedServerSetup(boolean started) {
        if (readinessProtocolVersion != Version.AUTHENTICATED_V2) {
            throw new IllegalStateException("server-setup evidence is only valid for authenticated-v2");
        }
        List<StackWalker.StackFrame> callers = authenticatedReadinessBridgeCallers(
                "reportVerifiedServerSetup", "(Z)V");
        StackWalker.StackFrame caller = callers.size() == 5 ? callers.get(4) : null;
        boolean trustedKnotCaller = false;
        if (caller != null) {
            try {
                trustedKnotCaller = WorldAuthoritySessionTransformer.isTrustedKnotLoader(
                        caller.getDeclaringClass().getClassLoader());
            } catch (ClassNotFoundException ignored) {
                trustedKnotCaller = false;
            }
        }
        if (caller == null
                || !isPinnedDedicatedServerSetup(caller)
                || !trustedKnotCaller) {
            throw new SecurityException("server-setup evidence did not come from the pinned Minecraft setupServer call");
        }
        ServerSetupEvidenceProvider provider = serverSetupEvidenceProvider;
        if (provider == null) {
            throw new IllegalStateException("server-setup readiness provider is not initialized");
        }
        provider.reportVerifiedServerSetup(started);
    }

    private static List<StackWalker.StackFrame> authenticatedReadinessBridgeCallers(
            String bridgeMethod, String bridgeDescriptor) {
        List<StackWalker.StackFrame> callers = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                frames -> frames.limit(5).toList());
        if (callers.size() != 5
                || callers.get(0).getDeclaringClass() != PostMixinObserverAgent.class
                || !"authenticatedReadinessBridgeCallers".equals(callers.get(0).getMethodName())
                || !"(Ljava/lang/String;Ljava/lang/String;)Ljava/util/List;".equals(callers.get(0).getDescriptor())
                || callers.get(1).getDeclaringClass() != PostMixinObserverAgent.class
                || callers.get(1).getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !bridgeMethod.equals(callers.get(1).getMethodName())
                || !bridgeDescriptor.equals(callers.get(1).getDescriptor())
                || !"dev.rsfabric.bridge.AuthenticatedReadinessBridge".equals(callers.get(2).getClassName())
                || !"invokeSystemObserverAgent".equals(callers.get(2).getMethodName())
                || !"(Ljava/lang/String;[Ljava/lang/Class;[Ljava/lang/Object;)V"
                        .equals(callers.get(2).getDescriptor())
                || !"dev.rsfabric.bridge.AuthenticatedReadinessBridge".equals(callers.get(3).getClassName())
                || !bridgeMethod.equals(callers.get(3).getMethodName())
                || !bridgeDescriptor.equals(callers.get(3).getDescriptor())
                || callers.get(2).getDeclaringClass().getClassLoader()
                        != callers.get(3).getDeclaringClass().getClassLoader()
                || !isPinnedDedicatedServerSetup(callers.get(4))) {
            throw new SecurityException("authenticated V2 callback did not pass through its Knot-visible bridge");
        }
        ClassLoader bridgeLoader = callers.get(2).getDeclaringClass().getClassLoader();
        boolean trustedBridgeLoader = bridgeLoader == ClassLoader.getSystemClassLoader();
        if (!trustedBridgeLoader) {
            try {
                trustedBridgeLoader = WorldAuthoritySessionTransformer.isTrustedKnotLoader(bridgeLoader);
            } catch (ClassNotFoundException ignored) {
                trustedBridgeLoader = false;
            }
        }
        if (!trustedBridgeLoader) {
            throw new SecurityException("authenticated V2 callback bridge used an untrusted class loader");
        }
        return callers;
    }

    private static boolean isPinnedDedicatedServerSetup(StackWalker.StackFrame frame) {
        if (frame == null || !"()Z".equals(frame.getDescriptor())) return false;
        return ("net.minecraft.server.dedicated.MinecraftDedicatedServer".equals(frame.getClassName())
                        && "setupServer".equals(frame.getMethodName()))
                || ("net.minecraft.class_3176".equals(frame.getClassName())
                        && "method_3823".equals(frame.getMethodName()));
    }

    /** System-loader callback used by transformed Minecraft property loading. */
    public static InputStream openServerPropertiesEvidenceInputStream(Path path, OpenOption[] options)
            throws IOException {
        return dev.rsfabric.bridge.ServerPropertiesEvidence.openServerPropertiesEvidenceInputStream(path, options);
    }

    /** System-loader callback used by Minecraft's ISO-8859-1 properties fallback. */
    public static BufferedReader openServerPropertiesEvidenceReader(Path path, Charset charset)
            throws IOException {
        return dev.rsfabric.bridge.ServerPropertiesEvidence.openServerPropertiesEvidenceReader(path, charset);
    }

    /** System-loader callback after the pinned ServerPropertiesLoader.store() method. */
    public static void reportServerPropertiesEvidenceV2(Object propertiesLoader) {
        dev.rsfabric.bridge.ServerPropertiesEvidence.reportServerPropertiesEvidenceV2(propertiesLoader);
    }

    /** System-loader callback before Minecraft reads the effective level name. */
    public static void requireServerPropertiesEvidenceBeforeWorldUse() {
        dev.rsfabric.bridge.ServerPropertiesEvidence.requireServerPropertiesEvidenceBeforeWorldUse();
    }

    private static Object serverNetworkIo(Object server, ClassLoader knotLoader) {
        try {
            Class<?> serverType = Class.forName("net.minecraft.server.MinecraftServer", false, knotLoader);
            if (serverType.getClassLoader() != knotLoader) {
                throw new SecurityException("MinecraftServer was not defined by the verified Knot loader");
            }
            String serverMethod = server.getClass().getName().equals("net.minecraft.class_3176")
                    ? "method_3787"
                    : "getNetworkIo";
            Object networkIo = serverType.getMethod(serverMethod).invoke(server);
            String expectedNetworkIoClass = server.getClass().getName().equals("net.minecraft.class_3176")
                    ? "net.minecraft.class_3242"
                    : "net.minecraft.server.ServerNetworkIo";
            if (networkIo == null
                    || networkIo.getClass() != Class.forName(expectedNetworkIoClass, false, knotLoader)) {
                throw new SecurityException("Minecraft returned an unexpected ServerNetworkIo identity");
            }
            return networkIo;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("cannot verify Minecraft's ServerNetworkIo identity", error);
        }
    }

    private static Object singleServerChannel(Object networkIo, ClassLoader knotLoader) {
        try {
            boolean intermediary = "net.minecraft.class_3242".equals(networkIo.getClass().getName());
            String networkIoClass = intermediary
                    ? "net.minecraft.class_3242"
                    : "net.minecraft.server.ServerNetworkIo";
            Class<?> networkIoType = Class.forName(networkIoClass, false, knotLoader);
            if (networkIo.getClass() != networkIoType) {
                throw new SecurityException("server bind receiver is not the pinned ServerNetworkIo class");
            }
            var channelsField = networkIoType.getDeclaredField(intermediary ? "field_14106" : "channels");
            if (!java.util.List.class.isAssignableFrom(channelsField.getType())
                    || !channelsField.trySetAccessible()) {
                throw new SecurityException("pinned ServerNetworkIo channel list is inaccessible or changed type");
            }
            Object value = channelsField.get(networkIo);
            if (!(value instanceof java.util.List<?> channels) || channels.size() != 1) {
                throw new SecurityException("Minecraft ServerNetworkIo must retain exactly one listening channel");
            }
            Object future = channels.get(0);
            Class<?> channelFutureType = Class.forName("io.netty.channel.ChannelFuture", false, knotLoader);
            if (!channelFutureType.isInstance(future)
                    || future.getClass().getClassLoader() != knotLoader) {
                throw new SecurityException("Minecraft retained an unexpected bind-future identity");
            }
            boolean completed = (Boolean) channelFutureType.getMethod("isDone").invoke(future);
            boolean successful = (Boolean) channelFutureType.getMethod("isSuccess").invoke(future);
            Throwable cause = (Throwable) channelFutureType.getMethod("cause").invoke(future);
            if (!completed || !successful || cause != null) {
                throw new SecurityException("Minecraft server bind future did not complete successfully");
            }
            Object channel = channelFutureType.getMethod("channel").invoke(future);
            if (channel == null
                    || !java.util.Set.of(
                                    "io.netty.channel.socket.nio.NioServerSocketChannel",
                                    "io.netty.channel.epoll.EpollServerSocketChannel")
                            .contains(channel.getClass().getName())
                    || channel.getClass().getClassLoader() != knotLoader) {
                throw new SecurityException("Minecraft retained an unexpected server channel implementation");
            }
            return channel;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("cannot inspect Minecraft's bound server channel", error);
        }
    }

    /** Captures a Mixin-generated mapped inner class from the exact pinned Mixin callback. */
    public static void captureMixinGeneratedClassSourceFromPinnedMixinInnerClassInfo(
            String generatedInternalName,
            String sourceInternalName,
            String targetInternalName,
            String mixinInternalName) {
        StackWalker.StackFrame caller = RUNTIME_ORIGIN_CALLER_WALKER.walk(FIRST_RUNTIME_ORIGIN_CALLER);
        RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
        if (caller == null || snapshot == null
                || !caller.getClassName().equals(
                        "org.spongepowered.asm.mixin.transformer.InnerClassGenerator$InnerClassInfo")
                || !caller.getMethodName().equals("accept")
                || !caller.getDescriptor().equals("(Lorg/objectweb/asm/ClassVisitor;)V")
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !FabricRuntimeOriginSnapshotTransformer.mixinGeneratedSourceHookInstalled()) {
            throw new IllegalStateException(
                    "Mixin generated-class source capture was not called from the pinned Mixin hook");
        }
        if (!runtimeOriginSnapshotCaptureEnabled) return;
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.captureMixinGeneratedSource(
                generatedInternalName, sourceInternalName, targetInternalName, mixinInternalName, snapshot);
    }

    /** Opens a one-use source receipt at MixinExtras 0.5.5's exact final-byte definition sink. */
    public static void captureMixinExtrasGeneratedClassFromPinnedGenerator(
            String generatedBinaryName, byte[] exactDefinitionBytes,
            java.lang.invoke.MethodHandles.Lookup lookup) {
        List<StackWalker.StackFrame> frames = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                MIXINEXTRAS_RUNTIME_ORIGIN_CALLERS);
        RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
        if (snapshot == null || frames.size() != 4 || lookup == null
                || !FabricRuntimeOriginSnapshotTransformer.mixinExtrasGeneratedSourceHookInstalled()) {
            throw new SecurityException("MixinExtras generated-class source capture is not armed");
        }
        StackWalker.StackFrame bridgeInvokerFrame = frames.get(0);
        StackWalker.StackFrame bridgeFrame = frames.get(1);
        StackWalker.StackFrame classGeneratorFrame = frames.get(2);
        StackWalker.StackFrame localRefGeneratorFrame = frames.get(3);
        Class<?> bridge = bridgeFrame.getDeclaringClass();
        Class<?> classGenerator = classGeneratorFrame.getDeclaringClass();
        Class<?> localRefGenerator = localRefGeneratorFrame.getDeclaringClass();
        Class<?> lookupHost = lookup.lookupClass();
        if (!bridgeInvokerFrame.getClassName().equals(MIXINEXTRAS_RECEIPT_BRIDGE)
                || !bridgeInvokerFrame.getMethodName().equals("invoke")
                || !bridgeInvokerFrame.getDescriptor().equals(
                        "(Ljava/lang/String;[Ljava/lang/Class;[Ljava/lang/Object;)V")
                || !bridgeFrame.getClassName().equals(MIXINEXTRAS_RECEIPT_BRIDGE)
                || !bridgeFrame.getMethodName().equals("captureMixinExtrasGeneratedClass")
                || !bridgeFrame.getDescriptor().equals(
                        "(Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V")
                || !classGeneratorFrame.getClassName().equals("com.llamalad7.mixinextras.utils.ClassGenUtils")
                || !classGeneratorFrame.getMethodName().equals("defineClass")
                || !classGeneratorFrame.getDescriptor().equals(
                        "(Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/invoke/MethodHandles$Lookup;)V")
                || !localRefGeneratorFrame.getClassName().equals(
                        "com.llamalad7.mixinextras.sugar.impl.ref.LocalRefClassGenerator")
                || !localRefGeneratorFrame.getMethodName().equals("getForType")
                || !localRefGeneratorFrame.getDescriptor().equals("(Lorg/objectweb/asm/Type;)Ljava/lang/String;")
                || !lookupHost.getName().equals(
                        "com.llamalad7.mixinextras.sugar.impl.ref.generated.GeneratedImplDummy")
                || bridge.getClassLoader() != snapshot.targetClassLoader()
                || classGenerator.getClassLoader() != snapshot.targetClassLoader()
                || localRefGenerator.getClassLoader() != snapshot.targetClassLoader()
                || lookupHost.getClassLoader() != snapshot.targetClassLoader()) {
            throw new SecurityException("MixinExtras generated-class source capture used an unexpected call path");
        }
        authenticateMixinExtrasReceiptBridge(bridge, snapshot);
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt classGeneratorReceipt =
                authenticateMixinExtrasGeneratorClass(classGenerator, snapshot);
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt localRefGeneratorReceipt =
                authenticateMixinExtrasGeneratorClass(localRefGenerator, snapshot);
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt lookupHostReceipt =
                authenticateMixinExtrasGeneratorClass(lookupHost, snapshot);
        if (!classGeneratorReceipt.origin().equals(localRefGeneratorReceipt.origin())
                || !classGeneratorReceipt.origin().equals(lookupHostReceipt.origin())
                || !classGeneratorReceipt.origin().equals(
                        snapshot.uniqueClassOrigin(classGenerator.getName().replace('.', '/')))
                || !generatedBinaryName.startsWith(
                        "com.llamalad7.mixinextras.sugar.impl.ref.generated.")
                || !generatedBinaryName.endsWith("RefImpl")) {
            throw new SecurityException("MixinExtras generated-class source does not share its pinned Mod origin");
        }
        if (!runtimeOriginSnapshotCaptureEnabled) {
            throw new SecurityException("MixinExtras generated-class source capture is disabled");
        }
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.captureMixinExtrasGeneratedClass(
                generatedBinaryName.replace('.', '/'), exactDefinitionBytes, snapshot);
    }

    public static void completeMixinExtrasGeneratedClassFromPinnedGenerator() {
        requireDirectMixinExtrasClassGeneratorCaller("complete");
        RuntimeDefinitionSourceReceiptRegistry.MixinExtrasGeneratedClassCompletion completion =
                RUNTIME_DEFINITION_SOURCE_RECEIPTS.completeMixinExtrasGeneratedClass(
                        RuntimeClassDefinitionGate.isArmed());
        if (Boolean.getBoolean(PHASE8_SOURCE_REQUIREMENT_PROPERTY)
                && PHASE8_LOCAL_BOOLEAN_REF_INTERNAL_NAME.equals(completion.internalName())) {
            if (!completion.consumed()) {
                throw new SecurityException("Phase 8 LocalBooleanRef definition completed without consuming its source receipt");
            }
            reportPhase8GeneratedClassRequirement(completion);
        }
    }

    private static Object registerPhase8SourceRequirementCapability() {
        try {
            Class<?> bridge = Class.forName(
                    PHASE8_GENERATED_CLASS_REQUIREMENT_BRIDGE, true, ClassLoader.getSystemClassLoader());
            return bridge.getMethod("registerPhase8SourceRequirementCapability").invoke(null);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not register the Phase 8 source-receipt capability", failure);
        }
    }

    private static void reportPhase8GeneratedClassRequirement(
            RuntimeDefinitionSourceReceiptRegistry.MixinExtrasGeneratedClassCompletion completion) {
        Object capability = phase8SourceRequirementCapability;
        if (capability == null) {
            throw new SecurityException("Phase 8 LocalBooleanRef receipt has no opaque bridge capability");
        }
        try {
            Class<?> bridge = Class.forName(
                    PHASE8_GENERATED_CLASS_REQUIREMENT_BRIDGE, true, ClassLoader.getSystemClassLoader());
            Object sequence = bridge.getMethod(
                            "reportPhase8GeneratedClassRequirement", Object.class, String.class, String.class)
                    .invoke(null, capability, completion.internalName(), completion.definitionSha256());
            if (!(sequence instanceof Long observedSequence) || observedSequence < 41) {
                throw new SecurityException("Phase 8 LocalBooleanRef receipt was not attached to a live Rust dispatch");
            }
            System.err.printf(
                    "RS_FABRIC_PHASE8_RUNTIME_REQUIREMENT_SOURCE class=%s rust_sequence=%d sha256=%s receipt_consumed=true%n",
                    completion.internalName(), observedSequence, completion.definitionSha256());
        } catch (java.lang.reflect.InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            if (cause instanceof Error error) throw error;
            throw new IllegalStateException("Phase 8 source-receipt invalidation callback failed", cause);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not report the Phase 8 generated-class receipt", failure);
        }
    }

    public static void abortMixinExtrasGeneratedClassFromPinnedGenerator() {
        requireDirectMixinExtrasClassGeneratorCaller("abort");
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.abortMixinExtrasGeneratedClass();
    }

    private static void requireDirectMixinExtrasClassGeneratorCaller(String operation) {
        List<StackWalker.StackFrame> frames = RUNTIME_ORIGIN_CALLER_WALKER.walk(
                MIXINEXTRAS_BRIDGE_RUNTIME_ORIGIN_CALLERS);
        RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
        if (snapshot == null || frames.size() != 4
                || !FabricRuntimeOriginSnapshotTransformer.mixinExtrasGeneratedSourceHookInstalled()) {
            throw new SecurityException("MixinExtras generated-class receipt " + operation
                    + " was not called through its pinned Mod bridge");
        }
        StackWalker.StackFrame bridgeInvokerFrame = frames.get(0);
        StackWalker.StackFrame bridgeFrame = frames.get(1);
        StackWalker.StackFrame classGeneratorFrame = frames.get(2);
        StackWalker.StackFrame localRefGeneratorFrame = frames.get(3);
        Class<?> bridge = bridgeFrame.getDeclaringClass();
        if (!bridgeInvokerFrame.getClassName().equals(MIXINEXTRAS_RECEIPT_BRIDGE)
                || !bridgeInvokerFrame.getMethodName().equals("invoke")
                || !bridgeInvokerFrame.getDescriptor().equals(
                        "(Ljava/lang/String;[Ljava/lang/Class;[Ljava/lang/Object;)V")
                || !bridgeFrame.getClassName().equals(MIXINEXTRAS_RECEIPT_BRIDGE)
                || !bridgeFrame.getMethodName().equals(operation.equals("complete")
                        ? "completeMixinExtrasGeneratedClass" : "abortMixinExtrasGeneratedClass")
                || !bridgeFrame.getDescriptor().equals("()V")
                || !classGeneratorFrame.getClassName().equals("com.llamalad7.mixinextras.utils.ClassGenUtils")
                || !classGeneratorFrame.getMethodName().equals("defineClass")
                || !classGeneratorFrame.getDescriptor().equals(
                        "(Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/invoke/MethodHandles$Lookup;)V")
                || !localRefGeneratorFrame.getClassName().equals(
                        "com.llamalad7.mixinextras.sugar.impl.ref.LocalRefClassGenerator")
                || !localRefGeneratorFrame.getMethodName().equals("getForType")
                || bridge.getClassLoader() != snapshot.targetClassLoader()
                || classGeneratorFrame.getDeclaringClass().getClassLoader() != snapshot.targetClassLoader()
                || localRefGeneratorFrame.getDeclaringClass().getClassLoader() != snapshot.targetClassLoader()) {
            throw new SecurityException("MixinExtras generated-class receipt " + operation
                    + " used an unexpected pinned generator call path: "
                    + frames);
        }
        authenticateMixinExtrasReceiptBridge(bridge, snapshot);
    }

    private static void authenticateMixinExtrasReceiptBridge(
            Class<?> bridge, RuntimeClassOriginSnapshot snapshot) {
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt receipt =
                authenticateMixinExtrasGeneratorClass(bridge, snapshot);
        if (!bridge.getName().equals(MIXINEXTRAS_RECEIPT_BRIDGE)
                || bridge.getClassLoader() != snapshot.targetClassLoader()
                || !receipt.modIds().contains("rs_fabric_noop_mod")) {
            throw new SecurityException("MixinExtras receipt bridge has no authenticated no-op Mod origin");
        }
    }

    private static RuntimeDefinitionSourceReceiptRegistry.ClassReceipt authenticateMixinExtrasGeneratorClass(
            Class<?> type, RuntimeClassOriginSnapshot snapshot) {
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt receipt =
                RUNTIME_DEFINITION_SOURCE_RECEIPTS.receiptForClass(type, snapshot);
        String internalName = type.getName().replace('.', '/');
        if (receipt == null || !receipt.internalName().equals(internalName)
                || receipt.origin() == null
                || !receipt.origin().equals(snapshot.uniqueClassOrigin(internalName))
                || !snapshot.modIdsForOrigin(receipt.origin()).equals(receipt.modIds())
                || receipt.modIds().isEmpty()
                || !snapshot.matchesClassDigest(receipt.origin(), internalName, receipt.rawClassDigest())) {
            throw new SecurityException("MixinExtras generator class has no exact snapshot-backed Mod receipt");
        }
        return receipt;
    }

    static boolean isRuntimeTargetClassLoader(ClassLoader loader) {
        RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
        return runtimeOriginSnapshotCaptureEnabled && snapshot != null
                && snapshot.targetClassLoader() == loader;
    }

    /** Closes a successful Knot.tryLoadClass receipt frame after its definition sink returned. */
    public static void finishRuntimeClassDefinitionSourceFromKnot(Object token, Class<?> definedClass) {
        requireDirectKnotDelegateCaller(
                "tryLoadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", "finish a class-definition receipt");
        if (token != null) {
            RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
            RUNTIME_DEFINITION_SOURCE_RECEIPTS.finish(token, definedClass, snapshot);
        }
    }

    /** Discards a failed Knot.tryLoadClass receipt frame while preserving the original loader failure. */
    public static void abortRuntimeClassDefinitionSourceFromKnot(Object token) {
        requireDirectKnotDelegateCaller(
                "tryLoadClass", "(Ljava/lang/String;Z)Ljava/lang/Class;", "abort a class-definition receipt");
        if (token != null) RUNTIME_DEFINITION_SOURCE_RECEIPTS.abort(token);
    }

    enum MutationEntry {
        KNOT,
        DELEGATE,
        DYNAMIC_URL_LOADER,
        PARENT_POLICY
    }

    /** Returns the single startup snapshot, failing if Fabric has not published it yet. */
    public static RuntimeClassOriginSnapshot runtimeClassOriginSnapshot() {
        return RUNTIME_ORIGIN_SNAPSHOTS.snapshot();
    }

    /**
     * Builds the admission authority used by RuntimeClassDefinitionGate. The runtime gate must
     * not arm from source observation unless Fabric's immutable origin snapshot is published.
     */
    static RuntimeDefinitionSourceAdmissionAuthority runtimeDefinitionSourceAdmissionAuthority(
            RuntimeDefinitionPolicy delegate) {
        if (!runtimeOriginSnapshotCaptureEnabled) {
            throw new IllegalStateException("runtime definition admission requires Knot source observation");
        }
        RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
        if (snapshot == null) {
            throw new IllegalStateException("runtime definition admission requires a published class-origin snapshot");
        }
        if (!runtimeMixinGeneratedSourceCaptureAvailable(snapshot)) {
            throw new IllegalStateException("runtime definition admission requires the pinned Mixin source hook");
        }
        if (!runtimeMixinExtrasGeneratedSourceCaptureAvailable(snapshot)) {
            throw new IllegalStateException("runtime definition admission requires the pinned MixinExtras source hook");
        }
        prepareMixinExtrasGeneratorBeforeAdmission(snapshot);
        return new RuntimeDefinitionSourceAdmissionAuthority(
                delegate, RUNTIME_DEFINITION_SOURCE_RECEIPTS, snapshot);
    }

    private static void prepareMixinExtrasGeneratorBeforeAdmission(RuntimeClassOriginSnapshot snapshot) {
        final Class<?> classGenerator;
        try {
            classGenerator = Class.forName(
                    "com.llamalad7.mixinextras.utils.ClassGenUtils", false, snapshot.targetClassLoader());
        } catch (ClassNotFoundException missingPinnedGenerator) {
            throw new IllegalStateException("pinned MixinExtras class generator is absent from the frozen Mod path",
                    missingPinnedGenerator);
        }
        if (classGenerator.getClassLoader() != snapshot.targetClassLoader()
                || !FabricRuntimeOriginSnapshotTransformer.mixinExtrasGeneratedSourceHookInstalled()) {
            throw new IllegalStateException("pinned MixinExtras generator did not load through the capture hook");
        }
        authenticateMixinExtrasGeneratorClass(classGenerator, snapshot);
    }

    private static boolean runtimeMixinGeneratedSourceCaptureAvailable(RuntimeClassOriginSnapshot snapshot) {
        Instrumentation instrumentation = runtimeOriginCaptureInstrumentation;
        if (instrumentation == null) return false;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (loaded.getClassLoader() == ClassLoader.getSystemClassLoader()
                    && loaded.getName().equals(
                            "org.spongepowered.asm.mixin.transformer.InnerClassGenerator$InnerClassInfo")) {
                return FabricRuntimeOriginSnapshotTransformer.mixinGeneratedSourceHookInstalled();
            }
        }
        return true;
    }

    private static boolean runtimeMixinExtrasGeneratedSourceCaptureAvailable(RuntimeClassOriginSnapshot snapshot) {
        Instrumentation instrumentation = runtimeOriginCaptureInstrumentation;
        if (instrumentation == null) return false;
        for (Class<?> loaded : instrumentation.getAllLoadedClasses()) {
            if (loaded.getClassLoader() == snapshot.targetClassLoader()
                    && loaded.getName().equals("com.llamalad7.mixinextras.utils.ClassGenUtils")) {
                return FabricRuntimeOriginSnapshotTransformer.mixinExtrasGeneratedSourceHookInstalled();
            }
        }
        return true;
    }

    static RuntimeDefinitionSourceReceiptRegistry.ClassReceipt runtimeDefinitionSourceReceipt(Class<?> type) {
        return RUNTIME_DEFINITION_SOURCE_RECEIPTS.receiptForClass(type);
    }

    static void captureParentRuntimeClassDefinition(
            ClassLoader loader, String className, ProtectionDomain protectionDomain, byte[] classfileBuffer) {
        if (!runtimeOriginSnapshotCaptureEnabled || className == null) return;
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.captureParentClassDefinition(
                loader,
                className,
                protectionDomain,
                classfileBuffer,
                RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished());
    }

    static void consumeOrVerifyPhase8GeneratedClassDefinitionReceipt(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (!Boolean.getBoolean(PHASE8_SOURCE_REQUIREMENT_PROPERTY)
                || !PHASE8_LOCAL_BOOLEAN_REF_INTERNAL_NAME.equals(className)) {
            return;
        }
        if (classBeingRedefined != null) {
            throw new SecurityException("Phase 8 generated LocalBooleanRef was redefined instead of initially defined");
        }
        RuntimeClassOriginSnapshot snapshot = RUNTIME_ORIGIN_SNAPSHOTS.snapshotIfPublished();
        RUNTIME_DEFINITION_SOURCE_RECEIPTS.consumeOrVerifyMixinExtrasGeneratedClassDefinition(
                loader, className, classfileBuffer, protectionDomain, snapshot);
    }

    public static void premain(String ignoredArguments, Instrumentation instrumentation) {
        M3RustTimeTransformAdmission.resetForNewProcess();
        runtimeOriginSnapshotCaptureEnabled = Boolean.getBoolean(RUNTIME_ORIGIN_CAPTURE_PROPERTY);
        String worldAuthorityFd = System.getProperty(WORLD_AUTHORITY_FD_PROPERTY);
        worldAuthoritySessionPathEnabled = worldAuthorityFd != null;
        if (Boolean.getBoolean(PHASE8_SOURCE_REQUIREMENT_PROPERTY) && !runtimeOriginSnapshotCaptureEnabled) {
            throw new IllegalStateException("Phase 8 source-receipt proof requires runtime-origin capture");
        }
        if (runtimeOriginSnapshotCaptureEnabled) {
            if (Boolean.getBoolean(PHASE8_SOURCE_REQUIREMENT_PROPERTY)) {
                phase8SourceRequirementCapability = registerPhase8SourceRequirementCapability();
            }
            RUNTIME_DEFINITION_SOURCE_RECEIPTS.prepareForDefinitionAdmission();
            runtimeOriginCaptureInstrumentation = instrumentation;
            instrumentation.addTransformer(new RuntimeDefinitionSourceReceiptTransformer(), false);
        }
        if (runtimeOriginSnapshotCaptureEnabled || worldAuthoritySessionPathEnabled) {
            instrumentation.addTransformer(new FabricRuntimeOriginSnapshotTransformer(
                    worldAuthoritySessionPathEnabled && !runtimeOriginSnapshotCaptureEnabled), false);
        }
        String outputSetting = System.getProperty(OUTPUT_PROPERTY);
        if (outputSetting == null || outputSetting.isBlank()) {
            if (worldAuthorityFd != null) {
                throw new IllegalStateException(
                        WORLD_AUTHORITY_FD_PROPERTY + " requires the generated post-Mixin observer configuration");
            }
            System.err.println("RS Fabric class observation disabled: " + OUTPUT_PROPERTY + " is unset");
            return;
        }

        List<String> includePrefixes = parsePrefixes(System.getProperty(
                PREFIXES_PROPERTY,
                "net/minecraft/"));
        String probeClass = System.getProperty(
                PROBE_CLASS_PROPERTY,
                "net/minecraft/server/MinecraftServer");
        String marker = System.getProperty(
                MARKER_PROPERTY,
                "rs-fabric-phase2-post-mixin-v1");
        int maximumClasses = parseMaximumClasses(System.getProperty(MAXIMUM_PROPERTY, "65536"));
        Path output = Path.of(outputSetting).toAbsolutePath().normalize();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                includePrefixes,
                probeClass,
                marker,
                maximumClasses);

        instrumentation.addTransformer(transformer, false);
        activeObservationReport = output;
        activePostMixinTransformer = transformer;
        if (worldAuthorityFd != null) {
            int descriptor;
            try {
                descriptor = Integer.parseInt(worldAuthorityFd);
            } catch (NumberFormatException error) {
                throw new IllegalArgumentException(
                        WORLD_AUTHORITY_FD_PROPERTY + " must be an inherited nonnegative descriptor", error);
            }
            if (descriptor < 3) {
                throw new IllegalArgumentException(
                        WORLD_AUTHORITY_FD_PROPERTY + " must identify an inherited descriptor above stderr");
            }
            worldAuthorityDescriptor = descriptor;
            initializeReadinessProviders();
            instrumentation.addTransformer(new WorldAuthoritySessionTransformer(
                    descriptor,
                    true,
                    readinessProtocolVersion == Version.AUTHENTICATED_V2), false);
            if (readinessProtocolVersion == Version.AUTHENTICATED_V2) {
                instrumentation.addTransformer(new ServerPropertiesEvidenceTransformer(), false);
                System.err.println("RS_FABRIC_EFFECTIVE_PROPERTIES_TRANSFORMER_ACTIVE protocol=authenticated-v2");
            }
        }
        Runtime.getRuntime().addShutdownHook(new Thread(
                () -> {
                    writeReport(output, transformer.reportJson());
                    reportRuntimeDefinitionSourceCaptureMetrics();
                },
                "rs-fabric-post-mixin-report"));
        System.err.printf("RS Fabric class observer active prefixes=%s probe=%s max=%d%n",
                includePrefixes, probeClass, maximumClasses);
    }

    /** Writes the completed embedded M3 fixture snapshot before its Rust-owned process exits. */
    public static void flushM3TickGateObservation() {
        if (!Boolean.getBoolean("rsfabric.m3.tickGate")) {
            throw new IllegalStateException("M3 observation flush is unavailable outside the isolated M3 fixture");
        }
        flushPostMixinObservation();
    }

    /** Flushes the post-Mixin snapshot for an ungated M3 startup after normal server stop. */
    public static void flushM3StartupAuthorityObservation() {
        if (!Boolean.getBoolean("rsfabric.m3.startupAuthority")
                || Boolean.getBoolean("rsfabric.m3.tickGate")) {
            throw new IllegalStateException(
                    "M3 startup observation flush requires the isolated ungated startup-authority fixture");
        }
        flushPostMixinObservation();
    }

    private static void flushPostMixinObservation() {
        Path output = activeObservationReport;
        PostMixinClassFileTransformer transformer = activePostMixinTransformer;
        if (output == null || transformer == null) {
            throw new IllegalStateException("post-Mixin observer did not initialize before the M3 fixture");
        }
        if (!writeReport(output, transformer.reportJson())) {
            throw new IllegalStateException("post-Mixin observer could not publish the current M3 fixture report");
        }
    }

    private static List<String> parsePrefixes(String value) {
        List<String> prefixes = Arrays.stream(value.split("[,;]"))
                .map(String::trim)
                .filter(prefix -> !prefix.isEmpty())
                .toList();
        if (prefixes.isEmpty()) {
            throw new IllegalArgumentException(PREFIXES_PROPERTY + " must contain at least one prefix");
        }
        return prefixes;
    }

    private static int parseMaximumClasses(String value) {
        final int maximum;
        try {
            maximum = Integer.parseInt(value);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(MAXIMUM_PROPERTY + " must be a positive integer", error);
        }
        if (maximum < 1) {
            throw new IllegalArgumentException(MAXIMUM_PROPERTY + " must be a positive integer");
        }
        return maximum;
    }

    private static boolean writeReport(Path output, String reportJson) {
        synchronized (OBSERVATION_REPORT_WRITE_LOCK) {
            Path parent = output.getParent();
            Path temporary = output.resolveSibling(output.getFileName() + ".tmp");
            try {
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(temporary, reportJson, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, output,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!Files.isRegularFile(output)
                        || !Files.readString(output, StandardCharsets.UTF_8).equals(reportJson)) {
                    throw new IOException("published post-Mixin report did not match the current snapshot");
                }
                System.err.printf("RS Fabric class observation written: %s%n", output);
                return true;
            } catch (IOException error) {
                System.err.printf("RS Fabric class observation failed: %s%n", error);
                error.printStackTrace(System.err);
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanupError) {
                    error.addSuppressed(cleanupError);
                }
                return false;
            }
        }
    }

    private static void reportRuntimeDefinitionSourceCaptureMetrics() {
        if (!runtimeOriginSnapshotCaptureEnabled) return;
        RuntimeDefinitionSourceReceiptRegistry.Metrics metrics = RUNTIME_DEFINITION_SOURCE_RECEIPTS.metrics();
        System.err.printf(
                "RS_FABRIC_RUNTIME_CLASS_DEFINITION_SOURCE_OBSERVED raw_sources=%d post_mixin_outputs=%d source_pairs=%d authorization=%s%n",
                metrics.rawSourceCaptureCount(), metrics.postMixinCaptureCount(), metrics.sourcePairCount(),
                RuntimeClassDefinitionGate.isArmed() ? "active" : "inactive");
    }
}
