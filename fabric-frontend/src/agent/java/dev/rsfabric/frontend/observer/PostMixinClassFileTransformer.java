package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.ClassFileTransformer;
import java.lang.invoke.MethodHandles;
import java.lang.StackWalker.StackFrame;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Set;
import java.util.List;
import java.nio.file.Path;
import java.net.URI;
import java.net.URL;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Stream;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class PostMixinClassFileTransformer implements ClassFileTransformer {
    private static final StackWalker CALLER_WALKER = StackWalker.getInstance(Set.of(
            StackWalker.Option.RETAIN_CLASS_REFERENCE,
            StackWalker.Option.SHOW_HIDDEN_FRAMES,
            StackWalker.Option.SHOW_REFLECT_FRAMES));
    private static final Function<Stream<StackFrame>, StackFrame[]> CALLER_FRAMES =
            frames -> frames.toList().toArray(new StackFrame[0]);
    private static final String HIDDEN_CLASS_DEFINER_NAME =
            "java/lang/invoke/MethodHandles$Lookup$ClassDefiner";
    private static final Set<String> PHASE8_BYTE_MUTATION_FIXTURE_CLASSES = Set.of(
            "dev/rsfabric/phase8mutation/Phase8MutationFullTarget",
            "dev/rsfabric/phase8mutation/Phase8MutationSliceTarget",
            "dev/rsfabric/phase8mutation/Phase8MutationBufferTarget",
            "dev/rsfabric/phase8/Phase8MutationClassDefinerTarget");
    private static final String HIDDEN_CLASS_DEFINE_DESCRIPTOR = "(ZLjava/lang/Object;)Ljava/lang/Class;";
    private static final String FABRIC_LIFECYCLE_EVENTS_CLASS_NAME =
            "net/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents";
    private static final String FABRIC_KNOT_CLASS_NAME = "net/fabricmc/loader/impl/launch/knot/Knot";
    private static final String FABRIC_KNOT_SERVER_CLASS_NAME =
            "net/fabricmc/loader/impl/launch/knot/KnotServer";
    private static final String FABRIC_KNOT_INIT_DESCRIPTOR = "([Ljava/lang/String;)Ljava/lang/ClassLoader;";
    private static final String FABRIC_MINECRAFT_GAME_PROVIDER_CLASS_NAME =
            "net/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider";
    private static final String FABRIC_MINECRAFT_GAME_PROVIDER_BINARY_NAME =
            "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider";
    private static final String FABRIC_GAME_PROVIDER_INITIALIZE_DESCRIPTOR =
            "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V";
    private static final String FABRIC_GAME_PROVIDER_LOG_HANDLER_DESCRIPTOR =
            "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V";
    private static final String FABRIC_LOG_INIT_DESCRIPTOR =
            "(Lnet/fabricmc/loader/impl/util/log/LogHandler;)V";
    private static final String FABRIC_KNOT_LAUNCH_DESCRIPTOR =
            "([Ljava/lang/String;Lnet/fabricmc/api/EnvType;)V";
    private static final String FABRIC_KNOT_SERVER_MAIN_DESCRIPTOR = "([Ljava/lang/String;)V";
    private static final String FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_CLASS =
            "dev/rsfabric/frontend/observer/PostMixinObserverAgent";
    private static final String FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_METHOD =
            "prepareRuntimeLog4jLambdaSeed";
    private static final String FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_DESCRIPTOR = "(Ljava/lang/Object;)V";
    private static final String FABRIC_EARLY_LAMBDA_SEED_CLOSE_HOOK_METHOD =
            "closeRuntimeLog4jLambdaSeed";
    private static final String FABRIC_EARLY_LAMBDA_SEED_CLOSE_HOOK_DESCRIPTOR = "()V";
    private static final String FABRIC_KNOT_PRE_LAUNCH_ENTRYPOINT_OWNER =
            "net/fabricmc/loader/impl/FabricLoaderImpl";
    private static final String FABRIC_KNOT_PRE_LAUNCH_ENTRYPOINT_METHOD = "invokeEntrypoints";
    private static final String FABRIC_KNOT_PRE_LAUNCH_ENTRYPOINT_DESCRIPTOR =
            "(Ljava/lang/String;Ljava/lang/Class;Ljava/util/function/Consumer;)V";
    private static final String FABRIC_PRE_LAUNCH_INVENTORY_HOOK_CLASS =
            "dev/rsfabric/frontend/observer/PostMixinObserverAgent";
    private static final String FABRIC_PRE_LAUNCH_INVENTORY_HOOK_METHOD =
            "prepareRuntimeModInventoryBeforeModPreLaunch";
    private static final String FABRIC_PRE_LAUNCH_INVENTORY_HOOK_DESCRIPTOR = "()V";
    private static final String FABRIC_SERVER_STARTED_FANOUT_DESCRIPTOR =
            "([Lnet/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStarted;"
                    + "Lnet/minecraft/server/MinecraftServer;)V";
    private static final String FABRIC_SERVER_STOPPED_FANOUT_DESCRIPTOR =
            "([Lnet/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStopped;"
                    + "Lnet/minecraft/server/MinecraftServer;)V";
    private static final String FABRIC_SERVER_STARTED_LISTENER =
            "net/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStarted";
    private static final String FABRIC_SERVER_STOPPED_LISTENER =
            "net/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStopped";
    private static final String FABRIC_LIFECYCLE_LISTENER_METHOD_DESCRIPTOR =
            "(Lnet/minecraft/server/MinecraftServer;)V";
    private static final String FABRIC_LIFECYCLE_BRIDGE_METHOD = "rsfabric$invokeLifecycleBridge";
    private static final String FABRIC_LIFECYCLE_BRIDGE_METHOD_DESCRIPTOR =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Z)V";
    private static final String PHASE4_NATIVE_EVENT_BRIDGE_CLASS =
            "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String RUNTIME_THREAD_START_GATE_CLASS =
            "dev.rsfabric.frontend.observer.RuntimeThreadStartGate";
    private static final String THREAD_POOL_EXECUTOR_WORKER_CLASS =
            "java.util.concurrent.ThreadPoolExecutor$Worker";
    private static final String PINNED_LOG4J_THREAD_CLASS =
            "org.apache.logging.log4j.core.util.Log4jThread";
    private static final List<ProvisionalStackFrame> PROVISIONAL_LOG4J_ROLLFILE_FRAMES = List.of(
            new ProvisionalStackFrame(
                    "org.apache.logging.log4j.core.appender.rolling.RollingFileManager",
                    "rollover",
                    "(Lorg/apache/logging/log4j/core/appender/rolling/RolloverStrategy;)Z"),
            new ProvisionalStackFrame(
                    "org.apache.logging.log4j.core.appender.rolling.RollingFileManager",
                    "rollover",
                    "()V"),
            new ProvisionalStackFrame(
                    "org.apache.logging.log4j.core.appender.rolling.OnStartupTriggeringPolicy",
                    "initialize",
                    "(Lorg/apache/logging/log4j/core/appender/rolling/RollingFileManager;)V"));
    private static final List<ProvisionalStackFrame> FABRIC_MOD_RESOLUTION_TIMER_FRAMES = List.of(
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.minisat.core.Solver",
                    "isSatisfiable",
                    "(Lnet/fabricmc/loader/impl/lib/sat4j/specs/IVecInt;Z)Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.tools.SolverDecorator",
                    "isSatisfiable",
                    "(Lnet/fabricmc/loader/impl/lib/sat4j/specs/IVecInt;Z)Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.pb.PseudoOptDecorator",
                    "admitABetterSolution",
                    "(Lnet/fabricmc/loader/impl/lib/sat4j/specs/IVecInt;)Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.pb.OptToPBSATAdapter",
                    "isSatisfiable",
                    "(Lnet/fabricmc/loader/impl/lib/sat4j/specs/IVecInt;)Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.tools.AbstractClauseSelectorSolver$1",
                    "isSatisfiable",
                    "()Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.tools.AbstractClauseSelectorSolver",
                    "isSatisfiable",
                    "()Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.tools.xplain.Xplain",
                    "isSatisfiable",
                    "()Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.sat4j.pb.tools.DependencyHelper",
                    "hasASolution",
                    "()Z"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.discovery.ModSolver",
                    "solve",
                    "(Ljava/util/List;Ljava/util/Map;Ljava/util/Map;Ljava/util/List;)"
                            + "Lnet/fabricmc/loader/impl/discovery/ModSolver$Result;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.discovery.ModResolver",
                    "findCompatibleSet",
                    "(Ljava/util/Collection;Lnet/fabricmc/api/EnvType;Ljava/util/Map;)Ljava/util/List;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.discovery.ModResolver",
                    "resolve",
                    "(Ljava/util/Collection;Lnet/fabricmc/api/EnvType;Ljava/util/Map;)Ljava/util/List;"),
            new ProvisionalStackFrame("net.fabricmc.loader.impl.FabricLoaderImpl", "setup", "()V"),
            new ProvisionalStackFrame("net.fabricmc.loader.impl.FabricLoaderImpl", "load", "()V"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.launch.knot.Knot",
                    "init",
                    "([Ljava/lang/String;)Ljava/lang/ClassLoader;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.launch.knot.Knot",
                    "launch",
                    "([Ljava/lang/String;Lnet/fabricmc/api/EnvType;)V"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.launch.knot.KnotServer",
                    "main",
                    "([Ljava/lang/String;)V"));
    private static final List<ProvisionalStackFrame> FABRIC_MOD_REMAPPER_FRAMES = List.of(
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper$1",
                    "visitFile",
                    "(Ljava/nio/file/Path;Ljava/nio/file/attribute/BasicFileAttributes;)"
                            + "Ljava/nio/file/FileVisitResult;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper$1",
                    "visitFile",
                    "(Ljava/lang/Object;Ljava/nio/file/attribute/BasicFileAttributes;)"
                            + "Ljava/nio/file/FileVisitResult;"),
            new ProvisionalStackFrame(
                    "java.nio.file.Files",
                    "walkFileTree",
                    "(Ljava/nio/file/Path;Ljava/util/Set;ILjava/nio/file/FileVisitor;)Ljava/nio/file/Path;"),
            new ProvisionalStackFrame(
                    "java.nio.file.Files",
                    "walkFileTree",
                    "(Ljava/nio/file/Path;Ljava/nio/file/FileVisitor;)Ljava/nio/file/Path;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper",
                    "read",
                    "(Ljava/nio/file/Path;Z[Lnet/fabricmc/loader/impl/lib/tinyremapper/InputTag;"
                            + "Ljava/nio/file/Path;ZLjava/util/List;)Ljava/util/List;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper",
                    "read",
                    "(Ljava/nio/file/Path;Z[Lnet/fabricmc/loader/impl/lib/tinyremapper/InputTag;"
                            + "ZLjava/util/List;)Ljava/util/List;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper",
                    "read",
                    "([Ljava/nio/file/Path;ZLnet/fabricmc/loader/impl/lib/tinyremapper/InputTag;)"
                            + "Ljava/util/concurrent/CompletableFuture;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.lib.tinyremapper.TinyRemapper",
                    "readClassPathAsync",
                    "([Ljava/nio/file/Path;)Ljava/util/concurrent/CompletableFuture;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.discovery.RuntimeModRemapper",
                    "remap",
                    "(Ljava/util/Collection;Ljava/nio/file/Path;Ljava/nio/file/Path;)V"),
            new ProvisionalStackFrame("net.fabricmc.loader.impl.FabricLoaderImpl", "setup", "()V"),
            new ProvisionalStackFrame("net.fabricmc.loader.impl.FabricLoaderImpl", "load", "()V"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.launch.knot.Knot",
                    "init",
                    "([Ljava/lang/String;)Ljava/lang/ClassLoader;"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.launch.knot.Knot",
                    "launch",
                    "([Ljava/lang/String;Lnet/fabricmc/api/EnvType;)V"),
            new ProvisionalStackFrame(
                    "net.fabricmc.loader.impl.launch.knot.KnotServer",
                    "main",
                    "([Ljava/lang/String;)V"));
    // JDK 17 MethodHandleNatives.Constants.HIDDEN_CLASS; the runtime is version-pinned.
    private static final int JDK17_HIDDEN_CLASS_FLAG = 2;
    private final List<String> includePrefixes;
    private final String probeClass;
    private final byte[] probeMarker;
    private final int maximumClasses;
    private final MixinMethodProvenanceIndex mixinMethodOrigins;
    private final boolean runtimeGuardEnabled;
    private final boolean lifecycleFanoutGateEnabled;
    private final ReentrantReadWriteLock runtimeGuardLifecycle = new ReentrantReadWriteLock(true);
    private final BiConsumer<String, String> runtimeViolationSink;
    private final ConcurrentLinkedQueue<ClassObservation> observations = new ConcurrentLinkedQueue<>();
    private final AtomicInteger capturedClassCount = new AtomicInteger();
    private final AtomicLong droppedClassCount = new AtomicLong();
    private final AtomicBoolean runtimeGuardArmed = new AtomicBoolean();
    private final AtomicBoolean runtimeGuardArming = new AtomicBoolean();
    private final AtomicBoolean runtimeGuardTerminal = new AtomicBoolean();
    private final AtomicBoolean runtimeViolationSignalled = new AtomicBoolean();
    private final AtomicReference<Thread> provisionalLauncherThreadStartAdmitted = new AtomicReference<>();
    private final AtomicReference<java.util.concurrent.ForkJoinPool> provisionalFabricLoaderPool =
            new AtomicReference<>();
    private final AtomicBoolean installingThreadStartGate = new AtomicBoolean();
    private final AtomicBoolean installingHiddenClassGate = new AtomicBoolean();
    private final AtomicBoolean threadStartGateInstalled = new AtomicBoolean();
    private final AtomicBoolean hiddenClassGateInstalled = new AtomicBoolean();
    private final AtomicBoolean runtimeGuardDisarmed = new AtomicBoolean();
    private final AtomicBoolean threadOriginIndexReported = new AtomicBoolean();
    private final AtomicBoolean trustedThreadStartReported = new AtomicBoolean();
    private final AtomicBoolean trustedJdkLambdaFormReported = new AtomicBoolean();
    private final AtomicBoolean trustedJdkLambdaMetafactoryReported = new AtomicBoolean();
    private final AtomicBoolean trustedJdkBindCallerReported = new AtomicBoolean();
    private final AtomicBoolean trustedJdkJfrEventHandlerReported = new AtomicBoolean();
    private final AtomicBoolean trustedMixinExtrasLocalRefReported = new AtomicBoolean();
    private final AtomicBoolean trustedJdkBoundMethodHandleSpeciesReported = new AtomicBoolean();
    private final AtomicBoolean trustedJdkReflectionAccessorReported = new AtomicBoolean();
    private final AtomicBoolean trustedPostGuardJdkReflectionAccessorReported = new AtomicBoolean();
    private final AtomicBoolean provisionalModInventoryPrepared = new AtomicBoolean();
    private final AtomicBoolean provisionalLog4jThreadStartReported = new AtomicBoolean();
    private boolean provisionalModInventoryCaptureInProgress;
    private final AtomicBoolean earlyLog4jLambdaSeedClosed = new AtomicBoolean();
    private volatile RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed earlyLog4jLambdaSeed;
    private final AtomicBoolean postStopModCallerStartReported = new AtomicBoolean();
    private final AtomicBoolean postStopModTargetStartReported = new AtomicBoolean();
    private final AtomicBoolean postStopNativeMixinStartReported = new AtomicBoolean();
    private final AtomicBoolean postStopTrustedThreadStartReported = new AtomicBoolean();
    private final AtomicBoolean terminalThreadRetransformationObserved = new AtomicBoolean();
    private volatile RuntimeClassOriginIndex startupOriginIndex;
    private volatile RuntimeClassOriginIndex threadOriginIndex;
    private volatile RuntimeClassOriginIndex lifecycleMixinOriginIndex;
    private volatile Instrumentation hostInstrumentation;
    private volatile Set<Class<?>> frozenStartupClassIdentities = Set.of();
    private volatile List<RuntimeClassOriginIndex.PostStopArtifactOrigin> postStopArtifactOrigins = List.of();
    private volatile List<RuntimeClassOriginIndex.PostStopArtifactOrigin> postStopMixinOrigins = List.of();
    private volatile PreparedTerminalInventories preparedTerminalInventories;

    private record PreparedTerminalInventories(
            List<RuntimeClassOriginIndex.PostStopArtifactOrigin> artifactOrigins,
            List<RuntimeClassOriginIndex.PostStopArtifactOrigin> mixinOrigins) {}

    record ProvisionalStackFrame(String className, String methodName, String descriptor) {}

    record RuntimeGuardPreparation(
            RuntimeClassOriginIndex originIndex,
            Set<Class<?>> loadedClassIdentities,
            Object[] nativeOriginRules) {}

    void attachInstrumentation(Instrumentation instrumentation) {
        if (instrumentation == null) {
            throw new IllegalArgumentException("runtime observer instrumentation is required");
        }
        Instrumentation current = hostInstrumentation;
        if (current != null && current != instrumentation) {
            throw new IllegalStateException("runtime observer instrumentation changed after registration");
        }
        hostInstrumentation = instrumentation;
    }

    boolean isTrustedMixinHandler(StackFrame frame, String expectedMixinClass, String expectedModId) {
        String mergedOwner = frame == null ? null : mixinMethodOrigins.trustedOwner(frame);
        if (frame == null || expectedMixinClass == null || expectedModId == null
                || !expectedMixinClass.equals(mergedOwner)) {
            return false;
        }
        Path sourceOrigin = mixinMethodOrigins.trustedSourceOrigin(frame);
        if (sourceOrigin == null) {
            return false;
        }
        if (runtimeGuardDisarmed.get()) {
            return RuntimeClassOriginIndex.isTrustedMixinClassName(
                    postStopMixinOrigins,
                    expectedMixinClass,
                    sourceOrigin,
                    expectedModId);
        }
        RuntimeClassOriginIndex originIndex = mixinProvenanceOriginIndex();
        if (originIndex == null) {
            originIndex = lifecycleMixinOriginIndex;
        }
        if (originIndex == null) {
            synchronized (this) {
                originIndex = lifecycleMixinOriginIndex;
                if (originIndex == null) {
                    Instrumentation instrumentation = hostInstrumentation;
                    if (instrumentation == null) {
                        return false;
                    }
                    try {
                        originIndex = RuntimeClassOriginIndex.captureModOrigins(instrumentation, maximumClasses);
                        lifecycleMixinOriginIndex = originIndex;
                    } catch (RuntimeException | LinkageError unavailableOriginIndex) {
                        return false;
                    }
                }
            }
        }
        return originIndex.isTrustedMixinClassName(expectedMixinClass, sourceOrigin, expectedModId);
    }

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses,
            boolean runtimeGuardEnabled) {
        this(
                includePrefixes,
                probeClass,
                probeMarker,
                maximumClasses,
                runtimeGuardEnabled,
                false,
                PostMixinObserverAgent::runtimeAssumptionViolation);
    }

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses,
            boolean runtimeGuardEnabled,
            boolean lifecycleFanoutGateEnabled) {
        this(
                includePrefixes,
                probeClass,
                probeMarker,
                maximumClasses,
                runtimeGuardEnabled,
                lifecycleFanoutGateEnabled,
                PostMixinObserverAgent::runtimeAssumptionViolation);
    }

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses,
            boolean runtimeGuardEnabled,
            BiConsumer<String, String> runtimeViolationSink) {
        this(includePrefixes, probeClass, probeMarker, maximumClasses, runtimeGuardEnabled, false, runtimeViolationSink);
    }

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses,
            boolean runtimeGuardEnabled,
            boolean lifecycleFanoutGateEnabled,
            BiConsumer<String, String> runtimeViolationSink) {
        this.includePrefixes = List.copyOf(includePrefixes);
        this.probeClass = probeClass;
        this.probeMarker = ClassObservation.utf8(probeMarker);
        this.maximumClasses = maximumClasses;
        this.mixinMethodOrigins = new MixinMethodProvenanceIndex(Math.max(maximumClasses, 1024));
        this.runtimeGuardEnabled = runtimeGuardEnabled;
        this.lifecycleFanoutGateEnabled = lifecycleFanoutGateEnabled;
        this.runtimeViolationSink = runtimeViolationSink;
    }

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            try {
                return transformUnderLifecycleRead(
                        module, loader, className, classBeingRedefined, protectionDomain, classfileBuffer);
            } catch (RuntimeException | Error failure) {
                if (!runtimeGuardEnabled || runtimeGuardDisarmed.get() || runtimeGuardTerminal.get()) {
                    throw failure;
                }
                try {
                    signalRequirement(
                            "observer-failure",
                            "class transformation failed for " + className + ": " + failure.getClass().getName());
                } catch (Throwable notificationFailure) {
                    // A transformer exception is treated as "no transformation" by the JVM.
                    // Returning malformed bytes is the only fail-closed response when the
                    // observer or its native notification path also fails.
                }
                return invalidClassfile();
            }
        } finally {
            lifecycleRead.unlock();
        }
    }

    private byte[] transformUnderLifecycleRead(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (classfileBuffer == null) {
            return null;
        }
        List<MixinMethodProvenanceIndex.ObservedMethod> observedMixinMethods =
                mixinMethodOrigins.observe(loader, className, classfileBuffer);
        if (runtimeGuardEnabled && !runtimeGuardDisarmed.get()
                && !registerUntrustedMixinMethods(observedMixinMethods)) {
            return invalidClassfile();
        }
        if (className == null) {
            if (classBeingRedefined != null) {
                className = classBeingRedefined.getName().replace('.', '/');
            } else if (runtimeGuardEnforcementActive()
                    || (runtimeGuardEnabled && runtimeGuardTerminal.get())) {
                try {
                    className = new ClassReader(classfileBuffer).getClassName();
                } catch (RuntimeException malformedBytes) {
                    signalRequirement("observer-failure", "could not identify a runtime class definition");
                    return invalidClassfile();
                }
            } else {
                return null;
            }
        }

        if (lifecycleFanoutGateEnabled && className.equals(FABRIC_LIFECYCLE_EVENTS_CLASS_NAME)) {
            if (classBeingRedefined != null) {
                if (runtimeGuardEnabled && !runtimeGuardDisarmed.get()) {
                    signalRequirement("class-retransformation", className.replace('/', '.'));
                }
                return invalidClassfile();
            }
            try {
                byte[] transformed = instrumentFabricLifecycleFanout(classfileBuffer);
                System.out.println("RS_FABRIC_PHASE8_LIFECYCLE_FANOUT_POST_MIXIN_GATE_INSTALLED");
                return transformed;
            } catch (RuntimeException | Error failure) {
                if (runtimeGuardEnabled && !runtimeGuardDisarmed.get() && !runtimeGuardTerminal.get()) {
                    try {
                        signalRequirement("observer-failure", "Fabric lifecycle fanout gate: "
                                + failure.getClass().getName());
                    } catch (Throwable ignored) {
                        // Invalid class bytes remain the fail-closed response if notification fails.
                    }
                }
                return invalidClassfile();
            }
        }

        if (runtimeGuardEnabled
                && classBeingRedefined == null
                && className.equals(FABRIC_MINECRAFT_GAME_PROVIDER_CLASS_NAME)) {
            RuntimeClassOriginIndex originIndex = threadOriginIndex;
            if (originIndex == null
                    || !originIndex.isVerifiedFabricLoaderImplementationClass(
                            className, loader, protectionDomain, classfileBuffer)) {
                signalRequirement("observer-failure", "Fabric Minecraft game provider origin could not be verified");
                return invalidClassfile();
            }
            try {
                byte[] transformed = instrumentFabricEarlyLambdaPairCapture(classfileBuffer);
                System.out.println("RS_FABRIC_RUNTIME_EARLY_LOG4J_LAMBDA_HOOK_INSTALLED");
                return transformed;
            } catch (RuntimeException | Error failure) {
                signalRequirement(
                        "observer-failure",
                        "Fabric pre-logger lambda artifact hook: " + failure.getClass().getName());
                return invalidClassfile();
            }
        }

        if (runtimeGuardEnabled && classBeingRedefined == null && className.equals(FABRIC_KNOT_CLASS_NAME)) {
            RuntimeClassOriginIndex originIndex = threadOriginIndex;
            if (originIndex == null
                    || !originIndex.isVerifiedFabricLoaderImplementationClass(
                            className, loader, protectionDomain, classfileBuffer)) {
                String originDetail = originIndex == null
                        ? "provisional-origin-index-missing"
                        : originIndex.explainClassDefinitionRejection(
                                className, loader, protectionDomain, classfileBuffer);
                signalRequirement("observer-failure", "Fabric Knot origin could not be verified: " + originDetail);
                return invalidClassfile();
            }
            try {
                byte[] transformed = instrumentFabricPreLaunchInventoryCapture(classfileBuffer);
                System.out.println("RS_FABRIC_RUNTIME_PRELAUNCH_INVENTORY_HOOK_INSTALLED");
                return transformed;
            } catch (RuntimeException | Error failure) {
                signalRequirement(
                        "observer-failure",
                        "Fabric preLaunch origin hook: " + failure.getClass().getName());
                return invalidClassfile();
            }
        }

        if (runtimeGuardEnabled && className.equals("java/lang/Thread")
                && installingThreadStartGate.get()) {
            byte[] transformed = instrumentThreadRun(instrumentThreadStart(classfileBuffer));
            threadStartGateInstalled.set(true);
            return transformed;
        }
        if (runtimeGuardEnabled
                && className.equals(HIDDEN_CLASS_DEFINER_NAME)
                && (classBeingRedefined == null || installingHiddenClassGate.get())) {
            byte[] transformed = instrumentHiddenClassDefinition(classfileBuffer);
            hiddenClassGateInstalled.set(true);
            return transformed;
        }

        if (runtimeGuardEnabled
                && classBeingRedefined != null
                && ((className.equals("java/lang/Thread") && threadStartGateInstalled.get())
                        || (className.equals(HIDDEN_CLASS_DEFINER_NAME) && hiddenClassGateInstalled.get()))) {
            if (!runtimeGuardDisarmed.get()) {
                signalRequirement("class-retransformation", className.replace('/', '.'));
            } else if (className.equals("java/lang/Thread")) {
                terminalThreadRetransformationObserved.set(true);
            }
            return invalidClassfile();
        }

        if (runtimeGuardEnabled && runtimeGuardTerminal.get() && classBeingRedefined == null) {
            return invalidClassfile();
        }

        if (runtimeGuardEnabled
                && !runtimeGuardDisarmed.get()
                && runtimeGuardEnforcementActive()
                && classBeingRedefined != null) {
            signalRequirement("class-retransformation", className.replace('/', '.'));
            return invalidClassfile();
        }

        if (runtimeGuardEnabled
                && !runtimeGuardDisarmed.get()
                && shouldTrackRuntimeClass(className, loader)) {
            if (runtimeGuardEnforcementActive()) {
                RuntimeClassOriginIndex originIndex = startupOriginIndex;
                if (originIndex == null && runtimeGuardArming.get()) {
                    originIndex = threadOriginIndex;
                }
                boolean permitted;
                boolean jdkBoundMethodHandleSpeciesName = loader == null
                        && isBoundMethodHandleSpeciesName(className);
                boolean jdkBoundMethodHandleSpeciesShape = jdkBoundMethodHandleSpeciesName
                        && isBoundMethodHandleSpeciesClass(className, classfileBuffer);
                boolean jdkBoundMethodHandleSpeciesNative = jdkBoundMethodHandleSpeciesName
                        && PostMixinObserverAgent.nativeJdkBoundMethodHandleSpeciesDefinitionMatches(
                                className, classfileBuffer, jdkBoundMethodHandleSpeciesShape);
                boolean jdkBoundMethodHandleSpeciesPermit = jdkBoundMethodHandleSpeciesShape
                        && jdkBoundMethodHandleSpeciesNative;
                boolean jdkReflectionAccessorName = JdkReflectionAccessorDefinition.isGeneratedName(className);
                boolean jdkReflectionAccessorShape = jdkReflectionAccessorName
                        && JdkReflectionAccessorDefinition.hasGeneratedShape(className, classfileBuffer);
                boolean jdkReflectionAccessorPermit = jdkReflectionAccessorName
                        && PostMixinObserverAgent.nativeJdkReflectionAccessorDefinitionMatches(
                                loader, className, classfileBuffer, jdkReflectionAccessorShape);
                boolean jdkJfrEventHandlerName = loader == null && isJdkJfrEventHandlerName(className);
                boolean jdkJfrEventHandlerPermit = jdkJfrEventHandlerName
                        && PostMixinObserverAgent.nativeJdkJfrEventHandlerDefinitionMatches(
                                loader, className, classfileBuffer);
                boolean mixinExtrasLocalRefName = MixinExtrasLocalRefDefinition.isGeneratedName(className);
                boolean mixinExtrasLocalRefShape = mixinExtrasLocalRefName
                        && MixinExtrasLocalRefDefinition.hasGeneratedShape(className, classfileBuffer);
                boolean mixinExtrasLocalRefPermit = mixinExtrasLocalRefName
                        && PostMixinObserverAgent.nativeMixinExtrasLocalRefDefinitionMatches(
                                loader, className, classfileBuffer, mixinExtrasLocalRefShape);
                if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
                    permitted = jdkBoundMethodHandleSpeciesPermit || jdkJfrEventHandlerPermit
                            || jdkReflectionAccessorPermit || isExactJrtClass(className, classfileBuffer);
                } else {
                    permitted = mixinExtrasLocalRefPermit || jdkReflectionAccessorPermit
                            || originIndex != null
                                    && originIndex.permits(className, loader, protectionDomain, classfileBuffer);
                }
                if (!permitted) {
                    System.err.printf(
                            "RS_FABRIC_RUNTIME_CLASS_DEFINITION_REJECTED class=%s loader=%s evidence=%s%n",
                            className,
                            loader,
                            originIndex == null
                                    ? "startup-origin-index-unavailable"
                                    : originIndex.explainClassDefinitionRejection(
                                            className, loader, protectionDomain, classfileBuffer));
                    signalRequirement("unplanned-class-definition", className.replace('/', '.'));
                    return invalidClassfile();
                }
                if (jdkBoundMethodHandleSpeciesPermit
                        && trustedJdkBoundMethodHandleSpeciesReported.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_RUNTIME_JDK_BOUND_METHOD_HANDLE_SPECIES_ALLOWED");
                }
                if (jdkReflectionAccessorPermit
                        && trustedJdkReflectionAccessorReported.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_RUNTIME_JDK_REFLECTION_ACCESSOR_ALLOWED");
                }
                if (jdkReflectionAccessorPermit && runtimeGuardEnforcementActive()
                        && trustedPostGuardJdkReflectionAccessorReported.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_RUNTIME_JDK_REFLECTION_ACCESSOR_POST_GUARD_ALLOWED");
                }
            }
        }

        if (!isIncluded(className)) {
            return null;
        }

        int slot = capturedClassCount.getAndIncrement();
        if (slot >= maximumClasses) {
            capturedClassCount.decrementAndGet();
            droppedClassCount.incrementAndGet();
            return null;
        }

        observations.add(ClassObservation.capture(
                className,
                loader,
                classfileBuffer,
                probeClass,
                probeMarker));
        return null;
    }

    private boolean registerUntrustedMixinMethods(
            List<MixinMethodProvenanceIndex.ObservedMethod> observedMethods) {
        if (observedMethods.isEmpty()) {
            return true;
        }
        RuntimeClassOriginIndex originIndex = mixinProvenanceOriginIndex();
        if (originIndex == null || !originIndex.modOriginsCaptured()) {
            signalRequirement("observer-failure", "Mixin provenance arrived before the Mod origin inventory froze");
            return false;
        }
        List<String> targetClasses = new ArrayList<>();
        List<String> methodNames = new ArrayList<>();
        List<String> descriptors = new ArrayList<>();
        for (MixinMethodProvenanceIndex.ObservedMethod observed : observedMethods) {
            if (originIndex.isTrustedMixinClassName(observed.mixinClassName(), observed.sourceOrigin())) {
                continue;
            }
            System.out.printf(
                    "RS_FABRIC_JAVA_UNTRUSTED_MIXIN_HANDLER_OBSERVED mixin=%s origin=%s target=%s method=%s descriptor=%s%n",
                    observed.mixinClassName(),
                    observed.sourceOrigin() == null ? "unknown" : observed.sourceOrigin(),
                    observed.targetClassName(),
                    observed.methodName(),
                    observed.descriptor());
            targetClasses.add(observed.targetClassName());
            methodNames.add(observed.methodName());
            descriptors.add(observed.descriptor());
        }
        if (targetClasses.isEmpty()) {
            return true;
        }
        boolean registered = PostMixinObserverAgent.registerUntrustedMixinMethods(
                this,
                targetClasses.toArray(String[]::new),
                methodNames.toArray(String[]::new),
                descriptors.toArray(String[]::new));
        if (!registered) {
            signalRequirement("observer-failure", "native untrusted Mixin provenance could not be registered");
        }
        return registered;
    }

    void beginThreadStartGateInstallation() {
        installingThreadStartGate.set(true);
    }

    void finishThreadStartGateInstallation() {
        installingThreadStartGate.set(false);
    }

    void beginHiddenClassGateInstallation() {
        installingHiddenClassGate.set(true);
    }

    void finishHiddenClassGateInstallation() {
        installingHiddenClassGate.set(false);
    }

    boolean threadStartGateInstalled() {
        return threadStartGateInstalled.get();
    }

    boolean hiddenClassGateInstalled() {
        return hiddenClassGateInstalled.get();
    }

    void beginTerminalThreadRetransformationProbe() {
        if (!runtimeGuardDisarmed.get() || !threadStartGateInstalled.get()) {
            throw new IllegalStateException("terminal Thread retransformation probe is not in its stopped state");
        }
        terminalThreadRetransformationObserved.set(false);
    }

    boolean terminalThreadRetransformationObserved() {
        return terminalThreadRetransformationObserved.get();
    }

    void installThreadOriginIndexForTesting(RuntimeClassOriginIndex index) {
        threadOriginIndex = index;
    }

    void installInitialThreadOriginIndex(RuntimeClassOriginIndex index) {
        if (index == null || index.modOriginsCaptured()) {
            throw new IllegalArgumentException("initial runtime origin index must remain provisional");
        }
        threadOriginIndex = index;
    }

    MixinMethodProvenanceIndex mixinMethodOriginsForTesting() {
        return mixinMethodOrigins;
    }

    synchronized RuntimeGuardPreparation prepareRuntimeGuard(Instrumentation instrumentation) {
        return prepareRuntimeGuard(
                instrumentation, (host, maximum) -> RuntimeClassOriginIndex.capture(host, maximum));
    }

    /** Loads the immutable publication bundle before the native definition gate is installed. */
    static void warmRuntimeGuardPreparation() {
        try {
            Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinClassFileTransformer$RuntimeGuardPreparation",
                    false,
                    PostMixinClassFileTransformer.class.getClassLoader());
        } catch (ClassNotFoundException missingPreparationType) {
            throw new IllegalStateException("runtime guard preparation type is unavailable", missingPreparationType);
        }
    }

    private synchronized RuntimeGuardPreparation prepareRuntimeGuard(
            Instrumentation instrumentation,
            BiFunction<Instrumentation, Integer, RuntimeClassOriginIndex> capture) {
        Lock lifecycleWrite = runtimeGuardLifecycle.writeLock();
        lifecycleWrite.lock();
        try {
            if (!runtimeGuardEnabled || runtimeGuardDisarmed.get()
                    || runtimeGuardArmed.get() || runtimeGuardArming.get()) {
                return null;
            }
            // Close admission before inventory capture begins. Thread starts during
            // the provisional freeze-to-publish interval must use the native snapshot.
            runtimeGuardArming.set(true);
        } finally {
            lifecycleWrite.unlock();
        }

        try {
            Instrumentation inventoryInstrumentation = instrumentation != null
                    ? instrumentation
                    : hostInstrumentation;
            RuntimeClassOriginIndex provisionalIndex = threadOriginIndex;
            if (inventoryInstrumentation != null) {
                Class<?>[] loadedClasses = inventoryInstrumentation.getAllLoadedClasses();
                if (provisionalIndex == null) {
                    provisionalIndex = RuntimeClassOriginIndex.captureModOrigins(
                            inventoryInstrumentation, maximumClasses);
                } else if (!provisionalIndex.refreshModOrigins(inventoryInstrumentation, loadedClasses)) {
                    throw new IllegalStateException("provisional Mod origin inventory is incomplete");
                }
                if (!provisionalIndex.modOriginsCaptured()) {
                    throw new IllegalStateException("provisional Mod origin inventory is incomplete");
                }
            }
        } catch (RuntimeException failure) {
            lifecycleWrite.lock();
            try {
                if (!runtimeGuardDisarmed.get()) {
                    runtimeGuardArming.set(false);
                    signalRequirement(
                            "observer-failure", "provisional runtime class inventory: " + failure.getMessage());
                }
            } finally {
                lifecycleWrite.unlock();
            }
            return null;
        }

        RuntimeClassOriginIndex capturedIndex;
        Set<Class<?>> capturedLoadedClassIdentities;
        Object[] nativeOriginRules;
        try {
            // The origin capture implementation is fixed code. Keep the resulting
            // mutable index local until native code has copied its exact rules.
            capturedIndex = capture.apply(instrumentation, maximumClasses);
            if (capturedIndex == null) {
                throw new IllegalStateException("startup origin inventory returned no index");
            }
            RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed log4jSeed = earlyLog4jLambdaSeed;
            if (log4jSeed != null) {
                capturedIndex.includeEarlyLog4jShutdownCancellableLambdaHost(log4jSeed);
            }
            capturedLoadedClassIdentities = capturedIndex.startupLoadedClassIdentitiesSnapshot();
            if (capturedLoadedClassIdentities.size() > maximumClasses) {
                throw new IllegalStateException("startup loaded-class identity inventory exceeded its bounded capacity");
            }
            nativeOriginRules = PostMixinObserverAgent.nativeRuntimeGuardConfigured()
                    ? capturedIndex.nativeRuntimeDefinitionRulesSnapshot()
                    : new Object[0];
        } catch (RuntimeException failure) {
            lifecycleWrite.lock();
            try {
                if (!runtimeGuardDisarmed.get()) {
                    runtimeGuardArming.set(false);
                    signalRequirement("observer-failure", "startup class inventory: " + failure.getMessage());
                }
            } finally {
                lifecycleWrite.unlock();
            }
            return null;
        }

        return new RuntimeGuardPreparation(capturedIndex, capturedLoadedClassIdentities, nativeOriginRules);
    }

    synchronized void publishRuntimeGuard(RuntimeGuardPreparation preparation) {
        Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).getCallerClass();
        if (caller != PostMixinObserverAgent.class || preparation == null) {
            throw new SecurityException("runtime origin index can only be published by the authenticated observer");
        }
        publishPreparedRuntimeGuard(preparation);
    }

    synchronized void armRuntimeGuardForTesting(
            Instrumentation instrumentation,
            BiFunction<Instrumentation, Integer, RuntimeClassOriginIndex> capture) {
        requireTestHarnessCaller();
        RuntimeGuardPreparation preparation = prepareRuntimeGuard(instrumentation, capture);
        if (preparation == null) {
            throw new IllegalStateException("test runtime guard capture failed");
        }
        publishPreparedRuntimeGuard(preparation);
    }

    synchronized void armRuntimeGuardForTesting(Instrumentation instrumentation) {
        requireTestHarnessCaller();
        RuntimeClassOriginIndex suppliedIndex = threadOriginIndex;
        armRuntimeGuardForTesting(instrumentation, (host, maximum) -> suppliedIndex == null
                ? RuntimeClassOriginIndex.forTesting(maximum)
                : suppliedIndex);
    }

    private void publishPreparedRuntimeGuard(RuntimeGuardPreparation preparation) {
        Lock lifecycleWrite = runtimeGuardLifecycle.writeLock();
        lifecycleWrite.lock();
        try {
            if (runtimeGuardDisarmed.get() || !runtimeGuardArming.get() || runtimeGuardArmed.get()) {
                runtimeGuardArming.set(false);
                throw new IllegalStateException("runtime guard changed state before native origin freeze completed");
            }
            startupOriginIndex = preparation.originIndex();
            frozenStartupClassIdentities = preparation.loadedClassIdentities();
            runtimeGuardArmed.set(true);
            runtimeGuardArming.set(false);
            if (droppedClassCount.get() != 0) {
                signalRequirement("observer-capacity-exceeded", "startup class baseline");
            }
            lifecycleMixinOriginIndex = null;
        } finally {
            lifecycleWrite.unlock();
        }
    }

    private void requireTestHarnessCaller() {
        Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk(frames -> frames
                .map(StackFrame::getDeclaringClass)
                .filter(declaringClass -> declaringClass != PostMixinClassFileTransformer.class)
                .findFirst()
                .orElse(null));
        if (caller == null
                || !caller.getName().equals("dev.rsfabric.frontend.observer.ThreadStartInstrumentationTest")
                || caller.getClassLoader() != PostMixinClassFileTransformer.class.getClassLoader()) {
            throw new SecurityException("test-only runtime guard injection is unavailable to loaded Mods");
        }
    }

    void failRuntimeGuardPreparation(String reason) {
        Lock lifecycleWrite = runtimeGuardLifecycle.writeLock();
        lifecycleWrite.lock();
        try {
            runtimeGuardArming.set(false);
            if (!runtimeGuardDisarmed.get() && !runtimeGuardArmed.get()) {
                signalRequirement("observer-failure", "native origin authority: " + reason);
            }
        } finally {
            lifecycleWrite.unlock();
        }
    }

    void disarmRuntimeGuard() {
        Lock lifecycleWrite = runtimeGuardLifecycle.writeLock();
        lifecycleWrite.lock();
        try {
            // Build the ClassLoader-free terminal inventory while ordinary trusted JDK
            // definitions still have their exact-runtime admission path. The write lock
            // already drains concurrent readers; publishing terminal first would reject
            // any lazily initialized JDK collection class used by this snapshot itself.
            PreparedTerminalInventories prepared = preparedTerminalInventories;
            List<RuntimeClassOriginIndex.PostStopArtifactOrigin> frozenTerminalOrigins = prepared == null
                    ? RuntimeClassOriginIndex.terminalArtifactOrigins(
                            startupOriginIndex, threadOriginIndex, lifecycleMixinOriginIndex)
                    : prepared.artifactOrigins();
            List<RuntimeClassOriginIndex.PostStopArtifactOrigin> frozenTerminalMixinOrigins = prepared == null
                    ? RuntimeClassOriginIndex.terminalMixinArtifactOrigins(
                            startupOriginIndex, threadOriginIndex, lifecycleMixinOriginIndex)
                    : prepared.mixinOrigins();

            // Draining all readers before publishing terminal state ensures none can
            // finish a Rust requirement callback after the server-stop boundary.
            runtimeGuardTerminal.set(true);
            runtimeGuardArmed.set(false);
            runtimeGuardArming.set(false);
            runtimeGuardDisarmed.set(true);
            postStopArtifactOrigins = frozenTerminalOrigins;
            postStopMixinOrigins = frozenTerminalMixinOrigins;
            mixinMethodOrigins.releaseLiveOrigins();
            earlyLog4jLambdaSeed = null;
            startupOriginIndex = null;
            threadOriginIndex = null;
            lifecycleMixinOriginIndex = null;
            frozenStartupClassIdentities = Set.of();
            threadOriginIndexReported.set(false);
            trustedThreadStartReported.set(false);
            preparedTerminalInventories = null;
        } finally {
            lifecycleWrite.unlock();
        }
    }

    void prepareRuntimeGuardDisarm() {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            if (runtimeGuardDisarmed.get() || startupOriginIndex == null) {
                return;
            }
            // Capture the ClassLoader-free terminal inventory before native
            // admission closes. The startup loader inventory is frozen at arm
            // time, so draining class definitions cannot change these origins.
            // Publishing the prepared snapshot after the drain avoids running
            // class-loading collection code behind the closed native gate.
            preparedTerminalInventories = new PreparedTerminalInventories(
                    RuntimeClassOriginIndex.terminalArtifactOrigins(
                            startupOriginIndex, threadOriginIndex, lifecycleMixinOriginIndex),
                    RuntimeClassOriginIndex.terminalMixinArtifactOrigins(
                            startupOriginIndex, threadOriginIndex, lifecycleMixinOriginIndex));
        } finally {
            lifecycleRead.unlock();
        }
    }

    boolean runtimeGuardArmed() {
        return runtimeGuardArmed.get();
    }

    int frozenStartupClassIdentityCountForTesting() {
        return frozenStartupClassIdentities.size();
    }

    boolean runtimeGuardTerminal() {
        return runtimeGuardTerminal.get();
    }

    boolean runtimeGuardDisarmed() {
        return runtimeGuardDisarmed.get();
    }

    boolean threadStartAdmissionEnabled() {
        return (runtimeGuardEnabled || PostMixinObserverAgent.nativeRuntimeGuardConfigured())
                && !runtimeGuardDisarmed.get();
    }

    private boolean runtimeGuardEnforcementActive() {
        return PostMixinObserverAgent.nativeRuntimeGuardActive()
                || runtimeGuardArmed.get()
                || runtimeGuardArming.get();
    }

    private RuntimeClassOriginIndex classDefinitionOriginIndex() {
        boolean nativePolicyActive = !PostMixinObserverAgent.nativeRuntimeGuardConfigured()
                || PostMixinObserverAgent.nativeRuntimeGuardActive();
        return runtimeGuardArmed.get() && nativePolicyActive ? startupOriginIndex : threadOriginIndex;
    }

    RuntimeClassOriginIndex classDefinitionOriginIndexForTesting() {
        requireTestHarnessCaller();
        return classDefinitionOriginIndex();
    }

    private RuntimeClassOriginIndex mixinProvenanceOriginIndex() {
        return classDefinitionOriginIndex();
    }

    RuntimeClassOriginIndex mixinProvenanceOriginIndexForTesting() {
        requireTestHarnessCaller();
        return mixinProvenanceOriginIndex();
    }

    /**
     * Rechecks a named definition at the native ClassLoader sink. This remains
     * active even if a Mod removes this object from Instrumentation's Java
     * transformer list or changes the Java-side armed flag.
     */
    boolean nativeShouldRejectRuntimeClassDefinition(
            ClassLoader loader,
            String className,
            java.security.ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (!runtimeGuardEnforcementActive()) {
            return false;
        }
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            if (runtimeGuardTerminal.get() || runtimeGuardDisarmed.get()) {
                signalRequirement("unplanned-class-definition", "definition after SERVER_STOPPED");
                return true;
            }
            if (classfileBuffer == null) {
                signalRequirement("observer-failure", "native class-definition sink received no bytes");
                return true;
            }
            if (className == null) {
                try {
                    className = new ClassReader(classfileBuffer).getClassName();
                } catch (RuntimeException malformedBytes) {
                    signalRequirement("observer-failure", "native class-definition sink could not read class name");
                    return true;
                }
            } else if (className.indexOf('.') >= 0) {
                className = className.replace('.', '/');
            }

            RuntimeClassOriginIndex originIndex = classDefinitionOriginIndex();
            boolean jdkBoundMethodHandleSpeciesName = loader == null
                    && isBoundMethodHandleSpeciesName(className);
            boolean jdkBoundMethodHandleSpeciesShape = jdkBoundMethodHandleSpeciesName
                    && isBoundMethodHandleSpeciesClass(className, classfileBuffer);
            boolean jdkBoundMethodHandleSpeciesNative = jdkBoundMethodHandleSpeciesName
                    && PostMixinObserverAgent.nativeJdkBoundMethodHandleSpeciesDefinitionMatches(
                            className, classfileBuffer, jdkBoundMethodHandleSpeciesShape);
            boolean jdkReflectionAccessorName = JdkReflectionAccessorDefinition.isGeneratedName(className);
            boolean jdkReflectionAccessorShape = jdkReflectionAccessorName
                    && JdkReflectionAccessorDefinition.hasGeneratedShape(className, classfileBuffer);
            boolean jdkReflectionAccessorPermit = jdkReflectionAccessorName
                    && PostMixinObserverAgent.nativeJdkReflectionAccessorDefinitionMatches(
                            loader, className, classfileBuffer, jdkReflectionAccessorShape);
            boolean jdkJfrEventHandlerName = loader == null && isJdkJfrEventHandlerName(className);
            boolean jdkJfrEventHandlerPermit = jdkJfrEventHandlerName
                    && PostMixinObserverAgent.nativeJdkJfrEventHandlerDefinitionMatches(
                            loader, className, classfileBuffer);
            boolean mixinExtrasLocalRefName = MixinExtrasLocalRefDefinition.isGeneratedName(className);
            boolean mixinExtrasLocalRefShape = mixinExtrasLocalRefName
                    && MixinExtrasLocalRefDefinition.hasGeneratedShape(className, classfileBuffer);
            boolean mixinExtrasLocalRefPermit = mixinExtrasLocalRefName
                    && PostMixinObserverAgent.nativeMixinExtrasLocalRefDefinitionMatches(
                            loader, className, classfileBuffer, mixinExtrasLocalRefShape);
            boolean permitted;
            if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
                permitted = jdkBoundMethodHandleSpeciesShape && jdkBoundMethodHandleSpeciesNative
                        || jdkJfrEventHandlerPermit
                        || jdkReflectionAccessorPermit
                        || isExactJrtClass(className, classfileBuffer);
            } else {
                permitted = mixinExtrasLocalRefPermit || jdkReflectionAccessorPermit
                        || originIndex != null
                                && originIndex.permits(className, loader, protectionDomain, classfileBuffer);
            }
            if (!permitted) {
                System.err.printf(
                        "RS_FABRIC_RUNTIME_CLASS_DEFINITION_REJECTED class=%s loader=%s evidence=%s%n",
                        className,
                        loader,
                        originIndex == null
                                ? "startup-origin-index-unavailable"
                                : originIndex.explainClassDefinitionRejection(
                                        className, loader, protectionDomain, classfileBuffer));
                signalRequirement("unplanned-class-definition", className.replace('/', '.'));
            } else {
                PostMixinObserverAgent.awaitPhase8ByteMutationRace(className);
            }
            return !permitted;
        } finally {
            lifecycleRead.unlock();
        }
    }

    boolean nativeShouldRejectClassDefinerDefinition(
            MethodHandles.Lookup lookup,
            String className,
            byte[] classBytes,
            int classFlags,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean directMixinExtrasLocalRef,
            Class<?> directLambdaMetafactoryCaller) {
        boolean verifiedGeneratorCandidate = directJdkLambdaForm
                || directJdkLambdaMetafactory
                || directJdkBindCaller
                || directJdkJfrEventHandler
                || directMixinExtrasLocalRef;
        // An untrusted Mixin can cause a legitimate JDK MethodHandle lookup while
        // invoking a guarded API. Rejecting every ClassDefiner operation merely
        // because that caller is on the stack also rejects the JDK's own bootstrap
        // LambdaForm and turns an authorization denial into a server-start failure.
        // These candidates still pass the independent native generator, host,
        // class-shape, and byte checks below; the flag alone never grants admission.
        if (PostMixinObserverAgent.nativeCurrentStackContainsUntrustedMixin()
                && !verifiedGeneratorCandidate) {
            signalRequirement(
                    "unplanned-class-definition",
                    className == null ? "<unknown> from an untrusted Mixin handler"
                            : className.replace('/', '.') + " from an untrusted Mixin handler");
            return true;
        }
        boolean rejected = shouldRejectClassDefinition(
                lookup,
                className,
                classBytes,
                classFlags,
                directJdkLambdaForm,
                directJdkLambdaMetafactory,
                directLambdaMetafactoryCaller,
                directJdkBindCaller,
                directJdkJfrEventHandler,
                directMixinExtrasLocalRef);
        if (!rejected) {
            PostMixinObserverAgent.awaitPhase8ByteMutationRace(className);
        }
        return rejected;
    }

    boolean nativeShouldRejectThreadStart(Thread thread, Runnable target) {
        StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
        Class<?>[] callerClasses = Arrays.stream(callerFrames)
                .map(StackFrame::getDeclaringClass)
                .toArray(Class<?>[]::new);
        return shouldRejectThreadStart(thread, target, callerClasses, callerFrames);
    }

    boolean nativeIsExactJrtDefinition(String className, byte[] classfileBuffer) {
        return className != null && classfileBuffer != null && isExactJrtClass(className, classfileBuffer);
    }

    String runtimeGuardBaselineSummary() {
        RuntimeClassOriginIndex index = startupOriginIndex;
        return index == null ? "unavailable" : index.summary();
    }

    Object[] nativeRuntimeClassDefinitionRulesSnapshot() {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            RuntimeClassOriginIndex index = startupOriginIndex;
            if (!runtimeGuardArmed.get() || runtimeGuardDisarmed.get() || index == null) {
                throw new IllegalStateException("native class-definition rules require an armed startup inventory");
            }
            return index.nativeRuntimeDefinitionRulesSnapshot();
        } finally {
            lifecycleRead.unlock();
        }
    }

    String nativeRuntimeClassDefinitionName(byte[] classfileBuffer) {
        return classfileBuffer == null ? null : new ClassReader(classfileBuffer).getClassName();
    }

    synchronized boolean shouldRejectThreadStart(
            Thread thread, Runnable target, Class<?>[] callerClasses) {
        return shouldRejectThreadStart(thread, target, callerClasses, new StackFrame[0]);
    }

    synchronized boolean shouldRejectThreadStart(
            Thread thread, Runnable target, Class<?>[] callerClasses, StackFrame[] callerFrames) {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            return shouldRejectThreadStartUnderLifecycleRead(thread, target, callerClasses, callerFrames);
        } finally {
            lifecycleRead.unlock();
        }
    }

    synchronized boolean shouldRejectThreadStart(Thread thread, Class<?>[] callerClasses) {
        return shouldRejectThreadStart(thread, null, callerClasses);
    }

    boolean shouldRejectClassDefinition(
            MethodHandles.Lookup lookup,
            String className,
            byte[] classBytes,
            int classFlags,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            Class<?> directLambdaMetafactoryCaller,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean directMixinExtrasLocalRef) {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            if (!runtimeGuardEnabled && !PostMixinObserverAgent.nativeRuntimeGuardConfigured()) {
                return false;
            }
            boolean hiddenClass = (classFlags & JDK17_HIDDEN_CLASS_FLAG) != 0;
            ClassLoader lookupLoader = lookup.lookupClass().getClassLoader();
            if (!hiddenClass && (runtimeGuardTerminal.get() || runtimeGuardDisarmed.get())) {
                // After SERVER_STOPPED, no named definition can become executable in a
                // JVM whose Rust owner has already been released. A trusted Lookup host
                // does not authenticate the caller or the bytes being defined.
                return true;
            }
            if (!hiddenClass && lookupLoader == ClassLoader.getPlatformClassLoader()) {
                // Platform-loader classes are deliberately outside the ClassFileTransformer
                // origin index. Admit none through Lookup#defineClass; supported JDK named
                // generation must have an independent, exact bootstrap exception.
                signalRequirement(
                        "unplanned-class-definition",
                        lookup.lookupClass().getName() + ".defineClass (" + classBytes.length + " bytes)");
                return true;
            }
            if (!hiddenClass && directMixinExtrasLocalRef) {
                if (trustedMixinExtrasLocalRefReported.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_RUNTIME_MIXINEXTRAS_LOCAL_REF_GENERATED_CLASS_ALLOWED");
                }
                return false;
            }
            if (runtimeGuardTerminal.get() && !runtimeGuardDisarmed.get()) {
                return true;
            }
            if (runtimeGuardDisarmed.get()) {
                return !hiddenClass
                        || (!isTrustedJdkLambdaFormDefinition(directJdkLambdaForm, lookup.lookupClass())
                                && (!directJdkLambdaMetafactory
                                        || !(directLambdaMetafactoryCaller == null
                                                ? RuntimeClassOriginIndex.hasTrustedNonModStartupClass(
                                                        postStopArtifactOrigins, lookup.lookupClass())
                                                : RuntimeClassOriginIndex.hasTrustedNonModStartupPair(
                                                        postStopArtifactOrigins,
                                                        directLambdaMetafactoryCaller,
                                                        lookup.lookupClass()))));
            }
            if (hiddenClass && directJdkBindCaller) {
                if (trustedJdkBindCallerReported.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_RUNTIME_JDK_BIND_CALLER_TEMPLATE_ALLOWED");
                }
                return false;
            }
            if (!hiddenClass && directJdkJfrEventHandler) {
                if (trustedJdkJfrEventHandlerReported.compareAndSet(false, true)) {
                    System.out.println("RS_FABRIC_RUNTIME_JDK_JFR_EVENT_HANDLER_ALLOWED");
                }
                return false;
            }
            RuntimeClassOriginIndex originIndex = classDefinitionOriginIndex();
            if (hiddenClass && originIndex != null) {
                if (isTrustedJdkLambdaFormDefinition(directJdkLambdaForm, lookup.lookupClass())) {
                    if (trustedJdkLambdaFormReported.compareAndSet(false, true)) {
                        System.out.println("RS_FABRIC_RUNTIME_JDK_LAMBDA_FORM_ALLOWED");
                    }
                    return false;
                }
                boolean exactEarlyLog4jSeed = directJdkLambdaMetafactory
                        && isExactEarlyLog4jLambdaSeed(directLambdaMetafactoryCaller, lookup.lookupClass());
                boolean lookupHostTrusted = directJdkLambdaMetafactory
                        && isTrustedJdkLambdaMetafactoryHost(originIndex, lookup.lookupClass());
                boolean directCallerPairTrusted = directLambdaMetafactoryCaller == null
                        || originIndex.isTrustedDirectLambdaMetafactoryPair(
                                directLambdaMetafactoryCaller, lookup.lookupClass());
                boolean directCallerHostTrusted = directLambdaMetafactoryCaller == null
                        || isTrustedJdkLambdaMetafactoryHost(originIndex, directLambdaMetafactoryCaller);
                boolean hostClassIsPermitted = exactEarlyLog4jSeed
                        || lookupHostTrusted && directCallerPairTrusted && directCallerHostTrusted;
                if (hostClassIsPermitted) {
                    if (trustedJdkLambdaMetafactoryReported.compareAndSet(false, true)) {
                        System.out.println("RS_FABRIC_RUNTIME_JDK_LAMBDA_METAFAC_HOST_ALLOWED host="
                                + lookup.lookupClass().getName());
                    }
                    return false;
                }
            }
            if (hiddenClass && !runtimeGuardEnforcementActive()) {
                // Before the full startup inventory exists, only the JDK's bytecode
                // generators are allowed to define hidden classes. This closes the
                // Mod-initialization window without rejecting ordinary LambdaMetafactory
                // output or bootstrap LambdaForms.
                if (isTrustedJdkLambdaFormDefinition(directJdkLambdaForm, lookup.lookupClass())) {
                    return false;
                }
            }
            String normalizedClassName = className == null ? null : className.replace('.', '/');
            if (!hiddenClass
                    && normalizedClassName != null
                    && PHASE8_BYTE_MUTATION_FIXTURE_CLASSES.contains(normalizedClassName)
                    && PostMixinObserverAgent.isPhase8ByteMutationRaceTarget(normalizedClassName)
                    && lookup.lookupClass().getName().equals(
                            "dev.rsfabric.phase8.Phase8DeoptimizationProbeMod")
                    && originIndex != null
                    && originIndex.permits(
                            normalizedClassName,
                            lookup.lookupClass().getClassLoader(),
                            lookup.lookupClass().getProtectionDomain(),
                            classBytes)) {
                return false;
            }
            String operation = hiddenClass ? "defineHiddenClass" : "defineClass";
            String subject = lookup.lookupClass().getName() + "." + operation + " ("
                    + classBytes.length + " bytes)";
            signalRequirement("unplanned-class-definition", subject);
            return true;
        } finally {
            lifecycleRead.unlock();
        }
    }

    /** Warms the real observer callback before startup inventories have been captured. */
    void warmClassDefinitionObserver() {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            runtimeGuardArmed.get();
            runtimeGuardArming.get();
            runtimeGuardDisarmed.get();
            runtimeGuardTerminal.get();
        } finally {
            lifecycleRead.unlock();
        }
    }

    boolean shouldRejectClassDefinition(
            MethodHandles.Lookup lookup,
            byte[] classBytes,
            int classFlags,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler) {
        return shouldRejectClassDefinition(
                lookup,
                null,
                classBytes,
                classFlags,
                directJdkLambdaForm,
                directJdkLambdaMetafactory,
                null,
                directJdkBindCaller,
                directJdkJfrEventHandler,
                false);
    }

    boolean shouldRejectClassDefinition(
            MethodHandles.Lookup lookup,
            byte[] classBytes,
            int classFlags,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            boolean directJdkBindCaller) {
        return shouldRejectClassDefinition(
                lookup,
                null,
                classBytes,
                classFlags,
                directJdkLambdaForm,
                directJdkLambdaMetafactory,
                null,
                directJdkBindCaller,
                false,
                false);
    }

    private static boolean isTrustedJdkLambdaFormDefinition(boolean directJdkLambdaForm, Class<?> hostClass) {
        return directJdkLambdaForm && hostClass.getClassLoader() == null;
    }

    private boolean isTrustedJdkLambdaMetafactoryHost(RuntimeClassOriginIndex originIndex, Class<?> hostClass) {
        return originIndex.isRecordedBootstrapHost(hostClass)
                || isTrustedJrtLambdaHost(hostClass)
                || originIndex.isVerifiedStartupInfrastructureClass(hostClass)
                || originIndex.isVerifiedFabricLoaderImplementationClass(hostClass)
                || originIndex.isTrustedFabricLambdaMetafactoryHost(hostClass)
                || isTrustedEarlyLog4jBootstrapClass(hostClass);
    }

    private boolean isTrustedEarlyLog4jBootstrapClass(Class<?> hostClass) {
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed = earlyLog4jLambdaSeed;
        return !earlyLog4jLambdaSeedClosed.get()
                && seed != null
                && seed.callerArtifactId() > 0
                && seed.originIndex().isTrustedPinnedBootstrapLoggerClass(
                        hostClass, seed.pinnedBootstrapArtifactIds(), seed.lookupModule());
    }

    private boolean isExactEarlyLog4jLambdaSeed(Class<?> callerClass, Class<?> lookupClass) {
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed = earlyLog4jLambdaSeed;
        // Both Java and native gates pass the Class identity recovered from the
        // verified direct-caller or invokedynamic stack frame.
        return !earlyLog4jLambdaSeedClosed.get()
                && seed != null
                && seed.callerArtifactId() > 0
                && (seed.permitsLambdaMetafactory(callerClass, lookupClass)
                        || seed.permitsSeededLookupSelfPair(callerClass, lookupClass)
                        || seed.permitsFormatterWarmupLambdaMetafactory(callerClass, lookupClass)
                        || seed.permitsShutdownCallbackCancellableWarmup(callerClass, lookupClass));
    }

    int beginEarlyLog4jLambdaSeedClose() {
        if (earlyLog4jLambdaSeedClosed.get()) {
            return 0;
        }
        // A write-lock upgrade would deadlock a thread-origin fallback invoked
        // under the lifecycle read lock. Fail closed and let its caller reject
        // that transition; normal setup and preLaunch hooks run outside the read lock.
        if (runtimeGuardLifecycle.getReadHoldCount() != 0) {
            return -1;
        }
        Lock lifecycleWrite = runtimeGuardLifecycle.writeLock();
        lifecycleWrite.lock();
        try {
            // Exclude new Java policy readers first. Keep the temporary origin index
            // alive until the native ClassDefiner leases have drained through their sink.
            return earlyLog4jLambdaSeedClosed.compareAndSet(false, true) ? 1 : 0;
        } finally {
            lifecycleWrite.unlock();
        }
    }

    void releaseEarlyLog4jLambdaSeedAfterNativeDrain(boolean initiated, String marker) {
        if (earlyLog4jLambdaSeed == null || runtimeGuardLifecycle.getReadHoldCount() != 0) {
            return;
        }
        Lock lifecycleWrite = runtimeGuardLifecycle.writeLock();
        lifecycleWrite.lock();
        boolean released = false;
        try {
            if (earlyLog4jLambdaSeed != null) {
                earlyLog4jLambdaSeed = null;
                released = true;
            }
        } finally {
            lifecycleWrite.unlock();
        }
        if (initiated && released) {
            System.out.println(marker);
        }
    }

    private boolean shouldRejectThreadStartUnderLifecycleRead(
            Thread thread, Runnable target, Class<?>[] callerClasses, StackFrame[] callerFrames) {
        if (runtimeGuardTerminal.get() && !runtimeGuardDisarmed.get()) {
            if (PostMixinObserverAgent.nativeModThreadOriginViolation(callerClasses, thread, target)) {
                signalRequirement("unknown-thread", thread.getName() + " from native frozen Mod class inventory");
                return true;
            }
            RuntimeClassOriginIndex originIndex = threadOriginIndex;
            if (originIndex == null || !originIndex.modOriginsCaptured()) {
                originIndex = startupOriginIndex;
            }
            String untrustedMixin = originIndex == null
                    ? firstMixinOwner(callerFrames)
                    : originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins);
            return originIndex == null
                    || !originIndex.modOriginsCaptured()
                    || untrustedMixin != null
                    || originIndex.threadStartViolation(callerClasses) != null
                    || originIndex.threadStartTargetViolation(thread.getClass(), target) != null;
        }
        if (runtimeGuardDisarmed.get()) {
            // The terminal artifact snapshot deliberately survives after the live Java
            // Mixin cache is released. Keep the append-only native method provenance
            // table in the admission path so a deep merged Mod handler cannot disappear
            // behind a trusted Minecraft caller frame at SERVER_STOPPED.
            if (PostMixinObserverAgent.nativeModThreadOriginViolation(callerClasses, thread, target)) {
                if (postStopNativeMixinStartReported.compareAndSet(false, true)) {
                    System.err.printf(
                            "RS_FABRIC_POST_STOP_NATIVE_MIXIN_THREAD_START_REJECTED name=%s%n",
                            thread.getName());
                }
                return true;
            }
            String rejectedCaller = RuntimeClassOriginIndex.firstUntrustedMixinCaller(
                    postStopArtifactOrigins, callerFrames, mixinMethodOrigins);
            if (rejectedCaller == null) {
                rejectedCaller = RuntimeClassOriginIndex.firstModOrUnknownCaller(
                        postStopArtifactOrigins, callerClasses);
            }
            String rejectedTarget = rejectedCaller == null
                    ? RuntimeClassOriginIndex.firstModOrUnknownThreadTarget(
                            postStopArtifactOrigins, thread.getClass(), target)
                    : null;
            boolean isModThread = rejectedCaller != null || rejectedTarget != null;
            if (rejectedCaller != null && postStopModCallerStartReported.compareAndSet(false, true)) {
                System.err.printf(
                        "RS_FABRIC_POST_STOP_MOD_THREAD_START_REJECTED name=%s caller=%s inventory_entries=%d%n",
                        thread.getName(),
                        rejectedCaller,
                        postStopArtifactOrigins.size());
            }
            if (rejectedTarget != null && postStopModTargetStartReported.compareAndSet(false, true)) {
                System.err.printf(
                        "RS_FABRIC_POST_STOP_MOD_THREAD_START_REJECTED name=%s target=%s inventory_entries=%d%n",
                        thread.getName(), rejectedTarget, postStopArtifactOrigins.size());
            }
            if (!isModThread
                    && postStopTrustedThreadStartReported.compareAndSet(false, true)) {
                System.out.printf(
                        "RS_FABRIC_POST_STOP_TRUSTED_THREAD_START_ALLOWED name=%s target=%s%n",
                        thread.getName(), target == null ? "none" : target.getClass().getName());
            }
            return isModThread;
        }
        if (!threadStartAdmissionEnabled()) {
            return false;
        }
        RuntimeClassOriginIndex originIndex;
        boolean provisionalOriginIndex = !runtimeGuardArmed.get();
        if (runtimeGuardArmed.get()) {
            originIndex = startupOriginIndex;
            if (originIndex == null) {
                signalRequirement("observer-failure", "armed runtime guard has no frozen startup inventory");
                return true;
            }
        } else if (PostMixinObserverAgent.nativeRuntimeGuardConfigured()
                && !provisionalModInventoryPrepared.get()) {
            // Fabric starts discovery/remap workers before its Mod inventory is
            // immutable. Capture the provisional launcher view once, then admit
            // only exact Fabric/bootstrap worker paths until Knot.init freezes the
            // complete Mod inventory immediately before preLaunch dispatch.
            originIndex = threadOriginIndex;
            try {
                if (originIndex == null) {
                    originIndex = RuntimeClassOriginIndex.captureModOrigins(instrumentation(), maximumClasses);
                } else {
                    // New Fabric classes become loaded after the launcher thread
                    // starts. Refresh the cached index; recapturing the whole
                    // system classpath on every worker start is redundant and
                    // expensive during TinyRemapper discovery.
                    originIndex.refreshModOrigins(instrumentation(), callerClasses);
                }
                threadOriginIndex = originIndex;
            } catch (RuntimeException failure) {
                signalRequirement("observer-failure", "provisional Mod thread origin inventory: "
                        + failure.getMessage());
                return true;
            }
            boolean verifiedLauncher = isVerifiedProvisionalLauncherStart(
                    originIndex, thread, target, callerClasses, callerFrames);
            boolean verifiedDiscovery = !verifiedLauncher
                    && isVerifiedProvisionalFabricLoaderStart(originIndex, thread, target, callerClasses, callerFrames);
            boolean verifiedRemapWorker = !verifiedLauncher
                    && !verifiedDiscovery
                    && isVerifiedProvisionalFabricLoaderRemapStart(
                            originIndex, thread, target, callerClasses, callerFrames);
            boolean verifiedTimerStart = !verifiedLauncher
                    && !verifiedDiscovery
                    && !verifiedRemapWorker
                    && isVerifiedProvisionalFabricLoaderTimerStart(
                            originIndex, thread, target, callerClasses, callerFrames);
            boolean verifiedLog4jStart = !verifiedLauncher
                    && !verifiedDiscovery
                    && !verifiedRemapWorker
                    && !verifiedTimerStart
                    && isVerifiedProvisionalPinnedLog4jRollFileStart(
                            originIndex, thread, target, callerFrames);
            if (verifiedLauncher || verifiedDiscovery || verifiedRemapWorker || verifiedTimerStart || verifiedLog4jStart) {
                reportProvisionalLog4jThreadStart(verifiedLog4jStart);
                return false;
            }
            signalRequirement(
                    "unknown-thread", thread.getName() + " before the frozen Fabric Mod preLaunch inventory");
            return true;
        } else {
            originIndex = threadOriginIndex;
            boolean nativeSnapshotIsFrozen = PostMixinObserverAgent.nativeRuntimeGuardConfigured()
                    && PostMixinObserverAgent.nativeModThreadOriginsFrozen();
            if (originIndex == null
                    || PostMixinObserverAgent.nativeRuntimeGuardConfigured() && !nativeSnapshotIsFrozen) {
                try {
                    // Never use a reflectively prepopulated provisional index as the
                    // source of the first native snapshot. Capture locally, freeze it,
                    // and only then publish it to the transformer.
                    originIndex = RuntimeClassOriginIndex.captureModOrigins(instrumentation(), maximumClasses);
                    if (PostMixinObserverAgent.nativeRuntimeGuardConfigured()
                            && !originIndex.refreshModOrigins(instrumentation(), callerClasses)) {
                        boolean verifiedLauncher = isVerifiedProvisionalLauncherStart(
                                originIndex, thread, target, callerClasses, callerFrames);
                        boolean verifiedDiscovery = !verifiedLauncher
                                && isVerifiedProvisionalFabricLoaderStart(
                                        originIndex, thread, target, callerClasses, callerFrames);
                        boolean verifiedRemapWorker = !verifiedLauncher
                                && !verifiedDiscovery
                                && isVerifiedProvisionalFabricLoaderRemapStart(
                                        originIndex, thread, target, callerClasses, callerFrames);
                        boolean verifiedTimerStart = !verifiedLauncher
                                && !verifiedDiscovery
                                && !verifiedRemapWorker
                                && isVerifiedProvisionalFabricLoaderTimerStart(
                                        originIndex, thread, target, callerClasses, callerFrames);
                        boolean verifiedLog4jStart = !verifiedLauncher
                                && !verifiedDiscovery
                                && !verifiedRemapWorker
                                && !verifiedTimerStart
                                && isVerifiedProvisionalPinnedLog4jRollFileStart(
                                        originIndex, thread, target, callerFrames);
                        if (verifiedLauncher || verifiedDiscovery || verifiedRemapWorker || verifiedTimerStart
                                || verifiedLog4jStart) {
                            reportProvisionalLog4jThreadStart(verifiedLog4jStart);
                            threadOriginIndex = originIndex;
                            return false;
                        }
                        signalRequirement(
                                "observer-failure", "Fabric Mod origin inventory is incomplete before thread start");
                        return true;
                    }
                    if (!PostMixinObserverAgent.freezeNativeModThreadOrigins(originIndex)) {
                        signalRequirement(
                                "observer-failure", "native Mod thread-origin authority could not be frozen");
                        return true;
                    }
                    if (!publishCompleteModThreadOrigins(originIndex)) {
                        signalRequirement(
                                "observer-failure", "complete native Mod thread-origin authority could not be frozen");
                        return true;
                    }
                } catch (RuntimeException failure) {
                    signalRequirement("observer-failure", "Mod thread origin inventory: " + failure.getMessage());
                    return true;
                }
            }
        }
        if (PostMixinObserverAgent.nativeModThreadOriginViolation(callerClasses, thread, target)) {
            signalRequirement("unknown-thread", thread.getName() + " from native frozen Mod class inventory");
            return true;
        }
        if (provisionalOriginIndex && !originIndex.modOriginsCaptured()) {
            if (PostMixinObserverAgent.nativeRuntimeGuardConfigured()) {
                signalRequirement("observer-failure", "Mod thread admission has no frozen Fabric origin inventory");
                return true;
            }
            try {
                boolean modInventoryComplete = originIndex.refreshModOrigins(instrumentation(), callerClasses);
                if (!modInventoryComplete && runtimeGuardEnforcementActive()) {
                    signalRequirement("observer-failure", "Mod origin inventory remained incomplete after server start");
                    return true;
                }
            } catch (RuntimeException failure) {
                signalRequirement("observer-failure", "Mod thread ClassLoader inventory: " + failure.getMessage());
                return true;
            }
        }
        String untrustedMixin = originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins);
        if (untrustedMixin != null) {
            signalRequirement("unknown-thread", thread.getName() + " from Mixin " + untrustedMixin);
            return true;
        }
        String untrustedCaller = originIndex.threadStartViolation(callerClasses);
        String untrustedTarget = originIndex.threadStartTargetViolation(thread.getClass(), target);
        if (untrustedCaller == null && untrustedTarget == null) {
            String trustedCaller = originIndex.trustedThreadStartCaller(callerClasses);
            if (trustedCaller != null
                    && (trustedCaller.startsWith("net.minecraft.") || trustedCaller.startsWith("net.fabricmc."))
                    && trustedThreadStartReported.compareAndSet(false, true)) {
                System.out.println("RS_FABRIC_RUNTIME_TRUSTED_THREAD_START_OBSERVED caller=" + trustedCaller);
            }
            return false;
        }
        String source = untrustedCaller == null ? "target " + untrustedTarget : "caller " + untrustedCaller;
        if (untrustedCaller != null && untrustedTarget != null) {
            source += " target " + untrustedTarget;
        }
        signalRequirement("unknown-thread", thread.getName() + " from " + source);
        return true;
    }

    private boolean isVerifiedProvisionalLauncherStart(
            RuntimeClassOriginIndex originIndex,
            Thread thread,
            Runnable target,
            Class<?>[] callerClasses,
            StackFrame[] callerFrames) {
        String callerViolation = originIndex.threadStartViolation(callerClasses);
        String targetViolation = target == null
                ? "missing"
                : originIndex.threadStartTargetViolation(thread.getClass(), target);
        String mixinViolation = originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins);
        if (originIndex.modOriginsCaptured()
                || thread.getClass() != Thread.class
                || !thread.getName().equals("rs-fabric-embedded-server")
                || target == null
                || callerViolation != null
                || targetViolation != null
                || mixinViolation != null) {
            return false;
        }
        try {
            Class<?> bridgeClass = Class.forName(
                    "dev.rsfabric.bridge.Phase4NativeEventBridge",
                    false,
                    ClassLoader.getSystemClassLoader());
            Class<?> targetClass = target.getClass();
            boolean exactBridgeCall = false;
            for (StackFrame frame : callerFrames) {
                if (frame.getDeclaringClass() == bridgeClass
                        && frame.getMethodName().equals("startFabricServer")
                        && frame.getDescriptor().equals("(Ljava/lang/String;[Ljava/lang/String;)V")) {
                    exactBridgeCall = true;
                    break;
                }
            }
            return exactBridgeCall
                    && bridgeClass.getClassLoader() == ClassLoader.getSystemClassLoader()
                    && targetClass.getNestHost() == bridgeClass
                    && targetClass.getClassLoader() == bridgeClass.getClassLoader()
                    && (provisionalLauncherThreadStartAdmitted.get() == thread
                            || provisionalLauncherThreadStartAdmitted.compareAndSet(null, thread));
        } catch (ClassNotFoundException unavailableBridge) {
            return false;
        }
    }

    boolean isVerifiedProvisionalFabricLoaderStart(
            RuntimeClassOriginIndex originIndex,
            Thread thread,
            Runnable target,
            Class<?>[] callerClasses,
            StackFrame[] callerFrames) {
        if (originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins) != null
                || !isVerifiedProvisionalLoaderClass(originIndex, thread.getClass())
                || target != null && !isVerifiedProvisionalLoaderClass(originIndex, target.getClass())) {
            return false;
        }
        boolean verifiedFabricLoaderCaller = false;
        for (Class<?> caller : callerClasses) {
            if (caller == null
                    || caller.getClassLoader() == null
                    || caller.getClassLoader() == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            Class<?> artifactCaller = caller.isHidden() ? caller.getNestHost() : caller;
            if (originIndex.isVerifiedFabricLoaderImplementationClass(artifactCaller)) {
                verifiedFabricLoaderCaller = true;
            } else if (!originIndex.isVerifiedStartupInfrastructureClass(artifactCaller)) {
                return false;
            }
        }
        boolean verifiedPoolCreation = false;
        boolean verifiedPoolWorkerLifecycle = false;
        for (StackFrame frame : callerFrames) {
            if (frame.getDeclaringClass() != java.util.concurrent.ForkJoinPool.class) {
                continue;
            }
            String method = frame.getMethodName();
            if (method.equals("createWorker")) {
                verifiedPoolCreation = true;
            } else if (method.equals("signalWork") || method.equals("scan") || method.equals("runWorker")) {
                verifiedPoolWorkerLifecycle = true;
            }
        }
        if (!java.util.concurrent.ForkJoinWorkerThread.class.isAssignableFrom(thread.getClass())) {
            return false;
        }
        java.util.concurrent.ForkJoinPool workerPool =
                ((java.util.concurrent.ForkJoinWorkerThread) thread).getPool();
        if (workerPool == null || !verifiedPoolCreation) {
            return false;
        }
        java.util.concurrent.ForkJoinPool provisionalPool = provisionalFabricLoaderPool.get();
        if (verifiedFabricLoaderCaller) {
            return provisionalPool == workerPool || provisionalFabricLoaderPool.compareAndSet(null, workerPool);
        }
        return provisionalPool == workerPool && verifiedPoolWorkerLifecycle;
    }

    boolean isVerifiedProvisionalFabricLoaderTimerStart(
            RuntimeClassOriginIndex originIndex,
            Thread thread,
            Runnable target,
            Class<?>[] callerClasses,
            StackFrame[] callerFrames) {
        if (originIndex == null
                || target != null
                || !isFabricModResolutionTimerThread(thread)
                || originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins) != null) {
            return false;
        }

        for (Class<?> caller : callerClasses) {
            if (caller == null
                    || caller.getClassLoader() == null
                    || caller.getClassLoader() == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            Class<?> artifactCaller = caller.isHidden() ? caller.getNestHost() : caller;
            if (artifactCaller.isHidden()) {
                return false;
            }
            if (!originIndex.isVerifiedFabricLoaderImplementationClass(artifactCaller)
                    && !originIndex.isVerifiedStartupInfrastructureClass(artifactCaller)) {
                return false;
            }
        }

        int solverIndex = -1;
        ProvisionalStackFrame solverFrame = FABRIC_MOD_RESOLUTION_TIMER_FRAMES.get(0);
        for (int index = 0; index < callerFrames.length; ++index) {
            if (!matchesFabricLoaderFrame(originIndex, callerFrames[index], solverFrame)) {
                continue;
            }
            if (solverIndex != -1) {
                return false;
            }
            solverIndex = index;
        }
        if (solverIndex < 5 || solverIndex + FABRIC_MOD_RESOLUTION_TIMER_FRAMES.size() > callerFrames.length) {
            return false;
        }

        if (!matchesFabricLoaderChain(originIndex, callerFrames, solverIndex)) {
            return false;
        }

        boolean nativeThreadStartGate = solverIndex >= 5
                && matchesExactFrame(
                        callerFrames[solverIndex - 5],
                        PostMixinClassFileTransformer.class,
                        "nativeShouldRejectThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)Z")
                && matchesExactFrame(callerFrames[solverIndex - 4], Thread.class, "start0", "()V")
                && matchesExactFrame(callerFrames[solverIndex - 3], Thread.class, "start", "()V")
                && matchesTimerConstructors(callerFrames, solverIndex);
        boolean bootstrapThreadStartGate = solverIndex >= 7
                && matchesExactFrame(
                        callerFrames[solverIndex - 7],
                        PostMixinObserverAgent.class,
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V")
                && isBootstrapHiddenLambdaFormFrame(
                        callerFrames[solverIndex - 6],
                        "java.lang.invoke.LambdaForm$DMH",
                        "invokeStatic",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                && isBootstrapHiddenLambdaFormFrame(
                        callerFrames[solverIndex - 5],
                        "java.lang.invoke.LambdaForm$MH",
                        "invokeExact_MT",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                && isExactBootstrapFrame(
                        callerFrames[solverIndex - 4],
                        RUNTIME_THREAD_START_GATE_CLASS,
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V")
                && matchesExactFrame(callerFrames[solverIndex - 3], Thread.class, "start", "()V")
                && matchesTimerConstructors(callerFrames, solverIndex);
        return nativeThreadStartGate || bootstrapThreadStartGate;
    }

    boolean isVerifiedProvisionalPinnedLog4jRollFileStart(
            RuntimeClassOriginIndex originIndex,
            Thread thread,
            Runnable target,
            StackFrame[] callerFrames) {
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed = earlyLog4jLambdaSeed;
        if (originIndex == null
                || seed == null
                || earlyLog4jLambdaSeedClosed.get()
                || seed.callerArtifactId() <= 0
                || thread == null
                || !isExactThreadPoolExecutorWorker(target)
                || callerFrames == null
                || originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins) != null) {
            return false;
        }

        RuntimeClassOriginIndex loggerIndex = seed.originIndex();
        Set<Long> loggerArtifactIds = seed.pinnedBootstrapArtifactIds();
        if (!thread.getClass().getName().equals(PINNED_LOG4J_THREAD_CLASS)
                || !loggerIndex.isTrustedPinnedBootstrapLoggerClass(
                        thread.getClass(), loggerArtifactIds, seed.lookupModule())) {
            return false;
        }

        int executorIndex = -1;
        for (int index = 0; index < callerFrames.length; ++index) {
            if (!matchesExactFrame(
                    callerFrames[index],
                    java.util.concurrent.ThreadPoolExecutor.class,
                    "execute",
                    "(Ljava/lang/Runnable;)V")) {
                continue;
            }
            if (executorIndex != -1) {
                return false;
            }
            executorIndex = index;
        }
        if (executorIndex < 4
                || executorIndex + PROVISIONAL_LOG4J_ROLLFILE_FRAMES.size() >= callerFrames.length) {
            return false;
        }

        boolean nativeThreadStartGate = executorIndex >= 4
                && matchesExactFrame(
                        callerFrames[executorIndex - 4],
                        PostMixinClassFileTransformer.class,
                        "nativeShouldRejectThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)Z")
                && matchesExactFrame(callerFrames[executorIndex - 3], Thread.class, "start0", "()V")
                && matchesExactFrame(callerFrames[executorIndex - 2], Thread.class, "start", "()V");
        boolean bootstrapThreadStartGate = executorIndex >= 6
                && matchesExactFrame(
                        callerFrames[executorIndex - 6],
                        PostMixinObserverAgent.class,
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V")
                && isBootstrapHiddenLambdaFormFrame(
                        callerFrames[executorIndex - 5],
                        "java.lang.invoke.LambdaForm$DMH",
                        "invokeStatic",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                && isBootstrapHiddenLambdaFormFrame(
                        callerFrames[executorIndex - 4],
                        "java.lang.invoke.LambdaForm$MH",
                        "invokeExact_MT",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                && isExactBootstrapFrame(
                        callerFrames[executorIndex - 3],
                        RUNTIME_THREAD_START_GATE_CLASS,
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V")
                && matchesExactFrame(callerFrames[executorIndex - 2], Thread.class, "start", "()V");
        if ((!nativeThreadStartGate && !bootstrapThreadStartGate)
                || !matchesExactFrame(
                        callerFrames[executorIndex - 1],
                        java.util.concurrent.ThreadPoolExecutor.class,
                        "addWorker",
                        "(Ljava/lang/Runnable;Z)Z")) {
            return false;
        }

        for (int offset = 0; offset < PROVISIONAL_LOG4J_ROLLFILE_FRAMES.size(); ++offset) {
            if (!matchesPinnedProvisionalLog4jFrame(
                    loggerIndex,
                    loggerArtifactIds,
                    seed.lookupModule(),
                    callerFrames[executorIndex + 1 + offset],
                    PROVISIONAL_LOG4J_ROLLFILE_FRAMES.get(offset))) {
                return false;
            }
        }

        int logInitIndex = -1;
        int setupIndex = -1;
        for (int index = executorIndex + 1 + PROVISIONAL_LOG4J_ROLLFILE_FRAMES.size();
                index < callerFrames.length;
                ++index) {
            StackFrame frame = callerFrames[index];
            Class<?> owner = frame.getDeclaringClass();
            if (owner.getName().equals("net.fabricmc.loader.impl.util.log.Log")
                    && frame.getMethodName().equals("init")
                    && frame.getDescriptor().equals(FABRIC_LOG_INIT_DESCRIPTOR)) {
                if (logInitIndex != -1 || !isVerifiedProvisionalFabricLoaderClass(originIndex, loggerIndex, owner)) {
                    return false;
                }
                logInitIndex = index;
            }
            if (isExactFabricEarlyLambdaInventoryCallsite(frame)) {
                if (setupIndex != -1 || !isVerifiedProvisionalFabricLoaderClass(originIndex, loggerIndex, owner)) {
                    return false;
                }
                setupIndex = index;
            }
        }
        if (logInitIndex < executorIndex + 1 + PROVISIONAL_LOG4J_ROLLFILE_FRAMES.size()
                || setupIndex <= logInitIndex
                || !isExactFabricLoggerStartupFrameChain(callerFrames, logInitIndex, setupIndex)) {
            return false;
        }

        // Check every application frame, including callers beyond setupLogHandler.
        // Only the pinned logger, authenticated Loader identities, and the bridge
        // recorded by the startup index can participate in this provisional permit.
        for (int index = executorIndex + 1; index < callerFrames.length; ++index) {
            Class<?> owner = callerFrames[index].getDeclaringClass();
            ClassLoader loader = owner.getClassLoader();
            if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            if (owner.isHidden() && isVerifiedEmbeddedLaunchBridgeLambda(originIndex, owner)) {
                continue;
            }
            if (!loggerIndex.isTrustedPinnedBootstrapLoggerClass(owner, loggerArtifactIds, seed.lookupModule())
                    && !isVerifiedProvisionalFabricLoaderClass(originIndex, loggerIndex, owner)
                    && !originIndex.isVerifiedStartupInfrastructureClass(owner)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isVerifiedProvisionalFabricLoaderClass(
            RuntimeClassOriginIndex startupIndex,
            RuntimeClassOriginIndex seedIndex,
            Class<?> candidate) {
        return candidate != null
                && ((startupIndex != null && startupIndex.isVerifiedFabricLoaderImplementationClass(candidate))
                        || (seedIndex != null
                                && (seedIndex.isVerifiedFabricLoaderImplementationClass(candidate)
                                        || seedIndex.isVerifiedResolvedPinnedFabricLoaderImplementationClass(
                                                candidate))));
    }

    static boolean isExactFabricLoggerStartupFrameChain(
            StackFrame[] frames, int logInitIndex, int setupIndex) {
        if (frames == null
                || logInitIndex < 0
                || setupIndex != logInitIndex + 1
                || setupIndex + 4 >= frames.length) {
            return false;
        }
        StackFrame logInit = frames[logInitIndex];
        StackFrame setup = frames[setupIndex];
        StackFrame initialize = frames[setupIndex + 1];
        StackFrame knotInit = frames[setupIndex + 2];
        StackFrame knotLaunch = frames[setupIndex + 3];
        StackFrame knotServerMain = frames[setupIndex + 4];
        Class<?> providerClass = setup.getDeclaringClass();
        Class<?> knotClass = knotInit.getDeclaringClass();
        return logInit.getDeclaringClass().getName().equals("net.fabricmc.loader.impl.util.log.Log")
                && logInit.getClassName().equals("net.fabricmc.loader.impl.util.log.Log")
                && logInit.getMethodName().equals("init")
                && logInit.getDescriptor().equals(FABRIC_LOG_INIT_DESCRIPTOR)
                && isExactFabricEarlyLambdaInventoryCallsite(setup)
                && initialize.getDeclaringClass() == providerClass
                && initialize.getClassName().equals(FABRIC_MINECRAFT_GAME_PROVIDER_BINARY_NAME)
                && isExactFabricGameProviderInitializeCallsite(initialize)
                && knotInit.getDeclaringClass().getName().equals(FABRIC_KNOT_CLASS_NAME.replace('/', '.'))
                && knotInit.getClassName().equals(FABRIC_KNOT_CLASS_NAME.replace('/', '.'))
                && knotInit.getMethodName().equals("init")
                && knotInit.getDescriptor().equals(FABRIC_KNOT_INIT_DESCRIPTOR)
                && knotLaunch.getDeclaringClass() == knotClass
                && knotLaunch.getClassName().equals(FABRIC_KNOT_CLASS_NAME.replace('/', '.'))
                && knotLaunch.getMethodName().equals("launch")
                && knotLaunch.getDescriptor().equals(FABRIC_KNOT_LAUNCH_DESCRIPTOR)
                && knotServerMain.getDeclaringClass().getName().equals(FABRIC_KNOT_SERVER_CLASS_NAME.replace('/', '.'))
                && knotServerMain.getClassName().equals(knotServerMain.getDeclaringClass().getName())
                && knotServerMain.getMethodName().equals("main")
                && knotServerMain.getDescriptor().equals(FABRIC_KNOT_SERVER_MAIN_DESCRIPTOR)
                && providerClass.getClassLoader() == knotClass.getClassLoader()
                && knotClass.getClassLoader() == knotServerMain.getDeclaringClass().getClassLoader()
                && providerClass.getModule() == knotClass.getModule()
                && knotClass.getModule() == knotServerMain.getDeclaringClass().getModule();
    }

    private static boolean isVerifiedEmbeddedLaunchBridgeLambda(
            RuntimeClassOriginIndex originIndex, Class<?> candidate) {
        if (candidate == null || !candidate.isHidden()) {
            return false;
        }
        Class<?> bridge = candidate.getNestHost();
        return bridge.getName().equals(PHASE4_NATIVE_EVENT_BRIDGE_CLASS)
                && candidate.getClassLoader() == bridge.getClassLoader()
                && candidate.getModule() == bridge.getModule()
                && originIndex.isVerifiedStartupInfrastructureClass(bridge);
    }

    private static boolean isExactThreadPoolExecutorWorker(Runnable target) {
        if (target == null || !THREAD_POOL_EXECUTOR_WORKER_CLASS.equals(target.getClass().getName())) {
            return false;
        }
        try {
            return target.getClass() == Class.forName(THREAD_POOL_EXECUTOR_WORKER_CLASS, false, null);
        } catch (ClassNotFoundException unavailableJdkWorker) {
            return false;
        }
    }

    private static boolean matchesPinnedProvisionalLog4jFrame(
            RuntimeClassOriginIndex originIndex,
            Set<Long> artifactIds,
            Module expectedModule,
            StackFrame frame,
            ProvisionalStackFrame expected) {
        Class<?> owner = frame.getDeclaringClass();
        return owner.getName().equals(expected.className())
                && frame.getClassName().equals(expected.className())
                && frame.getMethodName().equals(expected.methodName())
                && frame.getDescriptor().equals(expected.descriptor())
                && originIndex.isTrustedPinnedBootstrapLoggerClass(owner, artifactIds, expectedModule);
    }

    private void reportProvisionalLog4jThreadStart(boolean verified) {
        if (verified && provisionalLog4jThreadStartReported.compareAndSet(false, true)) {
            System.out.println("RS_FABRIC_PROVISIONAL_PINNED_LOG4J_ROLLFILE_THREAD_START_ALLOWED");
        }
    }

    boolean isVerifiedProvisionalFabricLoaderRemapStart(
            RuntimeClassOriginIndex originIndex,
            Thread thread,
            Runnable target,
            Class<?>[] callerClasses,
            StackFrame[] callerFrames) {
        if (originIndex == null
                || thread == null
                || thread.getClass() != Thread.class
                || !isFabricLoaderRemapWorkerName(thread.getName())
                || !isFabricLoaderRemapWorkerTarget(target)
                || originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins) != null) {
            return false;
        }

        for (Class<?> caller : callerClasses) {
            if (caller == null
                    || caller.getClassLoader() == null
                    || caller.getClassLoader() == ClassLoader.getPlatformClassLoader()) {
                continue;
            }
            Class<?> artifactCaller = caller.isHidden() ? caller.getNestHost() : caller;
            if (artifactCaller.isHidden()) {
                return false;
            }
            boolean fabricLoaderClass = originIndex.isVerifiedFabricLoaderImplementationClass(artifactCaller);
            boolean startupInfrastructureClass = originIndex.isVerifiedStartupInfrastructureClass(artifactCaller);
            if (!fabricLoaderClass && !startupInfrastructureClass) {
                return false;
            }
        }

        int visitFileIndex = -1;
        ProvisionalStackFrame visitFileFrame = FABRIC_MOD_REMAPPER_FRAMES.get(0);
        for (int index = 0; index < callerFrames.length; ++index) {
            if (!matchesFabricLoaderFrame(originIndex, callerFrames[index], visitFileFrame)) {
                continue;
            }
            if (visitFileIndex != -1) {
                return false;
            }
            visitFileIndex = index;
        }
        if (visitFileIndex < 7
                || visitFileIndex + FABRIC_MOD_REMAPPER_FRAMES.size() > callerFrames.length) {
            return false;
        }

        boolean bootstrapGatePrefix = visitFileIndex >= 9
                && matchesExactFrame(
                        callerFrames[visitFileIndex - 9],
                        PostMixinObserverAgent.class,
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V")
                && isBootstrapHiddenLambdaFormFrame(
                        callerFrames[visitFileIndex - 8],
                        "java.lang.invoke.LambdaForm$DMH",
                        "invokeStatic",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                && isBootstrapHiddenLambdaFormFrame(
                        callerFrames[visitFileIndex - 7],
                        "java.lang.invoke.LambdaForm$MH",
                        "invokeExact_MT",
                        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V")
                && isExactBootstrapFrame(
                        callerFrames[visitFileIndex - 6],
                        RUNTIME_THREAD_START_GATE_CLASS,
                        "beforeThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)V");
        boolean nativeGatePrefix = matchesExactFrame(
                        callerFrames[visitFileIndex - 7],
                        PostMixinClassFileTransformer.class,
                        "nativeShouldRejectThreadStart",
                        "(Ljava/lang/Thread;Ljava/lang/Runnable;)Z")
                && matchesExactFrame(callerFrames[visitFileIndex - 6], Thread.class, "start0", "()V");
        boolean exactExecutorFrames = matchesExactFrame(
                        callerFrames[visitFileIndex - 5], Thread.class, "start", "()V")
                && matchesExactFrame(
                        callerFrames[visitFileIndex - 4],
                        java.util.concurrent.ThreadPoolExecutor.class,
                        "addWorker",
                        "(Ljava/lang/Runnable;Z)Z")
                && matchesExactFrame(
                        callerFrames[visitFileIndex - 3],
                        java.util.concurrent.ThreadPoolExecutor.class,
                        "execute",
                        "(Ljava/lang/Runnable;)V")
                && matchesExactFrame(
                        callerFrames[visitFileIndex - 2],
                        java.util.concurrent.CompletableFuture.class,
                        "asyncSupplyStage",
                        "(Ljava/util/concurrent/Executor;Ljava/util/function/Supplier;)"
                                + "Ljava/util/concurrent/CompletableFuture;")
                && matchesExactFrame(
                        callerFrames[visitFileIndex - 1],
                        java.util.concurrent.CompletableFuture.class,
                        "supplyAsync",
                        "(Ljava/util/function/Supplier;Ljava/util/concurrent/Executor;)"
                                + "Ljava/util/concurrent/CompletableFuture;");
        boolean exactLoaderChain = matchesFabricLoaderChain(
                originIndex, callerFrames, visitFileIndex, FABRIC_MOD_REMAPPER_FRAMES);
        return (bootstrapGatePrefix || nativeGatePrefix) && exactExecutorFrames && exactLoaderChain;
    }

    private static boolean isFabricLoaderRemapWorkerName(String name) {
        if (name == null || !name.startsWith("pool-")) {
            return false;
        }
        int threadMarker = name.indexOf("-thread-", "pool-".length());
        return threadMarker > "pool-".length()
                && threadMarker + "-thread-".length() < name.length()
                && isPositiveDecimal(name, "pool-".length(), threadMarker)
                && isPositiveDecimal(name, threadMarker + "-thread-".length(), name.length());
    }

    private static boolean isPositiveDecimal(String value, int start, int end) {
        if (start >= end || value.charAt(start) < '1' || value.charAt(start) > '9') {
            return false;
        }
        for (int index = start + 1; index < end; ++index) {
            char character = value.charAt(index);
            if (character < '0' || character > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isFabricLoaderRemapWorkerTarget(Runnable target) {
        return target != null
                && target.getClass().getName().equals(THREAD_POOL_EXECUTOR_WORKER_CLASS)
                && target.getClass().getClassLoader() == null
                && target.getClass().getModule() == java.util.concurrent.ThreadPoolExecutor.class.getModule();
    }

    private static boolean matchesTimerConstructors(StackFrame[] frames, int solverIndex) {
        return solverIndex >= 2
                && matchesExactFrame(
                        frames[solverIndex - 2],
                        java.util.Timer.class,
                        "<init>",
                        "(Ljava/lang/String;Z)V")
                && matchesExactFrame(frames[solverIndex - 1], java.util.Timer.class, "<init>", "(Z)V");
    }

    private static boolean matchesFabricLoaderChain(
            RuntimeClassOriginIndex originIndex, StackFrame[] frames, int startIndex) {
        return matchesFabricLoaderChain(originIndex, frames, startIndex, FABRIC_MOD_RESOLUTION_TIMER_FRAMES);
    }

    private static boolean matchesFabricLoaderChain(
            RuntimeClassOriginIndex originIndex,
            StackFrame[] frames,
            int startIndex,
            List<ProvisionalStackFrame> expectedFrames) {
        for (int index = 0; index < expectedFrames.size(); ++index) {
            if (!matchesProvisionalStackFrame(
                    originIndex, frames[startIndex + index], expectedFrames.get(index))) {
                return false;
            }
        }
        return true;
    }

    static boolean matchesProvisionalStackFrame(
            RuntimeClassOriginIndex originIndex, StackFrame frame, ProvisionalStackFrame expected) {
        if (expected.className().equals(java.nio.file.Files.class.getName())) {
            return matchesExactFrame(frame, java.nio.file.Files.class, expected.methodName(), expected.descriptor());
        }
        return matchesFabricLoaderFrame(originIndex, frame, expected);
    }

    private static boolean matchesFabricLoaderFrame(
            RuntimeClassOriginIndex originIndex, StackFrame frame, ProvisionalStackFrame expected) {
        Class<?> declaringClass = frame.getDeclaringClass();
        return declaringClass.getName().equals(expected.className())
                && frame.getClassName().equals(expected.className())
                && frame.getMethodName().equals(expected.methodName())
                && frame.getDescriptor().equals(expected.descriptor())
                && originIndex.isVerifiedFabricLoaderImplementationClass(declaringClass);
    }

    private static boolean matchesExactFrame(
            StackFrame frame, Class<?> declaringClass, String methodName, String descriptor) {
        return frame.getDeclaringClass() == declaringClass
                && frame.getMethodName().equals(methodName)
                && frame.getDescriptor().equals(descriptor);
    }

    private static boolean isExactBootstrapFrame(
            StackFrame frame, String className, String methodName, String descriptor) {
        Class<?> declaringClass = frame.getDeclaringClass();
        return declaringClass.getClassLoader() == null
                && declaringClass.getName().equals(className)
                && frame.getClassName().equals(className)
                && frame.getMethodName().equals(methodName)
                && frame.getDescriptor().equals(descriptor);
    }

    private static boolean isBootstrapHiddenLambdaFormFrame(
            StackFrame frame, String hostName, String methodName, String descriptor) {
        Class<?> adapter = frame.getDeclaringClass();
        String dynamicPrefix = hostName + "/0x";
        String runtimeName = adapter.getName();
        if (!adapter.isHidden()
                || adapter.getClassLoader() != null
                || adapter.getModule() != Object.class.getModule()
                || adapter.getNestHost() != adapter
                || !runtimeName.startsWith(dynamicPrefix)
                || !frame.getClassName().equals(runtimeName)
                || !frame.getMethodName().equals(methodName)
                || !frame.getDescriptor().equals(descriptor)) {
            return false;
        }
        String identity = runtimeName.substring(dynamicPrefix.length());
        if (identity.length() != 16) {
            return false;
        }
        for (int index = 0; index < identity.length(); ++index) {
            char character = identity.charAt(index);
            if (!((character >= '0' && character <= '9') || (character >= 'a' && character <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isFabricModResolutionTimerThread(Thread thread) {
        if (thread == null
                || !thread.getClass().getName().equals("java.util.TimerThread")
                || thread.getClass().getClassLoader() != null
                || thread.getClass().getModule() != java.util.Timer.class.getModule()) {
            return false;
        }
        String name = thread.getName();
        if (!name.startsWith("Timer-") || name.length() == "Timer-".length()) {
            return false;
        }
        for (int index = "Timer-".length(); index < name.length(); ++index) {
            char character = name.charAt(index);
            if (character < '0' || character > '9') {
                return false;
            }
        }
        return true;
    }

    synchronized boolean publishCompleteModThreadOrigins(RuntimeClassOriginIndex originIndex) {
        if (originIndex == null || !originIndex.modOriginsCaptured()
                || !PostMixinObserverAgent.freezeNativeModThreadOrigins(originIndex)) {
            return false;
        }
        provisionalLauncherThreadStartAdmitted.set(null);
        provisionalFabricLoaderPool.set(null);
        threadOriginIndex = originIndex;
        if (threadOriginIndexReported.compareAndSet(false, true)) {
            System.out.println("RS_FABRIC_RUNTIME_THREAD_ORIGIN_INDEX_READY " + originIndex.summary());
        }
        return true;
    }

    private static boolean isVerifiedProvisionalLoaderClass(
            RuntimeClassOriginIndex originIndex, Class<?> candidate) {
        ClassLoader loader = candidate.getClassLoader();
        if (loader == null || loader == ClassLoader.getPlatformClassLoader()) {
            return true;
        }
        Class<?> artifactClass = candidate.isHidden() ? candidate.getNestHost() : candidate;
        return originIndex.isVerifiedStartupInfrastructureClass(artifactClass)
                || originIndex.isVerifiedFabricLoaderImplementationClass(artifactClass);
    }

    String untrustedMixinCaller(StackFrame[] callerFrames) {
        if (!runtimeGuardEnabled) {
            return null;
        }
        if (runtimeGuardDisarmed.get()) {
            return RuntimeClassOriginIndex.firstUntrustedMixinCaller(
                    postStopArtifactOrigins, callerFrames, mixinMethodOrigins);
        }
        RuntimeClassOriginIndex originIndex = mixinProvenanceOriginIndex();
        return originIndex == null
                ? firstMixinOwner(callerFrames)
                : originIndex.untrustedMixinCaller(callerFrames, mixinMethodOrigins);
    }

    private String firstMixinOwner(StackFrame[] callerFrames) {
        for (StackFrame frame : callerFrames) {
            String mixinClass = mixinMethodOrigins.owner(frame);
            if (mixinClass != null) {
                return mixinClass;
            }
        }
        return null;
    }

    private static Instrumentation instrumentation() {
        Instrumentation active = PostMixinObserverAgent.instrumentation();
        if (active == null) {
            throw new IllegalStateException("runtime Thread.start guard lost its Instrumentation handle");
        }
        return active;
    }

    boolean signalObserverFailure(String subject) {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            return signalRequirement("observer-failure", subject);
        } finally {
            lifecycleRead.unlock();
        }
    }

    boolean signalNativeClassDefinitionViolation(String subject) {
        Lock lifecycleRead = runtimeGuardLifecycle.readLock();
        lifecycleRead.lock();
        try {
            return signalRequirement("unplanned-class-definition", subject);
        } finally {
            lifecycleRead.unlock();
        }
    }

    private boolean signalRequirement(String kind, String subject) {
        if (runtimeGuardTerminal.get() || runtimeGuardDisarmed.get()) {
            return false;
        }
        if (!runtimeViolationSignalled.compareAndSet(false, true)) {
            return false;
        }
        System.setProperty("rsfabric.runtime.unsafe", "true");
        runtimeViolationSink.accept(kind, subject);
        return true;
    }

    private static byte[] instrumentFabricLifecycleFanout(byte[] classfileBuffer) {
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!reader.getClassName().equals(FABRIC_LIFECYCLE_EVENTS_CLASS_NAME)) {
                throw new IllegalStateException("lifecycle gate received an unexpected class file");
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            AtomicInteger startedMethods = new AtomicInteger();
            AtomicInteger stoppedMethods = new AtomicInteger();
            AtomicInteger startedReturns = new AtomicInteger();
            AtomicInteger stoppedReturns = new AtomicInteger();
            AtomicInteger startedListenerCalls = new AtomicInteger();
            AtomicInteger stoppedListenerCalls = new AtomicInteger();
            AtomicBoolean bridgeDispatcherNameCollision = new AtomicBoolean();
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access,
                        String name,
                        String descriptor,
                        String signature,
                        String[] exceptions) {
                    if (name.equals(FABRIC_LIFECYCLE_BRIDGE_METHOD)) {
                        bridgeDispatcherNameCollision.set(true);
                    }
                    boolean starting = name.equals("lambda$static$2");
                    boolean stopping = name.equals("lambda$static$6");
                    if (!starting && !stopping) {
                        return super.visitMethod(access, name, descriptor, signature, exceptions);
                    }
                    String expectedDescriptor = starting
                            ? FABRIC_SERVER_STARTED_FANOUT_DESCRIPTOR
                            : FABRIC_SERVER_STOPPED_FANOUT_DESCRIPTOR;
                    if ((access & Opcodes.ACC_STATIC) == 0 || !descriptor.equals(expectedDescriptor)) {
                        throw new IllegalStateException("Fabric lifecycle fanout signature changed: " + name
                                + descriptor);
                    }
                    if (starting) {
                        startedMethods.incrementAndGet();
                    } else {
                        stoppedMethods.incrementAndGet();
                    }
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            visitInsn(Opcodes.ACONST_NULL);
                            visitVarInsn(Opcodes.ALOAD, 1);
                            visitLdcInsn("authorizeFabricLifecycleFanout");
                            visitInsn(starting ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                            visitMethodInsn(Opcodes.INVOKESTATIC,
                                    FABRIC_LIFECYCLE_EVENTS_CLASS_NAME,
                                    FABRIC_LIFECYCLE_BRIDGE_METHOD,
                                    FABRIC_LIFECYCLE_BRIDGE_METHOD_DESCRIPTOR,
                                    false);
                        }

                        @Override
                        public void visitMethodInsn(
                                int opcode, String owner, String methodName, String methodDescriptor,
                                boolean isInterface) {
                            String listener = starting
                                    ? FABRIC_SERVER_STARTED_LISTENER
                                    : FABRIC_SERVER_STOPPED_LISTENER;
                            String callback = starting ? "onServerStarted" : "onServerStopped";
                            if (opcode == Opcodes.INVOKEINTERFACE
                                    && owner.equals(listener)
                                    && methodName.equals(callback)
                                    && methodDescriptor.equals(FABRIC_LIFECYCLE_LISTENER_METHOD_DESCRIPTOR)) {
                                if (starting) {
                                    startedListenerCalls.incrementAndGet();
                                } else {
                                    stoppedListenerCalls.incrementAndGet();
                                }
                                // The listener receiver and server argument are already on the operand
                                // stack. Verify the exact argument after all Mixins have run, then leave
                                // the original receiver/argument pair for Fabric's invocation.
                                // Duplicate the listener receiver and server argument for the
                                // reflection bridge, leaving Fabric's original pair untouched.
                                visitInsn(Opcodes.DUP2);
                                visitLdcInsn("verifyFabricLifecycleSubscriberServer");
                                visitInsn(starting ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        FABRIC_LIFECYCLE_EVENTS_CLASS_NAME,
                                        FABRIC_LIFECYCLE_BRIDGE_METHOD,
                                        FABRIC_LIFECYCLE_BRIDGE_METHOD_DESCRIPTOR,
                                        false);
                            }
                            super.visitMethodInsn(opcode, owner, methodName, methodDescriptor, isInterface);
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                if (starting) {
                                    startedReturns.incrementAndGet();
                                } else {
                                    stoppedReturns.incrementAndGet();
                                }
                                visitInsn(Opcodes.ACONST_NULL);
                                visitVarInsn(Opcodes.ALOAD, 1);
                                visitLdcInsn("completeFabricLifecycleFanout");
                                visitInsn(starting ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        FABRIC_LIFECYCLE_EVENTS_CLASS_NAME,
                                        FABRIC_LIFECYCLE_BRIDGE_METHOD,
                                        FABRIC_LIFECYCLE_BRIDGE_METHOD_DESCRIPTOR,
                                        false);
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    emitSystemLoadedLifecycleBridgeDispatcher(
                            cv, FABRIC_LIFECYCLE_BRIDGE_METHOD);
                    super.visitEnd();
                }
            };
            reader.accept(visitor, 0);
            if (startedMethods.get() != 1 || stoppedMethods.get() != 1
                    || startedReturns.get() < 1 || stoppedReturns.get() < 1
                    || startedListenerCalls.get() != 1 || stoppedListenerCalls.get() != 1
                    || bridgeDispatcherNameCollision.get()) {
                throw new IllegalStateException("Fabric lifecycle fanout methods were not uniquely instrumented: "
                        + "started=" + startedMethods.get() + "/" + startedReturns.get()
                        + " listeners=" + startedListenerCalls.get()
                        + " stopped=" + stoppedMethods.get() + "/" + stoppedReturns.get()
                        + " listeners=" + stoppedListenerCalls.get());
            }
            return writer.toByteArray();
        } catch (RuntimeException error) {
            throw new IllegalStateException("could not instrument Fabric lifecycle fanout", error);
        }
    }

    static byte[] instrumentFabricPreLaunchInventoryCapture(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!reader.getClassName().equals(FABRIC_KNOT_CLASS_NAME)) {
            throw new IllegalStateException("preLaunch inventory hook received an unexpected class file");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        AtomicInteger knotInitMethods = new AtomicInteger();
        AtomicInteger preLaunchEntrypointCalls = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("init") || !descriptor.equals(FABRIC_KNOT_INIT_DESCRIPTOR)) {
                    return method;
                }
                if ((access & Opcodes.ACC_STATIC) != 0 || knotInitMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException("Fabric Knot.init method is not unique and instance-bound");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    private boolean preLaunchEntrypointNameSeen;

                    @Override
                    public void visitLdcInsn(Object value) {
                        if ("preLaunch".equals(value)) {
                            preLaunchEntrypointNameSeen = true;
                        }
                        super.visitLdcInsn(value);
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String callDescriptor, boolean isInterface) {
                        boolean preLaunchCall = opcode == Opcodes.INVOKEVIRTUAL
                                && preLaunchEntrypointNameSeen
                                && owner.equals(FABRIC_KNOT_PRE_LAUNCH_ENTRYPOINT_OWNER)
                                && methodName.equals(FABRIC_KNOT_PRE_LAUNCH_ENTRYPOINT_METHOD)
                                && callDescriptor.equals(FABRIC_KNOT_PRE_LAUNCH_ENTRYPOINT_DESCRIPTOR);
                        if (preLaunchCall) {
                            preLaunchEntrypointCalls.incrementAndGet();
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    FABRIC_PRE_LAUNCH_INVENTORY_HOOK_CLASS,
                                    FABRIC_PRE_LAUNCH_INVENTORY_HOOK_METHOD,
                                    FABRIC_PRE_LAUNCH_INVENTORY_HOOK_DESCRIPTOR,
                                    false);
                        }
                        super.visitMethodInsn(opcode, owner, methodName, callDescriptor, isInterface);
                    }

                    @Override
                    public void visitEnd() {
                        if (preLaunchEntrypointCalls.get() != 1) {
                            throw new IllegalStateException(
                                    "Fabric Knot.init preLaunch entrypoint callsite is not unique");
                        }
                        super.visitEnd();
                    }
                };
            }
        }, 0);
        if (knotInitMethods.get() != 1 || preLaunchEntrypointCalls.get() != 1) {
            throw new IllegalStateException("Fabric Knot preLaunch inventory boundary changed: init="
                    + knotInitMethods.get() + " calls=" + preLaunchEntrypointCalls.get());
        }
        return writer.toByteArray();
    }

    static byte[] instrumentFabricEarlyLambdaPairCapture(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!reader.getClassName().equals(FABRIC_MINECRAFT_GAME_PROVIDER_CLASS_NAME)) {
            throw new IllegalStateException("early lambda inventory hook received an unexpected class file");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        AtomicInteger logHandlerMethods = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("setupLogHandler")
                        || !descriptor.equals(FABRIC_GAME_PROVIDER_LOG_HANDLER_DESCRIPTOR)) {
                    return method;
                }
                if ((access & Opcodes.ACC_STATIC) != 0 || logHandlerMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException("Fabric MinecraftGameProvider.setupLogHandler is not unique");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    private final AtomicInteger normalReturns = new AtomicInteger();

                    @Override
                    public void visitCode() {
                        super.visitCode();
                        // At method entry both arguments are live; later StackMap frames intentionally
                        // discard unused locals, so the hook must not depend on `this` or a late local.
                        visitVarInsn(Opcodes.ALOAD, 1);
                        visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_CLASS,
                                FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_METHOD,
                                FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_DESCRIPTOR,
                                false);
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            normalReturns.incrementAndGet();
                            visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    FABRIC_EARLY_LAMBDA_INVENTORY_HOOK_CLASS,
                                    FABRIC_EARLY_LAMBDA_SEED_CLOSE_HOOK_METHOD,
                                    FABRIC_EARLY_LAMBDA_SEED_CLOSE_HOOK_DESCRIPTOR,
                                    false);
                        }
                        super.visitInsn(opcode);
                    }

                    @Override
                    public void visitEnd() {
                        if (normalReturns.get() == 0) {
                            throw new IllegalStateException(
                                    "Fabric logger setup has no normal exit for its one-shot seed closure");
                        }
                        super.visitEnd();
                    }
                };
            }
        }, 0);
        if (logHandlerMethods.get() != 1) {
            throw new IllegalStateException("Fabric logger initialization callsite changed: setupLogHandler="
                    + logHandlerMethods.get());
        }
        return writer.toByteArray();
    }

    static boolean isExactFabricModPreLaunchInventoryCallsite(StackFrame frame) {
        return frame != null
                && frame.getDeclaringClass().getName().equals("net.fabricmc.loader.impl.launch.knot.Knot")
                && frame.getMethodName().equals("init")
                && frame.getDescriptor().equals(FABRIC_KNOT_INIT_DESCRIPTOR);
    }

    static boolean isExactFabricEarlyLambdaInventoryCallsite(StackFrame frame) {
        return frame != null
                && frame.getDeclaringClass().getName().equals(FABRIC_MINECRAFT_GAME_PROVIDER_BINARY_NAME)
                && frame.getMethodName().equals("setupLogHandler")
                && frame.getDescriptor().equals(FABRIC_GAME_PROVIDER_LOG_HANDLER_DESCRIPTOR);
    }

    static boolean isExactFabricGameProviderInitializeCallsite(StackFrame frame) {
        return frame != null
                && frame.getDeclaringClass().getName().equals(FABRIC_MINECRAFT_GAME_PROVIDER_BINARY_NAME)
                && frame.getMethodName().equals("initialize")
                && frame.getDescriptor().equals(FABRIC_GAME_PROVIDER_INITIALIZE_DESCRIPTOR);
    }

    synchronized RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed captureEarlyLog4jLambdaSeed(
            Object launcher, StackFrame[] callerFrames) {
        if (!runtimeGuardEnabled
                || runtimeGuardArmed.get()
                || runtimeGuardArming.get()
                || runtimeGuardDisarmed.get()
                || runtimeGuardTerminal.get()
                || callerFrames == null
                || callerFrames.length < 3
                || !isExactFabricEarlyLambdaInventoryCallsite(callerFrames[1])
                || callerFrames[2].getDeclaringClass() != callerFrames[1].getDeclaringClass()
                || !isExactFabricGameProviderInitializeCallsite(callerFrames[2])) {
            throw new SecurityException("early Log4j seed is outside Fabric logger initialization");
        }
        if (earlyLog4jLambdaSeed != null) {
            throw new IllegalStateException("early Log4j lambda seed was already frozen");
        }
        RuntimeClassOriginIndex provisionalIndex = threadOriginIndex;
        Class<?> providerClass = callerFrames[1].getDeclaringClass();
        Instrumentation instrumentation = hostInstrumentation;
        if (provisionalIndex == null
                || instrumentation == null
                || !provisionalIndex.isVerifiedFabricLoaderImplementationClass(providerClass)) {
                throw new SecurityException("early Log4j seed caller is not the frozen Fabric game provider");
        }
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed = RuntimeClassOriginIndex.captureEarlyLog4jLambdaSeed(
                instrumentation, maximumClasses, launcher);
        if (seed == null) {
            return null;
        }
        if (earlyLog4jLambdaSeed != null) {
            throw new IllegalStateException("early Log4j lambda seed raced with another capture");
        }
        earlyLog4jLambdaSeed = seed;
        return seed;
    }

    synchronized boolean captureProvisionalModInventoryBeforeModPreLaunch(StackFrame[] callerFrames) {
        if (!runtimeGuardEnabled
                || runtimeGuardArmed.get()
                || runtimeGuardArming.get()
                || runtimeGuardDisarmed.get()
                || runtimeGuardTerminal.get()
                || callerFrames == null
                || callerFrames.length < 2
                || !isExactFabricModPreLaunchInventoryCallsite(callerFrames[1])) {
            return false;
        }
        if (provisionalModInventoryPrepared.get()) {
            return true;
        }
        if (provisionalModInventoryCaptureInProgress) {
            return false;
        }
        provisionalModInventoryCaptureInProgress = true;
        try {
            RuntimeClassOriginIndex provisionalIndex = threadOriginIndex;
            Instrumentation instrumentation = hostInstrumentation;
            Class<?> callerClass = callerFrames[1].getDeclaringClass();
            if (provisionalIndex == null
                    || instrumentation == null
                    || !provisionalIndex.isVerifiedFabricLoaderImplementationClass(callerClass)) {
                return false;
            }
            RuntimeClassOriginIndex originIndex = RuntimeClassOriginIndex.capture(instrumentation, maximumClasses);
            if (!originIndex.modOriginsCaptured()) {
                return false;
            }
            threadOriginIndex = originIndex;
            provisionalModInventoryPrepared.set(true);
            System.out.println("RS_FABRIC_RUNTIME_PRELAUNCH_MOD_ORIGIN_INVENTORY_READY " + originIndex.summary());
            return true;
        } finally {
            provisionalModInventoryCaptureInProgress = false;
        }
    }

    boolean provisionalModInventoryPrepared() {
        return provisionalModInventoryPrepared.get();
    }

    RuntimeClassOriginIndex provisionalModOriginIndex() {
        RuntimeClassOriginIndex originIndex = threadOriginIndex;
        return originIndex != null && originIndex.modOriginsCaptured() ? originIndex : null;
    }

    private static void emitSystemLoadedLifecycleBridgeDispatcher(ClassVisitor visitor, String methodName) {
        MethodVisitor method = visitor.visitMethod(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                methodName,
                FABRIC_LIFECYCLE_BRIDGE_METHOD_DESCRIPTOR,
                null,
                null);
        method.visitCode();

        // Resolve the runtime authority through the same system loader used by the
        // Minecraft lifecycle Mixin. A direct symbolic reference resolves a second
        // Bridge class from Knot and splits its run-loop permits and event state.
        method.visitMethodInsn(Opcodes.INVOKESTATIC,
                "java/lang/ClassLoader", "getSystemClassLoader", "()Ljava/lang/ClassLoader;", false);
        method.visitLdcInsn(PHASE4_NATIVE_EVENT_BRIDGE_CLASS);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "java/lang/ClassLoader", "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;", false);
        method.visitVarInsn(Opcodes.ASTORE, 4);
        method.visitMethodInsn(Opcodes.INVOKESTATIC,
                "java/lang/invoke/MethodHandles", "publicLookup",
                "()Ljava/lang/invoke/MethodHandles$Lookup;", false);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitFieldInsn(Opcodes.GETSTATIC,
                "java/lang/Void", "TYPE", "Ljava/lang/Class;");
        method.visitInsn(Opcodes.ICONST_2);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn(org.objectweb.asm.Type.getObjectType("java/lang/Object"));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitFieldInsn(Opcodes.GETSTATIC,
                "java/lang/Boolean", "TYPE", "Ljava/lang/Class;");
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(Opcodes.INVOKESTATIC,
                "java/lang/invoke/MethodType", "methodType",
                "(Ljava/lang/Class;[Ljava/lang/Class;)Ljava/lang/invoke/MethodType;", false);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "java/lang/invoke/MethodHandles$Lookup", "findStatic",
                "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/MethodHandle;",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ILOAD, 3);
        method.visitMethodInsn(Opcodes.INVOKEVIRTUAL,
                "java/lang/invoke/MethodHandle", "invokeExact", "(Ljava/lang/Object;Z)V", false);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private static byte[] instrumentThreadStart(byte[] classfileBuffer) {
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            AtomicInteger matchingMethods = new AtomicInteger();
            AtomicInteger injectedCalls = new AtomicInteger();
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access,
                        String name,
                        String descriptor,
                        String signature,
                        String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!name.equals("start") || !descriptor.equals("()V")) {
                        return method;
                    }
                    matchingMethods.incrementAndGet();
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            injectedCalls.incrementAndGet();
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitFieldInsn(
                                    Opcodes.GETFIELD,
                                    "java/lang/Thread",
                                    "target",
                                    "Ljava/lang/Runnable;");
                            visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/RuntimeThreadStartGate",
                                    "beforeThreadStart",
                                    "(Ljava/lang/Thread;Ljava/lang/Runnable;)V",
                                    false);
                        }
                    };
                }
            };
            reader.accept(visitor, 0);
            if (matchingMethods.get() != 1 || injectedCalls.get() != 1) {
                throw new IllegalStateException("Thread.start() was not uniquely instrumented");
            }
            return writer.toByteArray();
        } catch (RuntimeException error) {
            throw new IllegalStateException("could not instrument Thread.start for runtime guard", error);
        }
    }

    private static byte[] instrumentThreadRun(byte[] classfileBuffer) {
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            AtomicInteger matchingMethods = new AtomicInteger();
            AtomicInteger targetReads = new AtomicInteger();
            AtomicInteger injectedCalls = new AtomicInteger();
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access,
                        String name,
                        String descriptor,
                        String signature,
                        String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!name.equals("run") || !descriptor.equals("()V")) {
                        return method;
                    }
                    matchingMethods.incrementAndGet();
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitCode() {
                            super.visitCode();
                            injectedCalls.incrementAndGet();
                            visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitFieldInsn(
                                    Opcodes.GETFIELD,
                                    "java/lang/Thread",
                                    "target",
                                    "Ljava/lang/Runnable;");
                            visitVarInsn(Opcodes.ASTORE, 1);
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitVarInsn(Opcodes.ALOAD, 1);
                            visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/RuntimeThreadStartGate",
                                    "beforeThreadRun",
                                    "(Ljava/lang/Thread;Ljava/lang/Runnable;)V",
                                    false);
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDescriptor) {
                            if (opcode == Opcodes.GETFIELD
                                    && owner.equals("java/lang/Thread")
                                    && fieldName.equals("target")
                                    && fieldDescriptor.equals("Ljava/lang/Runnable;")) {
                                targetReads.incrementAndGet();
                                visitInsn(Opcodes.POP);
                                visitVarInsn(Opcodes.ALOAD, 1);
                                return;
                            }
                            super.visitFieldInsn(opcode, owner, fieldName, fieldDescriptor);
                        }
                    };
                }
            };
            reader.accept(visitor, 0);
            if (matchingMethods.get() != 1 || injectedCalls.get() != 1 || targetReads.get() != 2) {
                throw new IllegalStateException("Thread.run() did not have the pinned two-read Runnable body");
            }
            return writer.toByteArray();
        } catch (RuntimeException error) {
            throw new IllegalStateException("could not pin the Thread.run target snapshot", error);
        }
    }

    private static byte[] instrumentHiddenClassDefinition(byte[] classfileBuffer) {
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
            AtomicInteger matchedMethods = new AtomicInteger();
            AtomicInteger injectedCalls = new AtomicInteger();
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access,
                        String name,
                        String descriptor,
                        String signature,
                        String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!name.equals("defineClass") || !descriptor.equals(HIDDEN_CLASS_DEFINE_DESCRIPTOR)) {
                        return method;
                    }
                    matchedMethods.incrementAndGet();
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        private Label guardedBodyStart;

                        @Override
                        public void visitCode() {
                            super.visitCode();
                            injectedCalls.incrementAndGet();
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitFieldInsn(
                                    Opcodes.GETFIELD,
                                    HIDDEN_CLASS_DEFINER_NAME,
                                    "lookup",
                                    "Ljava/lang/invoke/MethodHandles$Lookup;");
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitFieldInsn(Opcodes.GETFIELD, HIDDEN_CLASS_DEFINER_NAME, "bytes", "[B");
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitFieldInsn(
                                    Opcodes.GETFIELD,
                                    HIDDEN_CLASS_DEFINER_NAME,
                                    "name",
                                    "Ljava/lang/String;");
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitFieldInsn(Opcodes.GETFIELD, HIDDEN_CLASS_DEFINER_NAME, "classFlags", "I");
                            visitVarInsn(Opcodes.ILOAD, 1);
                            visitVarInsn(Opcodes.ALOAD, 2);
                            visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/RuntimeThreadStartGate",
                                    "beforeClassDefinition",
                                    "(Ljava/lang/Object;Ljava/lang/invoke/MethodHandles$Lookup;[BLjava/lang/String;IZLjava/lang/Object;)V",
                                    false);
                            guardedBodyStart = new Label();
                            visitLabel(guardedBodyStart);
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.ARETURN) {
                                visitInsn(Opcodes.DUP);
                                visitVarInsn(Opcodes.ALOAD, 0);
                                visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        "dev/rsfabric/frontend/observer/RuntimeThreadStartGate",
                                        "afterClassDefinition",
                                        "(Ljava/lang/Object;)V",
                                        false);
                            }
                            super.visitInsn(opcode);
                        }

                        @Override
                        public void visitMaxs(int maxStack, int maxLocals) {
                            Label guardedBodyEnd = new Label();
                            Label cleanupHandler = new Label();
                            visitLabel(guardedBodyEnd);
                            visitTryCatchBlock(guardedBodyStart, guardedBodyEnd, cleanupHandler, null);
                            visitLabel(cleanupHandler);
                            visitVarInsn(Opcodes.ALOAD, 0);
                            visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/RuntimeThreadStartGate",
                                    "afterClassDefinition",
                                    "(Ljava/lang/Object;)V",
                                    false);
                            visitInsn(Opcodes.ATHROW);
                            super.visitMaxs(maxStack, maxLocals);
                        }
                    };
                }
            };
            reader.accept(visitor, 0);
            if (matchedMethods.get() != 1 || injectedCalls.get() != 1) {
                throw new IllegalStateException(
                        "Lookup.ClassDefiner.defineClass(boolean, Object) was not uniquely found");
            }
            return writer.toByteArray();
        } catch (RuntimeException error) {
            throw new IllegalStateException("could not instrument the final hidden-class definition path", error);
        }
    }

    private static final byte[] INVALID_CLASSFILE = new byte[] {0};
    private static final ClassValue<Boolean> TRUSTED_JRT_LAMBDA_HOSTS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            return hasExactJrtLambdaHostBytes(type);
        }
    };

    private static byte[] invalidClassfile() {
        return INVALID_CLASSFILE;
    }

    private static boolean shouldTrackRuntimeClass(String className, ClassLoader loader) {
        return className != null;
    }

    static void warmJrtResourceLookup() {
        URL resource = ClassLoader.getPlatformClassLoader().getResource("java/lang/Object.class");
        if (resource == null || !"jrt".equals(resource.getProtocol())) {
            throw new IllegalStateException("the pinned JDK runtime image has no exact jrt class resources");
        }
        try (var input = Object.class.getResourceAsStream("/java/lang/Object.class")) {
            byte[] bytes = input == null ? null : input.readAllBytes();
            if (bytes == null || bytes.length == 0 || !isExactJrtClass("java/lang/Object", bytes)) {
                throw new IllegalStateException("the pinned JDK java.lang.Object resource is not byte-exact");
            }
        } catch (IOException error) {
            throw new IllegalStateException("the pinned JDK runtime image cannot serve jrt class bytes", error);
        }
    }

    /**
     * Kept as a no-op so the Phase 8 adversarial fixture can exercise the former
     * reflective attack surface. Named-class permission is granted only by the
     * native sink after it authenticates the active generator and exact definition.
     */
    private void permitGeneratedNamedClass(ClassLoader loader, String expectedName, byte[] classBytes) {
        // Intentionally do not record a Java-side permit.
    }

    private static boolean isExactJrtClass(String internalName, byte[] classfileBuffer) {
        String resourceName = internalName + ".class";
        URL resource = ClassLoader.getPlatformClassLoader().getResource(resourceName);
        if (resource == null) {
            return false;
        }
        try {
            URI uri = resource.toURI();
            if (!"jrt".equals(uri.getScheme())) {
                return false;
            }
            try (var input = uri.toURL().openStream()) {
                return Arrays.equals(input.readAllBytes(), classfileBuffer);
            }
        } catch (IOException | java.net.URISyntaxException error) {
            return false;
        }
    }

    static boolean isTrustedJrtLambdaHost(Class<?> hostClass) {
        return hostClass != null && TRUSTED_JRT_LAMBDA_HOSTS.get(hostClass);
    }

    private static boolean hasExactJrtLambdaHostBytes(Class<?> hostClass) {
        ClassLoader loader = hostClass.getClassLoader();
        Module module = hostClass.getModule();
        if ((loader != null && loader != ClassLoader.getPlatformClassLoader())
                || !module.isNamed()
                || module.getLayer() != ModuleLayer.boot()
                || !(module.getName().startsWith("java.") || module.getName().startsWith("jdk."))) {
            return false;
        }
        String internalName = hostClass.getName().replace('.', '/');
        String resourceName = internalName + ".class";
        URL classResource = hostClass.getResource("/" + resourceName);
        URL imageResource = ClassLoader.getPlatformClassLoader().getResource(resourceName);
        if (classResource == null || imageResource == null) {
            return false;
        }
        try {
            URI classResourceUri = classResource.toURI();
            URI imageResourceUri = imageResource.toURI();
            if (!"jrt".equals(classResourceUri.getScheme())
                    || !classResourceUri.equals(imageResourceUri)
                    || !classResourceUri.getPath().startsWith("/" + module.getName() + "/" + resourceName)) {
                return false;
            }
            byte[] classBytes;
            try (var input = classResource.openStream()) {
                classBytes = input.readAllBytes();
            }
            return isExactJrtClass(internalName, classBytes);
        } catch (IOException | java.net.URISyntaxException error) {
            return false;
        }
    }

    private static boolean isJdkJfrEventHandlerName(String internalName) {
        return internalName != null && internalName.startsWith("jdk/jfr/internal/handlers/EventHandler");
    }

    private static boolean isBoundMethodHandleSpeciesName(String internalName) {
        String prefix = "java/lang/invoke/BoundMethodHandle$Species_";
        if (internalName == null || !internalName.startsWith(prefix)) {
            return false;
        }
        String key = internalName.substring(prefix.length());
        if (key.length() < 2 || key.length() > 255 || key.charAt(0) != 'L') {
            return false;
        }
        for (int index = 0; index < key.length(); index++) {
            if ("LIJFD".indexOf(key.charAt(index)) < 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean isBoundMethodHandleSpeciesClass(String internalName, byte[] classfileBuffer) {
        if (classfileBuffer == null || classfileBuffer.length < 128 || classfileBuffer.length > 8192
                || !isBoundMethodHandleSpeciesName(internalName)) {
            return false;
        }
        String prefix = "java/lang/invoke/BoundMethodHandle$Species_";
        String key = internalName.substring(prefix.length());
        StringBuilder fieldDescriptors = new StringBuilder();
        for (int index = 0; index < key.length(); index++) {
            fieldDescriptors.append(speciesFieldDescriptor(key.charAt(index)));
        }

        boolean[] fields = new boolean[key.length() + 1];
        int[] methods = {0};
        boolean[] classShapeValid = {false};
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            int classVersion = reader.readByte(6) << 8 | reader.readByte(7);
            String expectedSuper = "java/lang/invoke/BoundMethodHandle";
            String expectedSource = internalName;
            reader.accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(
                        int version,
                        int access,
                        String name,
                        String signature,
                        String superName,
                        String[] interfaces) {
                    classShapeValid[0] = version == 50 && classVersion == 50
                            && access == (Opcodes.ACC_FINAL | Opcodes.ACC_SUPER)
                            && name.equals(internalName)
                            && expectedSuper.equals(superName)
                            && signature == null
                            && interfaces.length == 0;
                }

                @Override
                public void visitSource(String source, String debug) {
                    classShapeValid[0] &= expectedSource.equals(source) && debug == null;
                }

                @Override
                public org.objectweb.asm.FieldVisitor visitField(
                        int access, String name, String descriptor, String signature, Object value) {
                    if (signature != null || value != null) {
                        classShapeValid[0] = false;
                        return null;
                    }
                    if (name.equals("BMH_SPECIES")) {
                        if (fields[0] || access != Opcodes.ACC_STATIC
                                || !descriptor.equals("Ljava/lang/invoke/BoundMethodHandle$SpeciesData;")) {
                            classShapeValid[0] = false;
                        }
                        fields[0] = true;
                        return null;
                    }
                    for (int index = 0; index < key.length(); index++) {
                        char type = key.charAt(index);
                        String expectedName = "arg" + type + index;
                        String expectedDescriptor = switch (type) {
                            case 'L' -> "Ljava/lang/Object;";
                            case 'I' -> "I";
                            case 'J' -> "J";
                            case 'F' -> "F";
                            case 'D' -> "D";
                            default -> throw new IllegalStateException("unsupported species field type");
                        };
                        if (name.equals(expectedName)) {
                            if (fields[index + 1] || access != Opcodes.ACC_FINAL
                                    || !descriptor.equals(expectedDescriptor)) {
                                classShapeValid[0] = false;
                            }
                            fields[index + 1] = true;
                            return null;
                        }
                    }
                    classShapeValid[0] = false;
                    return null;
                }

                @Override
                public org.objectweb.asm.MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    int methodBit = switch (name) {
                        case "<init>" -> 1;
                        case "make" -> 1 << 1;
                        case "speciesData" -> 1 << 2;
                        case "copyWithExtendL" -> 1 << 3;
                        case "copyWithExtendI" -> 1 << 4;
                        case "copyWithExtendJ" -> 1 << 5;
                        case "copyWithExtendF" -> 1 << 6;
                        case "copyWithExtendD" -> 1 << 7;
                        case "copyWith" -> 1 << 8;
                        default -> 0;
                    };
                    boolean expectedThrows = methodBit >= (1 << 3);
                    boolean exceptionsMatch = expectedThrows
                            ? exceptions != null && exceptions.length == 1
                                    && exceptions[0].equals("java/lang/Throwable")
                            : exceptions == null || exceptions.length == 0;
                    if (signature != null || !exceptionsMatch
                            || methodBit == 0 || (methods[0] & methodBit) != 0
                            || (access & (Opcodes.ACC_NATIVE | Opcodes.ACC_ABSTRACT | Opcodes.ACC_PUBLIC
                                    | Opcodes.ACC_PROTECTED)) != 0
                            || name.equals("<clinit>")
                            || !expectedSpeciesMethodDescriptor(name, descriptor, fieldDescriptors.toString())
                            || access != (methodBit == 1
                                    ? Opcodes.ACC_PRIVATE
                                    : methodBit == (1 << 1) ? Opcodes.ACC_STATIC : Opcodes.ACC_FINAL)) {
                        classShapeValid[0] = false;
                    }
                    methods[0] |= methodBit;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitInvokeDynamicInsn(
                                String methodName, String methodDescriptor, org.objectweb.asm.Handle bootstrap,
                                Object... arguments) {
                            classShapeValid[0] = false;
                        }
                    };
                }
            }, ClassReader.SKIP_FRAMES);
        } catch (IllegalArgumentException | IndexOutOfBoundsException malformedClass) {
            return false;
        }
        for (boolean present : fields) {
            if (!present) {
                return false;
            }
        }
        return classShapeValid[0] && methods[0] == 0x1ff;
    }

    private static String speciesFieldDescriptor(char type) {
        return switch (type) {
            case 'L' -> "Ljava/lang/Object;";
            case 'I' -> "I";
            case 'J' -> "J";
            case 'F' -> "F";
            case 'D' -> "D";
            default -> throw new IllegalArgumentException("unsupported species field type");
        };
    }

    private static boolean expectedSpeciesMethodDescriptor(String methodName, String descriptor, String fields) {
        String baseArguments = "(Ljava/lang/invoke/MethodType;Ljava/lang/invoke/LambdaForm;";
        String speciesResult = "Ljava/lang/invoke/BoundMethodHandle;";
        String expected = switch (methodName) {
            case "<init>" -> baseArguments + fields + ")V";
            case "make" -> baseArguments + fields + ")" + speciesResult;
            case "speciesData" -> "()Ljava/lang/invoke/BoundMethodHandle$SpeciesData;";
            case "copyWith" -> baseArguments + ")" + speciesResult;
            case "copyWithExtendL" -> baseArguments + "Ljava/lang/Object;)" + speciesResult;
            case "copyWithExtendI" -> baseArguments + "I)" + speciesResult;
            case "copyWithExtendJ" -> baseArguments + "J)" + speciesResult;
            case "copyWithExtendF" -> baseArguments + "F)" + speciesResult;
            case "copyWithExtendD" -> baseArguments + "D)" + speciesResult;
            default -> "";
        };
        return descriptor.equals(expected);
    }

    String reportJson() {
        List<ClassObservation> sorted = new ArrayList<>(observations);
        sorted.sort(Comparator
                .comparing(ClassObservation::internalName)
                .thenComparing(ClassObservation::loaderClass)
                .thenComparing(ClassObservation::loaderId));

        boolean probeMarkerObserved = sorted.stream().anyMatch(observation ->
                observation.internalName().equals(probeClass) && observation.probeMarkerPresent());
        StringBuilder report = new StringBuilder(512)
                .append('{')
                .append("\"schemaVersion\":1,")
                .append("\"observer\":\"java.lang.instrument.ClassFileTransformer\",")
                .append("\"capturePoint\":\"class-definition-input\",")
                .append("\"probeClass\":").append(ClassObservation.jsonString(probeClass)).append(',')
                .append("\"probeMarker\":").append(ClassObservation.jsonString(new String(probeMarker, StandardCharsets.UTF_8)))
                .append(',')
                .append("\"probeMarkerObserved\":").append(probeMarkerObserved).append(',')
                .append("\"capturedClassCount\":").append(sorted.size()).append(',')
                .append("\"droppedClassCount\":").append(droppedClassCount.get()).append(',')
                .append("\"classes\":[");

        for (int index = 0; index < sorted.size(); index++) {
            if (index > 0) {
                report.append(',');
            }
            report.append(sorted.get(index).toJson());
        }
        return report.append("]}\n").toString();
    }

    void warmObservationReport() {
        if (observations.isEmpty()) {
            throw new IllegalStateException("runtime observer report cannot be warmed before class capture");
        }
        String warmupReport = reportJson();
        if (!warmupReport.contains("\"classes\":[{")) {
            throw new IllegalStateException("runtime observer report warmup did not exercise class serialization");
        }
    }

    private boolean isIncluded(String className) {
        for (String prefix : includePrefixes) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
