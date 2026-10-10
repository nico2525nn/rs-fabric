package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.jar.JarFile;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.lang.ref.Reference;
import java.lang.ref.SoftReference;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.lang.StackWalker;
import java.lang.StackWalker.StackFrame;
import java.util.function.Function;
import java.util.stream.Stream;

/** Captures metadata for class-definition bytes without modifying them. */
public final class PostMixinObserverAgent {
    private static final String OUTPUT_PROPERTY = "rsfabric.observer.output";
    private static final String PREFIXES_PROPERTY = "rsfabric.observer.includePrefixes";
    private static final String PROBE_CLASS_PROPERTY = "rsfabric.observer.probeClass";
    private static final String MARKER_PROPERTY = "rsfabric.observer.marker";
    private static final String MAXIMUM_PROPERTY = "rsfabric.observer.maxClasses";
    private static final String RUNTIME_GUARD_PROPERTY = "rsfabric.observer.runtimeGuard";
    private static final String EMBEDDED_HOST_PROPERTY = "rsfabric.phase4.embeddedHost";
    private static final String PHASE8_PROBE_PROPERTY = "rsfabric.phase8.probe";
    private static final String EXPECTED_WORLD_DIRECTORY_PROPERTY =
            "rsfabric.phase8.expectedWorldDirectory";
    private static final String PHASE8_PLATFORM_LOADER_FIXTURE =
            "com.sun.security.auth.module.UnixSystem";
    private static final String LOG4J_SHUTDOWN_CANCELLABLE_CLASS =
            "org.apache.logging.log4j.core.util.DefaultShutdownCallbackRegistry$RegisteredCancellable";
    private static final int JDK17_HIDDEN_CLASS_FLAG = 2;
    private static final StackWalker CALLER_WALKER = StackWalker.getInstance(Set.of(
            StackWalker.Option.RETAIN_CLASS_REFERENCE,
            StackWalker.Option.SHOW_HIDDEN_FRAMES,
            StackWalker.Option.SHOW_REFLECT_FRAMES));
    private static final Function<Stream<StackFrame>, Class<?>[]> CALLER_CLASSES = frames -> frames
            .map(StackFrame::getDeclaringClass)
            .toArray(Class<?>[]::new);
    private static final Function<Stream<StackFrame>, StackFrame[]> CALLER_FRAMES =
            frames -> frames.toList().toArray(new StackFrame[0]);
    private static final AtomicReference<PostMixinClassFileTransformer> ACTIVE_TRANSFORMER =
            new AtomicReference<>();
    private static final AtomicBoolean RUNTIME_GUARD_ARMED = new AtomicBoolean();
    private static final AtomicBoolean REPORT_WRITTEN = new AtomicBoolean();
    private static final AtomicReference<Phase8ByteMutationRace> PHASE8_BYTE_MUTATION_RACE =
            new AtomicReference<>();
    private static final Runnable LOG4J_SHUTDOWN_LAMBDA_WARMUP_CALLBACK = new Runnable() {
        @Override
        public void run() {}
    };
    private static volatile Class<?> phase8PlatformLoaderProbeHost;
    private static volatile MethodHandle runtimeDispatchInvalidator;
    private static volatile Instrumentation instrumentation;
    private static volatile String startupSystemClasspath;
    private static volatile JarFile bootstrapGateArchive;
    private static volatile Path observationOutput;
    private static volatile boolean runtimeGuardEnabled;
    private static volatile boolean runtimeObserverWarmup;
    private static volatile boolean threadObserverWarmup;
    private static volatile Thread reportShutdownHook;
    private static volatile LaunchPolicy launchPolicy;

    private record LaunchPolicy(
            boolean runtimeGuardEnabled,
            boolean embeddedHostEnabled,
            String phase8Probe,
            String expectedWorldDirectory,
            boolean dispatchRaceEnabled) {}

    private record Phase8ByteMutationRace(
            String internalClassName) {}

    private static native boolean nativeClassDefinitionGateAvailable();

    private static native boolean nativeCloseAndDrainClassDefinitions();

    private static native boolean nativePublishTerminalClassDefinitionAdmission();

    private static native boolean nativeEnableClassDefinitionGate();

    private static native boolean nativeEnableThreadStartGate();

    private static native boolean nativePinRuntimeTransformer(PostMixinClassFileTransformer transformer);

    private static native boolean nativeArmRuntimePolicy(
            PostMixinClassFileTransformer transformer, Object[] nativeOriginRules);

    private static native boolean nativeFreezeEarlyLog4jLambdaSeed0(
            Class<?> callerClass,
            Class<?>[] lookupClasses,
            long[] lookupArtifactIds,
            long callerArtifactId,
            Class<?> terminalFormatterClass,
            long terminalFormatterArtifactId,
            Class<?> parameterFormatterWarmupClass,
            long parameterFormatterWarmupArtifactId,
            Class<?> shutdownCallbackCancellableClass,
            long shutdownCallbackCancellableArtifactId,
            Class<?> minecraftGameProviderClass);

    private static native boolean nativeExactPlatformJrtDefinitionForProbe(
            ClassLoader loader, String className, byte[] classBytes);

    private static native boolean nativeCloseEarlyLog4jLambdaSeed0();

    private static native boolean nativeFreezeModThreadOrigins0(Object[] nativeModThreadOrigins);

    private static native boolean nativeModThreadOriginsFrozen0();

    private static native boolean nativeModThreadOriginViolation0(
            Class<?>[] callerClasses, Thread thread, Runnable target);

    private static native boolean nativeRegisterUntrustedMixinMethods0(
            PostMixinClassFileTransformer transformer,
            String[] targetClassNames,
            String[] methodNames,
            String[] descriptors);

    private static native boolean nativeCurrentStackContainsUntrustedMixin0();

    private static native boolean nativeRuntimeGuardActive0();

    private static native boolean nativeRuntimeGuardConfigured0();

    private static native boolean nativeArmPhase8ByteMutationRace(String internalClassName);

    private static native void nativeClearPhase8ByteMutationRace();

    private static native boolean nativeMutatePhase8ByteMutationRaceInput();

    private static native boolean nativeArmPhase8ThreadStartFailure(Thread thread);

    private static native boolean nativeThreadTargetAdmissionPresentForProbe(Thread thread);

    private static native boolean nativeCaptureJdkBindCallerTemplate(Class<?> bindCallerClass);

    static native boolean nativeJdkBoundMethodHandleSpeciesDefinitionMatches(
            String internalName, byte[] classfileBuffer, boolean javaShapeValid);

    static native boolean nativeJdkReflectionAccessorDefinitionMatches(
            ClassLoader loader, String internalName, byte[] classfileBuffer, boolean javaShapeValid);

    static native boolean nativeJdkJfrEventHandlerDefinitionMatches(
            ClassLoader loader, String internalName, byte[] classfileBuffer);

    static native boolean nativeMixinExtrasLocalRefDefinitionMatches(
            ClassLoader loader, String internalName, byte[] classfileBuffer, boolean javaShapeValid);

    private static native void nativeAuthorizeClassDefinition(
            Object definer,
            java.lang.invoke.MethodHandles.Lookup lookup,
            ClassLoader loader,
            String name,
            byte[] classBytes,
            java.security.ProtectionDomain protectionDomain,
            boolean initialize,
            int classFlags,
            Object classData,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean directMixinExtrasLocalRef,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory);

    private static native void nativeCancelClassDefinition(Object definer);

    private static native boolean nativeRebindClassLoaderForProbe();

    private static native boolean nativeRebindProbeStubCalled();

    private static native Class<?> nativeProbeDefineClassBypass(
            ClassLoader loader, String binaryName, byte[] classBytes);

    private PostMixinObserverAgent() {}

    static Instrumentation instrumentation() {
        return instrumentation;
    }

    static String startupSystemClasspath() {
        return startupSystemClasspath;
    }

    public static boolean runtimeGuardEnabledAtLaunch() {
        return requireLaunchPolicy().runtimeGuardEnabled();
    }

    public static boolean embeddedHostEnabledAtLaunch() {
        return requireLaunchPolicy().embeddedHostEnabled();
    }

    public static String phase8ProbeAtLaunch() {
        return requireLaunchPolicy().phase8Probe();
    }

    public static String expectedWorldDirectoryAtLaunch() {
        return requireLaunchPolicy().expectedWorldDirectory();
    }

    public static boolean dispatchRaceEnabledAtLaunch() {
        return requireLaunchPolicy().dispatchRaceEnabled();
    }

    private static LaunchPolicy requireLaunchPolicy() {
        LaunchPolicy policy = launchPolicy;
        if (policy == null) {
            throw new IllegalStateException("runtime observer launch policy has not been frozen");
        }
        return policy;
    }

    private static native void nativeRuntimeAssumptionViolation(String kind, String subject);

    static boolean nativeRuntimeGuardActive() {
        try {
            return nativeRuntimeGuardActive0();
        } catch (UnsatisfiedLinkError unavailableInUnitTestRuntime) {
            return false;
        }
    }

    static boolean nativeRuntimeGuardConfigured() {
        try {
            return nativeRuntimeGuardConfigured0();
        } catch (UnsatisfiedLinkError unavailableInUnitTestRuntime) {
            return false;
        }
    }

    static boolean freezeNativeModThreadOrigins(RuntimeClassOriginIndex originIndex) {
        if (!nativeRuntimeGuardConfigured()) {
            return true;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            return false;
        }
        int closure = transformer.beginEarlyLog4jLambdaSeedClose();
        if (closure < 0) {
            return false;
        }
        try {
            boolean frozen = nativeFreezeModThreadOrigins0(originIndex.nativeModThreadOriginsSnapshot());
            if (frozen) {
                transformer.releaseEarlyLog4jLambdaSeedAfterNativeDrain(
                        closure == 1,
                        "RS_FABRIC_RUNTIME_EARLY_LOG4J_LAMBDA_SEED_CLOSED_AFTER_MOD_INVENTORY");
            }
            return frozen;
        } catch (UnsatisfiedLinkError unavailableNativeAuthority) {
            return false;
        }
    }

    static boolean nativeModThreadOriginsFrozen() {
        try {
            return nativeModThreadOriginsFrozen0();
        } catch (UnsatisfiedLinkError unavailableNativeAuthority) {
            return false;
        }
    }

    static boolean nativeModThreadOriginViolation(Class<?>[] callerClasses, Thread thread, Runnable target) {
        if (!nativeRuntimeGuardConfigured()) {
            return false;
        }
        try {
            return nativeModThreadOriginViolation0(callerClasses, thread, target);
        } catch (UnsatisfiedLinkError unavailableNativeAuthority) {
            return true;
        }
    }

    static boolean registerUntrustedMixinMethods(
            PostMixinClassFileTransformer transformer,
            String[] targetClassNames,
            String[] methodNames,
            String[] descriptors) {
        try {
            return nativeRegisterUntrustedMixinMethods0(
                    transformer, targetClassNames, methodNames, descriptors);
        } catch (UnsatisfiedLinkError unavailableNativeAuthority) {
            return false;
        }
    }

    static boolean nativeCurrentStackContainsUntrustedMixin() {
        if (!nativeRuntimeGuardConfigured()) {
            return false;
        }
        try {
            return nativeCurrentStackContainsUntrustedMixin0();
        } catch (UnsatisfiedLinkError unavailableNativeAuthority) {
            return true;
        }
    }

    static void runtimeAssumptionViolation(String kind, String subject) {
        requireRuntimeViolationSinkCaller();
        RuntimeException bridgeFailure = null;
        try {
            runtimeDispatchInvalidator().invokeExact();
        } catch (Throwable failure) {
            bridgeFailure = new IllegalStateException(
                    "runtime violation could not close Java event-dispatch admission", failure);
        }
        nativeRuntimeAssumptionViolation(kind, subject);
        if (bridgeFailure != null) {
            throw bridgeFailure;
        }
    }

    private static void requireRuntimeViolationSinkCaller() {
        Class<?> transformer = PostMixinClassFileTransformer.class;
        boolean fromGuard = false;
        for (StackFrame frame : CALLER_WALKER.walk(CALLER_FRAMES)) {
            if (frame.getDeclaringClass() == transformer
                    && (frame.getMethodName().equals("signalRequirement")
                            || frame.getMethodName().equals("signalObserverFailure")
                            || frame.getMethodName().equals("signalNativeClassDefinitionViolation"))) {
                fromGuard = true;
                break;
            }
        }
        if (!fromGuard) {
            throw new IllegalStateException("Rust runtime violations can only be reported by the active class guard");
        }
    }

    private static void requireNativeCallbackCaller(String nativeMethod, String wrapperMethod) {
        StackFrame[] frames = CALLER_WALKER.walk(CALLER_FRAMES);
        for (int index = 0; index < frames.length; index++) {
            if (frames[index].getDeclaringClass() != PostMixinObserverAgent.class
                    || !frames[index].getMethodName().equals(nativeMethod)) {
                continue;
            }
            if (index + 1 < frames.length
                    && frames[index + 1].getDeclaringClass() == PostMixinObserverAgent.class
                    && frames[index + 1].getMethodName().equals(wrapperMethod)) {
                return;
            }
            throw new IllegalStateException("Rust observer callback must be entered by " + wrapperMethod);
        }
        throw new IllegalStateException("Rust observer callback validation could not find " + nativeMethod);
    }

    private static MethodHandle runtimeDispatchInvalidator() throws ReflectiveOperationException {
        MethodHandle cached = runtimeDispatchInvalidator;
        if (cached != null) {
            return cached;
        }
        Class<?> bridge = Class.forName(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                true,
                ClassLoader.getSystemClassLoader());
        MethodHandle candidate = MethodHandles.publicLookup().findStatic(
                bridge,
                "invalidateRuntimeDispatch",
                MethodType.methodType(void.class));
        synchronized (PostMixinObserverAgent.class) {
            if (runtimeDispatchInvalidator == null) {
                runtimeDispatchInvalidator = candidate;
            }
            return runtimeDispatchInvalidator;
        }
    }

    public static void retransformForProbe(Class<?> target) throws UnmodifiableClassException {
        String probe = requireLaunchPolicy().phase8Probe();
        boolean fixtureCaller = CALLER_WALKER.walk(frames -> frames.anyMatch(frame ->
                frame.getDeclaringClass().getName().equals(
                        "dev.rsfabric.phase8.Phase8DeoptimizationProbeMod")
                        && (("retransform".equals(probe)
                                        && frame.getMethodName().equals("expectRetransformationRejection"))
                                || ("thread".equals(probe)
                                        && target == Thread.class
                                        && frame.getMethodName().equals("verifyPostStopThreadGate")))));
        if (!fixtureCaller) {
            throw new IllegalStateException(
                    "Instrumentation retransformation is only callable by the active Phase 8 fixture");
        }
        Instrumentation active = instrumentation;
        if (active == null || target == null || !active.isModifiableClass(target)) {
            throw new IllegalStateException("Phase 8 retransformation target is unavailable or unmodifiable");
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if ("thread".equals(probe) && target == Thread.class
                && transformer != null && transformer.runtimeGuardDisarmed()) {
            transformer.beginTerminalThreadRetransformationProbe();
            try {
                active.retransformClasses(target);
            } catch (Throwable rejected) {
                if (transformer.terminalThreadRetransformationObserved()
                        && isTerminalRetransformationFailure(rejected)) {
                    return;
                }
                throw new IllegalStateException(
                        "post-stop Thread retransformation did not reach the terminal transformer gate",
                        rejected);
            }
            throw new IllegalStateException(
                    "post-stop Thread retransformation returned without a terminal rejection");
        }
        active.retransformClasses(target);
    }

    private static boolean isTerminalRetransformationFailure(Throwable failure) {
        return failure instanceof LinkageError
                || failure instanceof InternalError
                || failure instanceof UnmodifiableClassException
                || failure instanceof java.lang.instrument.IllegalClassFormatException;
    }

    public static boolean classLoadedForProbe(String binaryName) {
        requireClassLoadedProbeCaller();
        Instrumentation active = instrumentation;
        if (active == null || binaryName == null) {
            throw new IllegalStateException("Phase 8 class identity probe is unavailable");
        }
        for (Class<?> loaded : active.getAllLoadedClasses()) {
            if (loaded.getName().equals(binaryName)) {
                return true;
            }
        }
        return false;
    }

    private static void requireClassLoadedProbeCaller() {
        String phase8Probe = requireLaunchPolicy().phase8Probe();
        boolean fixtureCaller = CALLER_WALKER.walk(frames -> frames.anyMatch(frame -> {
            if (!frame.getDeclaringClass().getName().equals(
                    "dev.rsfabric.phase8.Phase8DeoptimizationProbeMod")) {
                return false;
            }
            String methodName = frame.getMethodName();
            return switch (phase8Probe) {
                case "hidden" -> isHiddenProbeCaller(frame.getDeclaringClass(), methodName)
                        || methodName.equals("verifyPlatformLoaderJrtNativePolicy");
                case "class", "world-drift" -> methodName.equals("isClassLoaded");
                default -> false;
            };
        }));
        if (!fixtureCaller) {
            throw new IllegalStateException("Phase 8 class identity probe is restricted to its exact live fixture");
        }
    }

    static synchronized void armPhase8ByteMutationRace(String internalClassName) {
        requirePhase8ByteMutationProbeCaller();
        if (internalClassName == null) {
            throw new IllegalArgumentException("Phase 8 byte mutation race requires a target");
        }
        Phase8ByteMutationRace race = new Phase8ByteMutationRace(internalClassName.replace('.', '/'));
        if (!PHASE8_BYTE_MUTATION_RACE.compareAndSet(null, race)) {
            throw new IllegalStateException("a Phase 8 byte mutation race is already armed");
        }
        if (!nativeArmPhase8ByteMutationRace(race.internalClassName())) {
            PHASE8_BYTE_MUTATION_RACE.compareAndSet(race, null);
            throw new IllegalStateException("native Phase 8 byte mutation race could not be armed");
        }
    }

    static synchronized void clearPhase8ByteMutationRace() {
        requirePhase8ByteMutationProbeCaller();
        PHASE8_BYTE_MUTATION_RACE.set(null);
        nativeClearPhase8ByteMutationRace();
    }

    static boolean isPhase8ByteMutationRaceTarget(String internalClassName) {
        Phase8ByteMutationRace race = PHASE8_BYTE_MUTATION_RACE.get();
        return race != null
                && race.internalClassName().equals(normalizeInternalClassName(internalClassName));
    }

    static synchronized void awaitPhase8ByteMutationRace(String internalClassName) {
        Phase8ByteMutationRace race = PHASE8_BYTE_MUTATION_RACE.get();
        if (race == null || !race.internalClassName().equals(normalizeInternalClassName(internalClassName))) {
            return;
        }
        if (!CALLER_WALKER.walk(frames -> frames.anyMatch(frame ->
                frame.getDeclaringClass() == PostMixinClassFileTransformer.class
                        && (frame.getMethodName().equals("nativeShouldRejectRuntimeClassDefinition")
                                || frame.getMethodName().equals("nativeShouldRejectClassDefinerDefinition"))))) {
            throw new IllegalStateException("Phase 8 byte mutation barrier must be called by the native policy callback");
        }
        if (!PHASE8_BYTE_MUTATION_RACE.compareAndSet(race, null)) {
            throw new IllegalStateException("Phase 8 byte mutation race was concurrently consumed");
        }
        if (!nativeMutatePhase8ByteMutationRaceInput()) {
            throw new IllegalStateException("native pthread did not mutate the caller-owned class bytes");
        }
    }

    private static String normalizeInternalClassName(String className) {
        return className == null ? null : className.replace('.', '/');
    }

    private static void requirePhase8ByteMutationProbeCaller() {
        boolean fixtureCaller = "class".equals(requireLaunchPolicy().phase8Probe())
                && CALLER_WALKER.walk(frames -> frames.anyMatch(frame ->
                        frame.getDeclaringClass().getName().equals(
                                "dev.rsfabric.phase8.Phase8DeoptimizationProbeMod")
                                && frame.getMethodName().equals("probeClassDefinitionByteMutationRaces")));
        if (!fixtureCaller) {
            throw new IllegalStateException("Phase 8 byte mutation fixture is only available to its native-only class probe");
        }
    }

    private static void requireHiddenProbeCaller() {
        if (!"hidden".equals(requireLaunchPolicy().phase8Probe())
                || !CALLER_WALKER.walk(frames -> frames.anyMatch(frame ->
                        isHiddenProbeCaller(frame.getDeclaringClass(), frame.getMethodName())))) {
            throw new IllegalStateException("Phase 8 hidden-class fixture is only available to its live probe");
        }
    }

    static boolean isHiddenProbeCaller(Class<?> callerClass, String methodName) {
        if (!callerClass.getName().equals("dev.rsfabric.phase8.Phase8DeoptimizationProbeMod")) {
            return false;
        }
        return methodName.equals("probeNativeCallbackBypasses")
                || methodName.equals("rejectUnplannedClassDefinerFactoryInput");
    }

    public static void premain(String ignoredArguments, Instrumentation instrumentation) {
        PostMixinObserverAgent.instrumentation = instrumentation;
        startupSystemClasspath = System.getProperty("java.class.path", "");
        String outputSetting = System.getProperty(OUTPUT_PROPERTY);
        if (outputSetting == null || outputSetting.isBlank()) {
            throw new IllegalStateException("required class observation output is unset: " + OUTPUT_PROPERTY);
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
        runtimeGuardEnabled = Boolean.getBoolean(RUNTIME_GUARD_PROPERTY);
        launchPolicy = new LaunchPolicy(
                runtimeGuardEnabled,
                Boolean.getBoolean(EMBEDDED_HOST_PROPERTY),
                System.getProperty(PHASE8_PROBE_PROPERTY),
                System.getProperty(EXPECTED_WORLD_DIRECTORY_PROPERTY),
                Boolean.getBoolean("rsfabric.phase8.dispatchRace"));
        if (runtimeGuardEnabled && !nativeClassDefinitionGateAvailable()) {
            throw new IllegalStateException(
                    "runtime guarding requires the supported JDK 17 native class-definition gate");
        }
        if (runtimeGuardEnabled) {
            // The native class-definition sink may call back into these validators while a
            // generated JDK accessor is being defined. Resolve their complete ASM parse path
            // before installing the transformer or arming native admission, so validating a
            // class can never recursively define the validator itself under the guard.
            PostMixinClassFileTransformer.warmRuntimeGuardPreparation();
            System.out.println("RS_FABRIC_RUNTIME_GUARD_PREPARATION_PREWARMED");
            JdkReflectionAccessorDefinition.warmup();
            System.out.println("RS_FABRIC_RUNTIME_CLASS_VALIDATORS_PREWARMED");
            PostMixinClassFileTransformer.warmJrtResourceLookup();
            try {
                Class<?> bindCallerClass = Class.forName(
                        "java.lang.invoke.MethodHandleImpl$BindCaller", true, null);
                if (!nativeCaptureJdkBindCallerTemplate(bindCallerClass)) {
                    throw new IllegalStateException(
                            "the pinned JDK 17 caller-binding class template could not be frozen");
                }
            } catch (ClassNotFoundException error) {
                throw new IllegalStateException("the pinned JDK 17 caller-binding implementation is unavailable", error);
            }
            // Resolve this before the native sink is enforced so violation reporting cannot trigger
            // lazy reflection or MethodHandle setup while handling a rejected definition.
            try {
                runtimeDispatchInvalidator();
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("runtime dispatch invalidation cannot be prepared", error);
            }
        }
        Path output = Path.of(outputSetting).toAbsolutePath().normalize();
        observationOutput = output;
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                includePrefixes,
                probeClass,
                marker,
                maximumClasses,
                runtimeGuardEnabled,
                launchPolicy.embeddedHostEnabled());

        transformer.attachInstrumentation(instrumentation);
        ACTIVE_TRANSFORMER.set(transformer);
        if (runtimeGuardEnabled) {
            RuntimeClassOriginIndex.warmClassOriginFilesystemPath();
        }
        if (runtimeGuardEnabled && !nativePinRuntimeTransformer(transformer)) {
            throw new IllegalStateException("native runtime gates could not pin the active class transformer");
        }
        instrumentation.addTransformer(transformer, runtimeGuardEnabled);
        if (runtimeGuardEnabled) {
            RuntimeClassOriginIndex provisionalOrigins = RuntimeClassOriginIndex.captureProvisionalRuntimeOrigins(
                    instrumentation, maximumClasses, launchPolicy.embeddedHostEnabled());
            transformer.installInitialThreadOriginIndex(provisionalOrigins);
            System.out.println("RS_FABRIC_RUNTIME_PROVISIONAL_ORIGIN_INDEX " + provisionalOrigins.summary());
            installThreadStartGate(instrumentation, transformer);
        }
        if (!runtimeGuardEnabled) {
            reportShutdownHook = new Thread(
                    PostMixinObserverAgent::writeObservationReportFromShutdownHook,
                    "rs-fabric-post-mixin-report");
            Runtime.getRuntime().addShutdownHook(reportShutdownHook);
        }
        System.err.printf("RS Fabric class observer active prefixes=%s probe=%s max=%d%n",
                includePrefixes, probeClass, maximumClasses);
    }

    /** Called by the system-loaded bridge at SERVER_STARTED, after startup class discovery. */
    public static void armRuntimeGuard() {
        requireLifecycleBridgeCaller("serverStarted");
        if (!runtimeGuardEnabled) {
            return;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            throw new IllegalStateException("runtime guard was requested without an active observer transformer");
        }
        if (RUNTIME_GUARD_ARMED.get()) {
            return;
        }
        transformer.warmObservationReport();
        System.out.println("RS_FABRIC_RUNTIME_OBSERVER_REPORT_PREWARMED");
        PostMixinClassFileTransformer.RuntimeGuardPreparation preparation =
                transformer.prepareRuntimeGuard(instrumentation);
        if (preparation == null) {
            throw new IllegalStateException("runtime origin inventory could not be prepared");
        }
        if (!freezeNativeModThreadOrigins(preparation.originIndex())) {
            transformer.failRuntimeGuardPreparation("native Mod thread-origin authority could not be frozen");
            throw new IllegalStateException("native Mod thread-origin authority could not be frozen");
        }
        if (!nativeArmRuntimePolicy(transformer, preparation.nativeOriginRules())) {
            transformer.failRuntimeGuardPreparation("native class and thread policy arm failed");
            throw new IllegalStateException("native runtime class and thread policy could not be armed");
        }
        transformer.publishRuntimeGuard(preparation);
        if (RUNTIME_GUARD_ARMED.compareAndSet(false, true)) {
            System.out.println("RS_FABRIC_RUNTIME_GUARD_BASELINE " + transformer.runtimeGuardBaselineSummary());
            System.out.println("RS_FABRIC_RUNTIME_GUARD_ARMED");
        }
    }

    /** Captures resolved Mod artifacts after loader freeze and before any Mod preLaunch entrypoint runs. */
    public static void prepareRuntimeModInventoryBeforeModPreLaunch() {
        if (!runtimeGuardEnabled) {
            return;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            throw new IllegalStateException("pre-Mixin Mod inventory hook has no active observer");
        }
        StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
        if (callerFrames.length < 2
                || !PostMixinClassFileTransformer.isExactFabricModPreLaunchInventoryCallsite(callerFrames[1])) {
            return;
        }
        synchronized (transformer) {
            if (transformer.provisionalModInventoryPrepared()) {
                if (!nativeModThreadOriginsFrozen()) {
                    transformer.signalObserverFailure(
                            "native Mod origin inventory was not frozen after its first Mixin-boundary capture");
                    throw new IllegalStateException("native Mod origin inventory is not frozen");
                }
                return;
            }
            if (!transformer.captureProvisionalModInventoryBeforeModPreLaunch(callerFrames)) {
                transformer.signalObserverFailure(
                        "complete Fabric Mod origin inventory unavailable before the first Mod preLaunch entrypoint");
                throw new IllegalStateException(
                        "complete Fabric Mod origin inventory was unavailable before Mod preLaunch");
            }
            RuntimeClassOriginIndex originIndex = transformer.provisionalModOriginIndex();
            if (originIndex == null || !freezeNativeModThreadOrigins(originIndex)) {
                transformer.signalObserverFailure("native Mod origin inventory could not be frozen before Mod startup");
                throw new IllegalStateException("native Mod origin inventory could not be frozen before Mod startup");
            }
        }
    }

    /** Seeds only Log4j's verified same-artifact direct lambda hosts before logger initialization. */
    public static void prepareRuntimeLog4jLambdaSeed(Object launcher) {
        if (!runtimeGuardEnabled) {
            return;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null || launcher == null) {
            throw new IllegalStateException("pre-logger lambda seed hook has no active observer context");
        }
        StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
        Class<?> providerClass = callerFrames.length > 1 ? callerFrames[1].getDeclaringClass() : null;
        boolean authenticated = callerFrames.length >= 3
                && providerClass != null
                && PostMixinClassFileTransformer.isExactFabricEarlyLambdaInventoryCallsite(callerFrames[1])
                && callerFrames[2].getDeclaringClass() == callerFrames[1].getDeclaringClass()
                && PostMixinClassFileTransformer.isExactFabricGameProviderInitializeCallsite(callerFrames[2]);
        if (!authenticated) {
            String observedStack = Arrays.stream(callerFrames)
                    .limit(6)
                    .map(frame -> frame.getClassName() + "." + frame.getMethodName() + frame.getDescriptor())
                    .toList()
                    .toString();
            throw new SecurityException(
                    "early Log4j lambda seed was not requested by Fabric logger setup: " + observedStack);
        }
        prewarmPhase8PlatformLoaderFixture();
        RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed =
                transformer.captureEarlyLog4jLambdaSeed(launcher, callerFrames);
        if (seed == null) {
            System.out.println("RS_FABRIC_RUNTIME_EARLY_LOG4J_LAMBDA_SEED_NOT_REQUIRED");
            return;
        }
        Class<?>[] lookupClasses = new Class<?>[seed.lookupHosts().size()];
        long[] lookupArtifactIds = new long[seed.lookupHosts().size()];
        for (int index = 0; index < seed.lookupHosts().size(); ++index) {
            RuntimeClassOriginIndex.RuntimeLambdaLookupHost host = seed.lookupHosts().get(index);
            lookupClasses[index] = host.lookupClass();
            lookupArtifactIds[index] = host.artifactId();
        }
        if (!nativeFreezeEarlyLog4jLambdaSeed0(
                seed.callerClass(),
                lookupClasses,
                lookupArtifactIds,
                seed.callerArtifactId(),
                seed.terminalFormatterClass(),
                seed.terminalFormatterArtifactId(),
                seed.parameterFormatterWarmupClass(),
                seed.parameterFormatterWarmupArtifactId(),
                seed.shutdownCallbackCancellableClass(),
                seed.shutdownCallbackCancellableArtifactId(),
                providerClass)) {
            throw new IllegalStateException("native early Log4j lambda seed could not be frozen");
        }
        System.out.println("RS_FABRIC_RUNTIME_EARLY_LOG4J_LAMBDA_SEED_FROZEN lookup_hosts="
                + seed.lookupHosts().size() + " caller_artifact_id=" + seed.callerArtifactId()
                + " formatter_artifact_id=" + seed.terminalFormatterArtifactId()
                + " parameter_formatter_artifact_id=" + seed.parameterFormatterWarmupArtifactId());
        prewarmTerminalLog4jFormatting(seed);
        prewarmLog4jShutdownCallbackLambda(seed);
    }

    private static void prewarmPhase8PlatformLoaderFixture() {
        if (!"hidden".equals(requireLaunchPolicy().phase8Probe())) {
            return;
        }
        try {
            ClassLoader platformLoader = ClassLoader.getPlatformClassLoader();
            Class<?> host = Class.forName(PHASE8_PLATFORM_LOADER_FIXTURE, false, platformLoader);
            String resourceName = PHASE8_PLATFORM_LOADER_FIXTURE.replace('.', '/') + ".class";
            java.net.URL resource = platformLoader.getResource(resourceName);
            if (host.getClassLoader() != platformLoader
                    || resource == null
                    || !"jrt".equals(resource.getProtocol())
                    || phase8PlatformLoaderProbeHost != null && phase8PlatformLoaderProbeHost != host) {
                throw new SecurityException("platform-loader fixture identity is not the exact JRT class");
            }
            phase8PlatformLoaderProbeHost = host;
            System.out.println("RS_FABRIC_PHASE8_PLATFORM_LOADER_FIXTURE_PRELOADED");
        } catch (ClassNotFoundException failure) {
            throw new IllegalStateException("platform-loader fixture could not be preloaded before guard arm", failure);
        }
    }

    /** Native exact-byte predicate shared with the production ClassLoader class-definition sink. */
    public static boolean phase8ExactPlatformJrtDefinitionForProbe(
            ClassLoader loader, String className, byte[] classBytes) {
        if (!runtimeGuardEnabled || !"hidden".equals(requireLaunchPolicy().phase8Probe())) {
            throw new SecurityException("platform JRT verification is restricted to the hidden-class live probe");
        }
        return nativeExactPlatformJrtDefinitionForProbe(loader, className, classBytes);
    }

    /** Warms Log4j formatting only while its exact startup lambda seed remains open. */
    private static void prewarmTerminalLog4jFormatting(
            RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed) {
        try {
            Class<?> factoryClass = seed.terminalFormatterClass();
            if (factoryClass == null
                    || !factoryClass.getName().equals(
                            "org.apache.logging.log4j.message.ParameterizedNoReferenceMessageFactory")
                    || factoryClass.getClassLoader() != seed.callerClass().getClassLoader()
                    || factoryClass.getModule() != seed.lookupModule()
                    || seed.terminalFormatterArtifactId() <= 0
                    || seed.terminalFormatterArtifactId() != seed.callerArtifactId()) {
                throw new SecurityException("captured Log4j formatter identity differs from the authenticated seed");
            }
            if (Class.forName(factoryClass.getName(), true, factoryClass.getClassLoader()) != factoryClass) {
                throw new SecurityException("Log4j formatter lookup returned a replacement class identity");
            }
            Object factory = factoryClass.getField("INSTANCE").get(null);
            Object message = factoryClass
                    .getMethod("newMessage", String.class, Object[].class)
                    .invoke(factory, new Object[] {
                        "runtime terminal shutdown formatter warmup {}", new Object[] {"ready"}
                    });
            if (message == null) {
                throw new IllegalStateException("Log4j returned no formatted terminal shutdown message");
            }
            System.out.println("RS_FABRIC_PHASE8_TERMINAL_LOGGING_FORMATTER_PREWARMED");
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException(
                    "could not prewarm Log4j formatting inside its authenticated startup lambda seed", failure);
        }
    }

    /** Links only Log4j 2.19.0's exact cancellation predicate while the startup seed is open. */
    private static void prewarmLog4jShutdownCallbackLambda(
            RuntimeClassOriginIndex.RuntimeLambdaArtifactSeed seed) {
        try {
            Class<?> cancellableClass = seed.shutdownCallbackCancellableClass();
            if (cancellableClass == null
                    || !LOG4J_SHUTDOWN_CANCELLABLE_CLASS.equals(cancellableClass.getName())
                    || cancellableClass.getClassLoader() != seed.callerClass().getClassLoader()
                    || cancellableClass.getModule() != seed.lookupModule()
                    || seed.shutdownCallbackCancellableArtifactId() <= 0
                    || !seed.permitsShutdownCallbackCancellableWarmup(cancellableClass, cancellableClass)
                    || !seed.originIndex().isTrustedPinnedBootstrapLoggerClass(
                            cancellableClass,
                            seed.pinnedBootstrapArtifactIds(),
                            seed.lookupModule())) {
                throw new SecurityException("RegisteredCancellable identity differs from the frozen Log4j seed");
            }
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(cancellableClass, MethodHandles.lookup());
            MethodHandle constructor = lookup.findConstructor(
                            cancellableClass,
                            MethodType.methodType(void.class, Runnable.class, Collection.class))
                    .asType(MethodType.methodType(Object.class, Runnable.class, Collection.class));
            MethodHandle cancel = lookup.findVirtual(cancellableClass, "cancel", MethodType.methodType(void.class))
                    .asType(MethodType.methodType(void.class, Object.class));
            Collection<Reference<Object>> registrations = new ArrayList<>();
            Object cancellable = (Object) constructor.invokeExact(
                    LOG4J_SHUTDOWN_LAMBDA_WARMUP_CALLBACK, (Collection) registrations);
            registrations.add(new SoftReference<>(cancellable));
            if (registrations.size() != 1) {
                throw new IllegalStateException("isolated shutdown-cancellation fixture was not singular");
            }
            cancel.invokeExact(cancellable);
            if (!registrations.isEmpty()) {
                throw new IllegalStateException("Log4j cancellation predicate did not remove its isolated hook");
            }
            System.out.println("RS_FABRIC_PHASE8_LOG4J_SHUTDOWN_CALLBACK_LAMBDA_PREWARMED");
        } catch (Throwable failure) {
            throw new IllegalStateException(
                    "could not link the exact pinned Log4j shutdown-cancellation lambda inside its seed window",
                    failure);
        }
    }

    /** Closes the cross-artifact Log4j exception before Fabric invokes any Mod preLaunch entrypoint. */
    public static void closeRuntimeLog4jLambdaSeed() {
        if (!runtimeGuardEnabled) {
            return;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            throw new IllegalStateException("Log4j seed closure has no active Fabric provider context");
        }
        StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
        boolean authenticated = callerFrames.length >= 3
                && PostMixinClassFileTransformer.isExactFabricEarlyLambdaInventoryCallsite(callerFrames[1])
                && callerFrames[2].getDeclaringClass() == callerFrames[1].getDeclaringClass()
                && PostMixinClassFileTransformer.isExactFabricGameProviderInitializeCallsite(callerFrames[2]);
        if (!authenticated) {
            throw new SecurityException("Log4j seed closure was not called by Fabric setupLogHandler completion");
        }
        int closure = transformer.beginEarlyLog4jLambdaSeedClose();
        if (closure < 0) {
            transformer.signalObserverFailure("Log4j seed closure would upgrade the runtime lifecycle read lock");
            throw new IllegalStateException("Log4j seed closure cannot run under the runtime lifecycle read lock");
        }
        if (!nativeCloseEarlyLog4jLambdaSeed0()) {
            transformer.signalObserverFailure("native Log4j seed closure was not authenticated");
            throw new IllegalStateException("native Log4j seed could not be closed after logger setup");
        }
        transformer.releaseEarlyLog4jLambdaSeedAfterNativeDrain(
                closure == 1,
                "RS_FABRIC_RUNTIME_EARLY_LOG4J_LAMBDA_SEED_CLOSED_AFTER_LOG_HANDLER");
    }

    /** Drops ClassLoader references when the embedded server has finished saving and stopping. */
    public static void disarmRuntimeGuard() {
        requireLifecycleBridgeCaller("serverStopped");
        RUNTIME_GUARD_ARMED.set(false);
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            if (runtimeGuardEnabled) {
                throw new IllegalStateException("runtime guard was disarmed without an active observer transformer");
            }
            return;
        }
        if (runtimeGuardEnabled) {
            transformer.prepareRuntimeGuardDisarm();
            if (!nativeCloseAndDrainClassDefinitions()) {
                throw new IllegalStateException("native class-definition admission could not reach a terminal drain");
            }
        }
        transformer.disarmRuntimeGuard();
        if (runtimeGuardEnabled && !nativePublishTerminalClassDefinitionAdmission()) {
            throw new IllegalStateException("native terminal class-definition admission could not be published");
        }
    }

    /** Writes and verifies the final report before the embedded JVM can be destroyed. */
    public static void writeObservationReport() {
        requireLifecycleBridgeCaller(
                "awaitEmbeddedServerExit",
                "awaitEmbeddedStartupFailureBeforeWorldOpen",
                "awaitEmbeddedStartupFailureAfterWorldSession");
        writeObservationReportInternal();
    }

    /** Authenticates a merged handler against the captured unique Mod origin and frozen class bytes. */
    public static boolean isTrustedMixinHandler(
            StackWalker.StackFrame frame, String expectedMixinClass, String expectedModId) {
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        return transformer != null
                && !nativeCurrentStackContainsUntrustedMixin()
                && transformer.isTrustedMixinHandler(frame, expectedMixinClass, expectedModId);
    }

    private static void writeObservationReportFromShutdownHook() {
        if (Thread.currentThread() != reportShutdownHook) {
            throw new IllegalStateException("observer report shutdown hook was invoked from an unexpected thread");
        }
        writeObservationReportInternal();
    }

    private static void writeObservationReportInternal() {
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        Path output = observationOutput;
        if (transformer == null || output == null) {
            throw new IllegalStateException("runtime observer report is not configured");
        }
        if (!REPORT_WRITTEN.compareAndSet(false, true)) {
            if (!Files.isRegularFile(output)) {
                throw new IllegalStateException("runtime observer report was marked written but is missing");
            }
            return;
        }
        if (!writeReport(output, transformer.reportJson())) {
            REPORT_WRITTEN.set(false);
            throw new IllegalStateException("runtime observer report could not be written: " + output);
        }
    }

    private static void requireLifecycleBridgeCaller(String... allowedMethods) {
        Class<?> bridge;
        try {
            bridge = Class.forName(
                    "dev.rsfabric.bridge.Phase4NativeEventBridge", false, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("runtime observer lifecycle bridge is unavailable", error);
        }
        Class<?> caller = CALLER_WALKER.walk(frames -> frames
                .map(StackFrame::getDeclaringClass)
                .filter(type -> type != PostMixinObserverAgent.class
                        && !type.getName().startsWith("java.lang.invoke.")
                        && !type.getName().startsWith("java.lang.reflect."))
                .findFirst()
                .orElse(null));
        if (caller != bridge
                || !isAllowedBridgeMethod(allowedMethods)) {
            throw new IllegalStateException("runtime observer lifecycle requires its internal bridge caller");
        }
    }

    private static boolean isAllowedBridgeMethod(String... allowedMethods) {
        return CALLER_WALKER.walk(frames -> frames
                .filter(frame -> frame.getDeclaringClass() == bridgeClass())
                .filter(frame -> !frame.getMethodName().equals("invokeRuntimeObserverLifecycle"))
                .map(StackFrame::getMethodName)
                .findFirst()
                .map(method -> Arrays.asList(allowedMethods).contains(method))
                .orElse(false));
    }

    private static Class<?> bridgeClass() {
        try {
            return Class.forName(
                    "dev.rsfabric.bridge.Phase4NativeEventBridge", false, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("runtime observer lifecycle bridge is unavailable", error);
        }
    }

    public static void beforeThreadStart(Thread thread, Runnable target) {
        if (threadObserverWarmup) {
            StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
            callerClasses(callerFrames);
            return;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            return;
        }
        StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
        Class<?>[] callerClasses = callerClasses(callerFrames);
        if (transformer.shouldRejectThreadStart(thread, target, callerClasses, callerFrames)) {
            throw new IllegalStateException(
                    "unverified Mod thread start was rejected before Thread.run(): " + thread.getName());
        }
    }

    private static Class<?>[] callerClasses(StackFrame[] callerFrames) {
        return Arrays.stream(callerFrames)
                .map(StackFrame::getDeclaringClass)
                .toArray(Class<?>[]::new);
    }

    /** Exercises native ThreadEnd cleanup for overridden run() and failed start0 paths. */
    public static void verifyThreadTargetAdmissionCleanupForProbe() {
        if (!"thread".equals(System.getProperty(PHASE8_PROBE_PROPERTY))) {
            throw new IllegalStateException("thread-admission cleanup probe is outside its fixed Phase 8 mode");
        }
        try {
            CompletableFuture.runAsync(() -> {
                Phase8AdmissionProbeThread failedStart = new Phase8AdmissionProbeThread("failed-start");
                if (!nativeArmPhase8ThreadStartFailure(failedStart)) {
                    throw new IllegalStateException("native Thread.start0 failure fixture was not armed");
                }
                try {
                    failedStart.start();
                    throw new IllegalStateException("injected Thread.start0 failure was not observed");
                } catch (SecurityException expected) {
                    if (expected.getMessage() == null
                            || !expected.getMessage().contains("injected Thread.start0 failure")) {
                        throw expected;
                    }
                }
                if (failedStart.getState() != Thread.State.NEW
                        || nativeThreadTargetAdmissionPresentForProbe(failedStart)) {
                    throw new IllegalStateException("failed Thread.start0 left a native target admission behind");
                }
                System.out.println("RS_FABRIC_PHASE8_FAILED_THREAD_START_ADMISSION_ROLLED_BACK");

                for (int index = 0; index < 8; index++) {
                    Phase8AdmissionProbeThread thread = new Phase8AdmissionProbeThread("override-run-" + index);
                    thread.start();
                    boolean admissionWasRecorded = nativeThreadTargetAdmissionPresentForProbe(thread);
                    thread.release();
                    try {
                        thread.join(10_000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("thread-admission cleanup probe was interrupted", interrupted);
                    }
                    if (!admissionWasRecorded || thread.isAlive()
                            || nativeThreadTargetAdmissionPresentForProbe(thread)) {
                        throw new IllegalStateException("ThreadEnd retained an overridden-run native admission");
                    }
                }
                System.out.println("RS_FABRIC_PHASE8_OVERRIDDEN_RUN_THREAD_ADMISSIONS_CLEANED count=8");
            }).get(30, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new IllegalStateException("native ThreadTargetAdmission lifecycle probe failed", failure);
        }
    }

    private static final class Phase8AdmissionProbeThread extends Thread {
        private final CountDownLatch release = new CountDownLatch(1);

        private Phase8AdmissionProbeThread(String suffix) {
            super("rs-fabric-phase8-admission-" + suffix);
        }

        @Override
        public void run() {
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void release() {
            release.countDown();
        }
    }

    public static void beforeHiddenClassDefinition(
            java.lang.invoke.MethodHandles.Lookup lookup, byte[] classBytes) {
        observeHiddenClassDefinition(
                lookup, classBytes, null, JDK17_HIDDEN_CLASS_FLAG, false, false, null, false, false, false);
    }

    private static void authorizeClassDefinition(
            Object definer,
            java.lang.invoke.MethodHandles.Lookup lookup,
            byte[] classBytes,
            String name,
            int classFlags,
            boolean initialize,
            Object classData,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean directMixinExtrasLocalRef,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory) {
        Class<?> lookupClass = lookup.lookupClass();
        ClassLoader loader = lookupClass.getClassLoader();
        java.security.ProtectionDomain protectionDomain = loader == null
                ? null
                : lookupClass.getProtectionDomain();
        nativeAuthorizeClassDefinition(
                definer,
                lookup,
                loader,
                name,
                classBytes,
                protectionDomain,
                initialize,
                classFlags,
                classData,
                directJdkBindCaller,
                directJdkJfrEventHandler,
                directMixinExtrasLocalRef,
                directJdkLambdaForm,
                directJdkLambdaMetafactory);
    }

    private static void cancelClassDefinition(Object definer) {
        nativeCancelClassDefinition(definer);
    }

    /** Synchronously latches a runtime requirement before the native sink throws to caller code. */
    private static void onNativeHiddenClassBypass() {
        if (!runtimeGuardEnabled) {
            return;
        }
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            throw new IllegalStateException("native class-definition gate has no active observer");
        }
        transformer.signalNativeClassDefinitionViolation("direct ClassLoader.defineClass0 bypass");
    }

    private static void observeHiddenClassDefinition(
            java.lang.invoke.MethodHandles.Lookup lookup,
            byte[] classBytes,
            String className,
            int classFlags,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            Class<?> directLambdaMetafactoryCaller,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean directMixinExtrasLocalRef) {
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null) {
            if (runtimeGuardEnabled) {
                throw new IllegalStateException("hidden-class gate has no active runtime observer");
            }
            return;
        }
        if (runtimeObserverWarmup) {
            transformer.warmClassDefinitionObserver();
            return;
        }
        StackFrame[] callerFrames = CALLER_WALKER.walk(CALLER_FRAMES);
        boolean verifiedMixinExtrasLocalRef = directMixinExtrasLocalRef
                && MixinExtrasLocalRefDefinition.isAuthorizedDefinition(
                        lookup,
                        className,
                        classBytes,
                        classFlags,
                        true,
                        callerFrames);
        boolean verifiedJdkGeneratedClass = isVerifiedJdkGeneratedClassCandidate(
                transformer.runtimeGuardDisarmed(),
                lookup.lookupClass(),
                directJdkLambdaForm,
                directJdkLambdaMetafactory,
                directJdkBindCaller,
                directJdkJfrEventHandler,
                verifiedMixinExtrasLocalRef);
        // Exact JDK generator paths and the pinned LocalRef path are authenticated from
        // bootstrap-visible caller frames above. Walking Mod provenance here reads the
        // startup artifact inventory and can re-enter arbitrary SecurityManager code
        // while the bootstrap gate is active.
        String untrustedMixin = verifiedJdkGeneratedClass
                ? null
                : transformer.untrustedMixinCaller(callerFrames);
        if (untrustedMixin != null && !verifiedJdkGeneratedClass) {
            if (!transformer.runtimeGuardDisarmed()) {
                transformer.signalNativeClassDefinitionViolation(
                        "hidden class generated by untrusted Mod Mixin " + untrustedMixin);
            } else {
                System.err.println("RS_FABRIC_POST_STOP_UNTRUSTED_MIXIN_HIDDEN_CLASS_REJECTED owner="
                        + untrustedMixin);
            }
            throw new IllegalStateException("hidden class generated by untrusted Mod Mixin was rejected");
        }
        if (transformer.shouldRejectClassDefinition(
                lookup,
                className,
                classBytes,
                classFlags,
                directJdkLambdaForm,
                directJdkLambdaMetafactory,
                directLambdaMetafactoryCaller,
                directJdkBindCaller,
                directJdkJfrEventHandler,
                verifiedMixinExtrasLocalRef)) {
            throw new IllegalStateException("runtime-generated class definition was rejected before execution");
        }
    }

    /**
     * Identifies generator paths that may reach the origin-specific definition policy below.
     * After SERVER_STOPPED, only the exact bootstrap LambdaForm path remains eligible: other
     * startup exceptions stay closed, and Mod Mixin provenance remains a veto for every other
     * hidden-class request.
     */
    static boolean isVerifiedJdkGeneratedClassCandidate(
            boolean runtimeGuardDisarmed,
            Class<?> lookupClass,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean verifiedMixinExtrasLocalRef) {
        if (lookupClass == null) {
            return false;
        }
        if (directJdkLambdaForm && lookupClass.getClassLoader() == null) {
            return true;
        }
        return !runtimeGuardDisarmed
                && (directJdkBindCaller
                        || directJdkJfrEventHandler
                        || verifiedMixinExtrasLocalRef);
    }

    /** Deterministic Phase 8 probe for a violation after Java queued a Rust event. */
    public static void invalidateRuntimeAssumptionForProbe() {
        requireBridgeProbeCaller("dispatch-race", "dispatchRustServerTick");
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null || !transformer.signalObserverFailure("queued dispatch admission race")) {
            throw new IllegalStateException("Phase 8 dispatch-race probe could not invalidate the runtime guard");
        }
    }

    /** Deterministic Phase 8 probe for a failure after LevelStorage opened its session. */
    public static void invalidateRuntimeAssumptionForStartupProbe() {
        requireBridgeProbeCaller("session-init-failure", "failPostSessionStartupProbe");
        PostMixinClassFileTransformer transformer = ACTIVE_TRANSFORMER.get();
        if (transformer == null
                || !transformer.signalObserverFailure("post-session startup failure probe")) {
            throw new IllegalStateException(
                    "Phase 8 post-session startup probe could not invalidate the runtime guard");
        }
    }

    private static void requireBridgeProbeCaller(String expectedProbe, String expectedBridgeMethod) {
        if (!expectedProbe.equals(requireLaunchPolicy().phase8Probe())
                || !CALLER_WALKER.walk(frames -> frames.anyMatch(frame ->
                        frame.getDeclaringClass().getName()
                                .equals("dev.rsfabric.bridge.Phase4NativeEventBridge")
                                && frame.getMethodName().equals(expectedBridgeMethod)))) {
            throw new IllegalStateException(
                    "Phase 8 runtime invalidation fixture requires the trusted Bridge method "
                            + expectedBridgeMethod);
        }
    }

    private static void installThreadStartGate(
            Instrumentation instrumentation,
            PostMixinClassFileTransformer transformer) {
        try {
            Path archivePath = Path.of(PostMixinObserverAgent.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(archivePath)) {
                throw new IllegalStateException("runtime thread guard needs a packaged observer agent jar");
            }
            Path gateArchivePath = archivePath.resolveSibling("rs-fabric-thread-start-gate.jar");
            if (!Files.isRegularFile(gateArchivePath)) {
                throw new IllegalStateException(
                        "runtime thread guard needs the isolated bootstrap gate archive: " + gateArchivePath);
            }
            bootstrapGateArchive = new JarFile(gateArchivePath.toFile());
            instrumentation.appendToBootstrapClassLoaderSearch(bootstrapGateArchive);
            Class<?> bootstrapGate = Class.forName(
                    "dev.rsfabric.frontend.observer.RuntimeThreadStartGate", true, null);
            MethodHandle handler = MethodHandles.lookup().findStatic(
                    PostMixinObserverAgent.class,
                    "beforeThreadStart",
                    MethodType.methodType(void.class, Thread.class, Runnable.class));
            MethodHandle hiddenClassHandler = MethodHandles.lookup().findStatic(
                    PostMixinObserverAgent.class,
                    "observeHiddenClassDefinition",
                    MethodType.methodType(
                            void.class,
                            java.lang.invoke.MethodHandles.Lookup.class,
                            byte[].class,
                            String.class,
                            int.class,
                            boolean.class,
                            boolean.class,
                            Class.class,
                            boolean.class,
                            boolean.class,
                            boolean.class));
            MethodHandle classDefinitionAuthorizer = MethodHandles.lookup().findStatic(
                    PostMixinObserverAgent.class,
                    "authorizeClassDefinition",
                    MethodType.methodType(
                            void.class,
                            Object.class,
                            java.lang.invoke.MethodHandles.Lookup.class,
                            byte[].class,
                            String.class,
                            int.class,
                            boolean.class,
                            Object.class,
                            boolean.class,
                            boolean.class,
                            boolean.class,
                            boolean.class,
                            boolean.class));
            MethodHandle classDefinitionCanceler = MethodHandles.lookup().findStatic(
                    PostMixinObserverAgent.class,
                    "cancelClassDefinition",
                    MethodType.methodType(void.class, Object.class));
            // Link the real observer callbacks before the final ClassDefiner sink is guarded. StackWalker
            // consumers and method references can cause HotSpot to generate hidden LambdaForms
            // on first use, so warming only the bootstrap gate's no-op MethodHandle call sites
            // would make the first guarded callback re-enter the hidden-class gate.
            threadObserverWarmup = true;
            try {
                beforeThreadStart(Thread.currentThread(), null);
            } finally {
                threadObserverWarmup = false;
            }
            MixinExtrasLocalRefDefinition.warmup();
            runtimeObserverWarmup = true;
            try {
                observeHiddenClassDefinition(
                        MethodHandles.lookup(), new byte[0], null, 0, false, false, null, false, false, false);
            } finally {
                runtimeObserverWarmup = false;
            }
            bootstrapGate.getMethod(
                            "install",
                            MethodHandle.class,
                            MethodHandle.class,
                            MethodHandle.class,
                            MethodHandle.class)
                    .invoke(null, handler, hiddenClassHandler, classDefinitionAuthorizer, classDefinitionCanceler);
            if (!instrumentation.isModifiableClass(Thread.class)) {
                throw new IllegalStateException("the Java runtime does not permit Thread.start instrumentation");
            }
            transformer.beginThreadStartGateInstallation();
            try {
                instrumentation.retransformClasses(Thread.class);
            } finally {
                transformer.finishThreadStartGateInstallation();
            }
            if (!transformer.threadStartGateInstalled()) {
                throw new IllegalStateException("Thread.start retransformation returned without the bootstrap gate");
            }
            if (runtimeGuardEnabled && !nativeEnableThreadStartGate()) {
                throw new IllegalStateException(
                        "the pinned JDK Thread.start0 native entry point could not be guarded");
            }
            Class<?> classDefinerClass = Class.forName(
                    "java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null);
            if (!instrumentation.isModifiableClass(classDefinerClass)) {
                throw new IllegalStateException(
                        "the Java runtime does not permit final hidden-class gate instrumentation");
            }
            transformer.beginHiddenClassGateInstallation();
            try {
                instrumentation.retransformClasses(classDefinerClass);
            } finally {
                transformer.finishHiddenClassGateInstallation();
            }
            if (!transformer.hiddenClassGateInstalled()) {
                throw new IllegalStateException(
                        "ClassDefiner retransformation returned without the final hidden-class gate");
            }
            if (!nativeEnableClassDefinitionGate()) {
                throw new IllegalStateException(
                        "native class-definition sink was not installed before the final Java gate");
            }
            System.err.println("RS_FABRIC_NATIVE_CLASS_DEFINITION_GATE_ENFORCING");
            System.err.println("RS_FABRIC_THREAD_START_GUARD_INSTALLED");
            System.err.println("RS_FABRIC_RUNTIME_BOOTSTRAP_GATES_INSTALLED thread_start=true hidden_class=true");
        } catch (URISyntaxException | ReflectiveOperationException | UnmodifiableClassException | IOException error) {
            throw new IllegalStateException("could not install the pre-execution Thread.start guard", error);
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
