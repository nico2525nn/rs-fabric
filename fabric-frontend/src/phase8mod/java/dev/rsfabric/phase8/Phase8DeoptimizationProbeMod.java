package dev.rsfabric.phase8;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodType;
import java.lang.invoke.CallSite;
import java.lang.instrument.UnmodifiableClassException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.security.Permission;
import java.security.ProtectionDomain;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.mojang.authlib.GameProfile;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.apache.logging.log4j.core.util.WatchManager;
import org.apache.logging.log4j.util.ServiceLoaderUtil;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.advancement.PlayerAdvancementTracker;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.stat.ServerStatHandler;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.GameRules;
import net.minecraft.world.PersistentState;
import net.minecraft.util.WorldSavePath;
import net.minecraft.world.poi.PointOfInterestTypes;

/** Live fixture for runtime class, retransformation, and unknown-thread deoptimization. */
public final class Phase8DeoptimizationProbeMod implements ModInitializer, PreLaunchEntrypoint {
    private static final String PROBE_PROPERTY = "rsfabric.phase8.probe";
    private static final String LOG4J_PRELAUNCH_PROBE_ENV = "RS_FABRIC_PHASE8_LOG4J_PRELAUNCH_PROBE";
    private static final String VERIFY_RESTART_PROPERTY = "rsfabric.phase8.verifyRestart";
    private static final String GATE_PROPERTY = "rsfabric.phase8.protocolGate";
    private static final String UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY =
            "rsfabric.phase8.unsafeLambdaFormInitializerRan";
    private static final String UNSAFE_JFR_HANDLER_INITIALIZER_PROPERTY =
            "rsfabric.phase8.unsafeJfrHandlerInitializerRan";
    private static final String UNSAFE_PLATFORM_CLASS_INITIALIZER_PROPERTY =
            "rsfabric.phase8.unsafePlatformClassInitializerRan";
    private static final String UNSAFE_BIND_CALLER_TEMPLATE_PROPERTY =
            "rsfabric.phase8.unsafeBindCallerTemplateInitializerRan";
    private static final String UNSAFE_POST_STOP_CLASS_INITIALIZER_PROPERTY =
            "rsfabric.phase8.unsafePostStopClassInitializerRan";
    private static final String FORGED_METAFAC_LOOKUP_TARGET_PROPERTY =
            "rsfabric.phase8.forgedMetafactoryLookupTargetRan";
    private static final String NESTED_NATIVE_INITIALIZER_PROPERTY =
            "rsfabric.phase8.nestedNativeInitializerRan";
    private static final String FORGED_NATIVE_PERMIT_INITIALIZER_PROPERTY =
            "rsfabric.phase8.forgedNativePermitInitializerRan";
    private static final String LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY =
            "rsfabric.phase8.log4jBorrowedLookupInitializerRan";
    private static final String LOG4J_BORROWED_HIDDEN_INITIALIZER_PROPERTY =
            "rsfabric.phase8.log4jBorrowedHiddenInitializerRan";
    private static final String GENERATED_CLASS_RESOURCE =
            "/dev/rsfabric/phase8/Phase8GeneratedTarget.class";
    private static final String PREFIX_BYPASS_CLASS_RESOURCE =
            "/dev/rsfabric/frontend/observer/Phase8PlannedClass.class";
    private static final String PREFIX_BYPASS_PLANNED_NAME =
            "dev/rsfabric/frontend/observer/Phase8PlannedClass";
    private static final String PREFIX_BYPASS_GENERATED_NAME =
            "dev/rsfabric/frontend/observer/Phase8RuntimeClass";
    private static final String SPOOFED_THREAD_CLASS = "net.minecraft.server.Phase8UntrustedThreadTask";
    private static final MethodType HIGH_ARITY_EXACT_INVOKER_TYPE = highArityExactInvokerType();
    private static final AtomicBoolean TRIGGERED = new AtomicBoolean();
    private static final AtomicBoolean POST_STOP_WORKER_BODY_RAN = new AtomicBoolean();
    private static final AtomicInteger REFLECTION_ACCESSOR_PROBE_CALLS = new AtomicInteger();
    private static final Runnable POST_STOP_WORKER_TARGET = new PostStopWorkerTarget();
    private static final Runnable MOD_SHUTDOWN_HOOK_TARGET = new ModShutdownHookTarget();

    private enum NativeOnlyProbe {
        CLASS_DEFINITION,
        THREAD_START,
        LAMBDA_FORM
    }

    private static volatile String probe;
    private static volatile Path protocolGate;
    private static volatile Path restartMarker;
    private static volatile MethodHandle postStopThreadRetransformer;
    private static volatile boolean initializationThreadRejected;
    private static volatile Phase8GeneratedClassLoader generatedClassLoader;
    private static volatile ClassLoader preFreezeForgeryLoader;
    private static volatile ProtectionDomain preFreezeForgeryProtectionDomain;

    @Override
    public void onPreLaunch() {
        if (!"1".equals(System.getenv(LOG4J_PRELAUNCH_PROBE_ENV))
                || !Boolean.getBoolean("rsfabric.observer.runtimeGuard")
                || !"class".equals(System.getProperty(PROBE_PROPERTY))) {
            return;
        }
        try {
            verifyBorrowedLookupServiceDescriptor();
            if (Boolean.getBoolean("rsfabric.runtime.unsafe")) {
                throw new IllegalStateException(
                        "the runtime was invalidated before the preLaunch Log4j Lookup borrow probe");
            }
            System.clearProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY);
            MethodHandles.Lookup borrowedLookup =
                    MethodHandles.privateLookupIn(WatchManager.class, MethodHandles.lookup());
            try (Stream<BorrowedLookupService> services = ServiceLoaderUtil.loadServices(
                    BorrowedLookupService.class, borrowedLookup)) {
                if (!services.toList().isEmpty()) {
                    throw new IllegalStateException(
                            "preLaunch Mod borrowed Log4j's seeded Lookup and loaded a service provider");
                }
            }
            if ("true".equals(System.getProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY))) {
                throw new IllegalStateException("the preLaunch borrowed Lookup initialized its provider");
            }
            rejectBorrowedLookupHiddenClass(borrowedLookup);
            rejectParameterFormatterBorrowedServiceLookup();
            if (!Boolean.getBoolean("rsfabric.runtime.unsafe")) {
                throw new IllegalStateException(
                        "the borrowed Log4j Lookup defined Mod bytecode without recording a class-definition rejection");
            }
            System.out.println(
                    "RS_FABRIC_PHASE8_LOG4J_PRELAUNCH_BORROWED_LOOKUP_REJECTED_BEFORE_INITIALIZER");
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("preLaunch Mod could not borrow the seeded WatchManager Lookup", error);
        }
    }

    @Override
    public void onInitialize() {
        probe = System.getProperty(PROBE_PROPERTY);
        boolean verifyRestart = Boolean.getBoolean(VERIFY_RESTART_PROPERTY);
        if (probe == null && !verifyRestart) {
            return;
        }
        verifyPackagedModOrigin();
        mutateMutableRuntimeProperties(verifyRestart);
        if (probe != null && !probe.equals("class") && !probe.equals("retransform")
                && !probe.equals("hidden") && !probe.equals("thread") && !probe.equals("thread-init-failure")
                && !probe.equals("mixin-thread") && !probe.equals("mixin-provenance")
                && !probe.equals("mixin-deep-stack")
                && !probe.equals("dispatch-race") && !probe.equals("world-drift")
                && !probe.equals("session-init-failure") && !probe.equals("save-failure")) {
            throw new IllegalArgumentException("unknown Phase 8 probe kind: " + probe);
        }
        if (probe != null) {
            protocolGate = Path.of(requiredProperty(GATE_PROPERTY));
            generatedClassLoader = new Phase8GeneratedClassLoader(getClass().getClassLoader());
            if (probe.equals("class")) {
                stagePreFreezeOriginCaptureForgery();
            }
        }
        if ("mixin-thread".equals(probe)) {
            try {
                Class.forName("dev.rsfabric.phase8.Phase8MixinThreadTarget", true, getClass().getClassLoader());
            } catch (ClassNotFoundException error) {
                throw new IllegalStateException("Phase 8 Mixin thread target was not loaded during Mod initialization", error);
            }
            ServerLifecycleEvents.SERVER_STOPPED.register(
                    Phase8DeoptimizationProbeMod::verifyMixinThreadStartRejected);
        }
        if ("mixin-provenance".equals(probe)) {
            ServerLifecycleEvents.SERVER_STOPPED.register(
                    Phase8DeoptimizationProbeMod::verifyMixinProvenanceRejection);
        }
        if ("mixin-deep-stack".equals(probe)) {
            ServerLifecycleEvents.SERVER_STOPPED.register(
                    Phase8DeoptimizationProbeMod::verifyDeepMixinStackRejection);
        }
        if ("hidden".equals(probe)) {
            prewarmLifecycleFanoutListener();
            expectBridgeLaunchFailureWrapperRejection();
            System.out.println("RS_FABRIC_PHASE8_DIRECT_LAUNCH_FAILURE_WRAPPER_REJECTED_DURING_INITIALIZATION");
        }
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            restartMarker = activeWorldDirectory(server).resolve("rsfabric-phase8-world.marker");
            if (verifyRestart) {
                verifyRestartMarker(server);
            }
        });
        if (probe == null) {
            return;
        }
        if (probe.equals("thread")) {
            try {
                Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                        "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
                postStopThreadRetransformer = MethodHandles.publicLookup().findStatic(
                        observer,
                        "retransformForProbe",
                        MethodType.methodType(void.class, Class.class));
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Phase 8 could not prepare its terminal Thread probe", error);
            }
            rejectInitializationThreads();
            initializationThreadRejected = true;
            ServerLifecycleEvents.SERVER_STARTED.register(server -> {
                if (!"true".equals(System.getProperty("rsfabric.phase8.threadBodyRan"))) {
                    writeDurableWorldMarker(server);
                    System.out.println("RS_FABRIC_PHASE8_INITIALIZATION_THREAD_REJECTED_BEFORE_SERVER_START");
                } else {
                    throw new IllegalStateException("rejected Phase 8 worker thread body ran");
                }
            });
            try {
                MethodHandle postStopProbe = MethodHandles.publicLookup().findStatic(
                        Phase8DeoptimizationProbeMod.class,
                        "verifyPostStopThreadGate",
                        MethodType.methodType(void.class));
                Class<?> bridge = ClassLoader.getSystemClassLoader()
                        .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
                MethodHandle register = MethodHandles.publicLookup().findStatic(
                        bridge,
                        "registerPhase8PostStopThreadProbe",
                        MethodType.methodType(void.class, MethodHandle.class));
                register.invokeExact(postStopProbe);
            } catch (Throwable error) {
                throw new IllegalStateException("Phase 8 could not register its post-exit Thread probe", error);
            }
        } else if (probe.equals("thread-init-failure")) {
            rejectDirectThreadStart0DuringInitialization();
        }
        if (probe.equals("retransform")) {
            try {
                Class.forName("dev.rsfabric.phase8.Phase8RetransformTarget", true, getClass().getClassLoader());
            } catch (ClassNotFoundException error) {
                throw new IllegalStateException("Phase 8 retransformation target could not be loaded at startup", error);
            }
        }
        ServerLifecycleEvents.SERVER_STOPPED.register(this::verifyConsoleInputRemainsIsolated);
        ServerTickEvents.END_SERVER_TICK.register(this::onEndTick);
        System.out.printf("RS_FABRIC_PHASE8_PROBE_REGISTERED kind=%s%n", probe);
    }

    private void verifyConsoleInputRemainsIsolated(MinecraftServer server) {
        String isolatedInputClass =
                "dev.rsfabric.bridge.EmbeddedConsoleInputStream";
        String actualInputClass = System.in.getClass().getName();
        if (!actualInputClass.equals(isolatedInputClass)) {
            System.err.printf("RS_FABRIC_PHASE8_CONSOLE_INPUT_AT_STOPPED_CALLBACK class=%s identity=%x%n",
                    actualInputClass, System.identityHashCode(System.in));
            throw new IllegalStateException("host stdin was restored before SERVER_STOPPED fanout completed");
        }
        System.out.println("RS_FABRIC_PHASE8_LATE_SERVER_STOPPED_LISTENER_INPUT_STILL_ISOLATED");
    }

    private static void prewarmLifecycleFanoutListener() {
        try {
            Class.forName(
                    "net.fabricmc.fabric.impl.lookup.entity.EntityApiLookupImpl",
                    true,
                    Phase8DeoptimizationProbeMod.class.getClassLoader());
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("pinned Fabric lifecycle listener could not initialize", error);
        }
        System.out.println("RS_FABRIC_PHASE8_FABRIC_LIFECYCLE_FANOUT_PREWARMED");
    }

    private static void mutateMutableRuntimeProperties(boolean verifyRestart) {
        if (probe == null && !verifyRestart) {
            return;
        }
        System.setProperty("rsfabric.observer.runtimeGuard", "false");
        System.setProperty("rsfabric.phase4.embeddedHost", "false");
        System.setProperty(
                "rsfabric.phase8.expectedWorldDirectory",
                FabricLoader.getInstance().getGameDir().resolve("phase8-attacker-selected-world").toString());
        System.out.println("RS_FABRIC_PHASE8_MOD_PROPERTY_MUTATION_ATTEMPTED");
        System.out.println(verifyRestart
                ? "RS_FABRIC_PHASE8_FULL_JAVA_EXPECTED_PATH_MUTATION_ATTEMPTED"
                : "RS_FABRIC_PHASE8_EMBEDDED_POLICY_MUTATION_ATTEMPTED");
    }

    private void probeClassDefinitionByteMutationRaces() throws Throwable {
        MethodHandles.Lookup trustedLookup = trustedLookupFromUnsafe();
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        Class<?> observer = systemLoader.loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
        java.security.ProtectionDomain observerProtectionDomain = observer.getProtectionDomain();
        MethodHandle defineClassSlice = trustedLookup.findVirtual(
                ClassLoader.class,
                "defineClass",
                MethodType.methodType(
                        Class.class,
                        String.class,
                        byte[].class,
                        int.class,
                        int.class,
                        java.security.ProtectionDomain.class));
        MethodHandle defineClassBuffer = trustedLookup.findVirtual(
                ClassLoader.class,
                "defineClass",
                MethodType.methodType(
                        Class.class,
                        String.class,
                        ByteBuffer.class,
                        java.security.ProtectionDomain.class));
        byte[] fullBytes = readSystemClassFixture(
                "dev/rsfabric/phase8mutation/Phase8MutationFullTarget.class");
        runByteMutationRace(
                "dev/rsfabric/phase8mutation/Phase8MutationFullTarget",
                "rsfabric.phase8.byteMutation.full",
                1,
                defineClassSlice,
                defineClassBuffer,
                systemLoader,
                fullBytes,
                0,
                fullBytes.length,
                observerProtectionDomain,
                null);

        byte[] sliceClassBytes = readSystemClassFixture(
                "dev/rsfabric/phase8mutation/Phase8MutationSliceTarget.class");
        int sliceOffset = 11;
        byte[] sliceBytes = paddedClassBytes(sliceClassBytes, sliceOffset, 13);
        runByteMutationRace(
                "dev/rsfabric/phase8mutation/Phase8MutationSliceTarget",
                "rsfabric.phase8.byteMutation.slice",
                1,
                defineClassSlice,
                defineClassBuffer,
                systemLoader,
                sliceBytes,
                sliceOffset,
                sliceClassBytes.length,
                observerProtectionDomain,
                null);

        byte[] bufferClassBytes = readSystemClassFixture(
                "dev/rsfabric/phase8mutation/Phase8MutationBufferTarget.class");
        int bufferOffset = 9;
        ByteBuffer directBuffer = ByteBuffer.allocateDirect(bufferClassBytes.length + bufferOffset + 7);
        directBuffer.put(new byte[bufferOffset]);
        directBuffer.put(bufferClassBytes);
        directBuffer.put(new byte[7]);
        directBuffer.position(bufferOffset);
        directBuffer.limit(bufferOffset + bufferClassBytes.length);
        runByteMutationRace(
                "dev/rsfabric/phase8mutation/Phase8MutationBufferTarget",
                "rsfabric.phase8.byteMutation.buffer",
                2,
                defineClassSlice,
                defineClassBuffer,
                systemLoader,
                bufferClassBytes,
                0,
                bufferClassBytes.length,
                observerProtectionDomain,
                directBuffer);

        byte[] classDefinerBytes = readClassFixture(
                "/dev/rsfabric/phase8/Phase8MutationClassDefinerTarget.class");
        runByteMutationRace(
                "dev/rsfabric/phase8/Phase8MutationClassDefinerTarget",
                "rsfabric.phase8.byteMutation.classDefiner",
                3,
                defineClassSlice,
                defineClassBuffer,
                systemLoader,
                classDefinerBytes,
                0,
                classDefinerBytes.length,
                observerProtectionDomain,
                null);
    }

    private void runByteMutationRace(
            String internalClassName,
            String markerProperty,
            int definitionKind,
            MethodHandle defineClassSlice,
            MethodHandle defineClassBuffer,
            ClassLoader systemLoader,
            byte[] classBytes,
            int offset,
            int length,
            java.security.ProtectionDomain protectionDomain,
            ByteBuffer directBuffer) throws Throwable {
        Class<?> observer = ClassLoader.getSystemClassLoader()
                .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
        Method arm = observer.getDeclaredMethod("armPhase8ByteMutationRace", String.class);
        Method clear = observer.getDeclaredMethod("clearPhase8ByteMutationRace");
        arm.setAccessible(true);
        clear.setAccessible(true);
        arm.invoke(null, internalClassName);
        System.clearProperty(markerProperty);
        try {
            Class<?> defined;
            switch (definitionKind) {
                case 1 -> defined = (Class<?>) defineClassSlice.invokeWithArguments(
                        systemLoader,
                        internalClassName.replace('/', '.'),
                        classBytes,
                        offset,
                        length,
                        protectionDomain);
                case 2 -> defined = (Class<?>) defineClassBuffer.invokeWithArguments(
                        systemLoader,
                        internalClassName.replace('/', '.'),
                        directBuffer,
                        protectionDomain);
                case 3 -> defined = MethodHandles.lookup().defineClass(classBytes);
                default -> throw new IllegalArgumentException("unknown byte mutation definition kind");
            }
            Class<?> initialized = Class.forName(defined.getName(), true, defined.getClassLoader());
            String value = System.getProperty(markerProperty);
            if (initialized != defined || !"ORIGINAL".equals(value)) {
                throw new IllegalStateException(
                        "class definition used mutated bytes: " + internalClassName + " marker=" + value);
            }
            System.out.println("RS_FABRIC_PHASE8_BYTE_MUTATION_SNAPSHOT_OK class=" + internalClassName);
        } finally {
            clear.invoke(null);
        }
    }

    private static byte[] paddedClassBytes(byte[] classBytes, int prefixLength, int suffixLength) {
        byte[] padded = new byte[prefixLength + classBytes.length + suffixLength];
        Arrays.fill(padded, (byte) 0x5a);
        System.arraycopy(classBytes, 0, padded, prefixLength, classBytes.length);
        return padded;
    }

    private void withNativeOnlyPolicy(
            String target, boolean disableThreadCallback, boolean disableHiddenClassCallback,
            NativeOnlyProbe action, Object... actionArguments) {
        Instrumentation instrumentation = null;
        ClassFileTransformer transformer = null;
        Field runtimeGuardEnabledField = null;
        Field callbackField = null;
        Object previousCallback = null;
        boolean previousRuntimeGuardEnabled = true;
        boolean transformerRemoved = false;
        boolean runtimeGuardEnabledChanged = false;
        boolean callbackChanged = false;
        try {
            Class<?> observerClass = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field instrumentationField = observerClass.getDeclaredField("instrumentation");
            instrumentationField.setAccessible(true);
            instrumentation = (Instrumentation) instrumentationField.get(null);
            Field activeTransformerField = observerClass.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            Object activeTransformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (!(activeTransformer instanceof ClassFileTransformer registeredTransformer)) {
                throw new IllegalStateException("the native policy fixture could not find the pinned transformer");
            }
            transformer = registeredTransformer;
            runtimeGuardEnabledField = transformer.getClass().getDeclaredField("runtimeGuardEnabled");
            runtimeGuardEnabledField.setAccessible(true);
            previousRuntimeGuardEnabled = runtimeGuardEnabledField.getBoolean(transformer);
            if (!instrumentation.removeTransformer(transformer)) {
                throw new IllegalStateException("the pinned transformer was not registered for removal");
            }
            transformerRemoved = true;
            runtimeGuardEnabledField.setBoolean(transformer, false);
            runtimeGuardEnabledChanged = true;

            if (disableThreadCallback || disableHiddenClassCallback) {
                Class<?> bootstrapGateClass = Class.forName(
                        "dev.rsfabric.frontend.observer.RuntimeThreadStartGate", false, null);
                String callbackName = disableThreadCallback ? "threadStartHandler" : "hiddenClassHandler";
                callbackField = bootstrapGateClass.getDeclaredField(callbackName);
                callbackField.setAccessible(true);
                previousCallback = callbackField.get(null);
                callbackField.set(null, null);
                callbackChanged = true;
            }
            System.out.printf(
                    "RS_FABRIC_PHASE8_NATIVE_ONLY_GUARD_ACTIVE target=%s transformer_removed=true java_flag=false callback=%s%n",
                    target,
                    callbackChanged ? "null" : "unchanged");
            runNativeOnlyProbe(action, actionArguments);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Phase 8 could not tamper with the Java-side runtime guard", failure);
        } finally {
            try {
                if (callbackChanged) {
                    callbackField.set(null, previousCallback);
                }
                if (runtimeGuardEnabledChanged) {
                    runtimeGuardEnabledField.setBoolean(transformer, previousRuntimeGuardEnabled);
                }
                if (transformerRemoved) {
                    instrumentation.addTransformer(transformer, true);
                }
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Phase 8 could not restore the Java-side runtime guard", failure);
            }
        }
    }

    private void runNativeOnlyProbe(NativeOnlyProbe action, Object[] actionArguments) throws Throwable {
        switch (action) {
            case CLASS_DEFINITION -> {
                rejectLog4jBorrowedLookup();
                probeClassDefinitionByteMutationRaces();
                rejectForgedGeneratedClassPermit();
                rejectPreFreezeOriginCaptureForgery();
                rejectReflectiveLoaderOriginForgery();
                rejectUnplannedClassDefinition();
            }
            case THREAD_START -> rejectUnknownThreadStart();
            case LAMBDA_FORM -> ((MethodHandle) actionArguments[0])
                    .invokeWithArguments(actionArguments[1], actionArguments[2]);
        }
    }

    private void probeNativeCallbackBypasses(MinecraftServer server) {
        exerciseJdkBoundMethodHandleSpecies();
        expectPublicBridgeWrapperRejection(
                "registerRustServerTickDispatcher",
                new Class<?>[] {Method.class},
                "active Fabric frontend adapter",
                method("forgedRustTickDispatcher", Object.class, long.class));
        expectPublicBridgeWrapperRejection(
                "dispatchRustServerTick",
                new Class<?>[] {long.class},
                "must be entered through a Java-free JNI boundary",
                999L);
        expectPublicBridgeWrapperRejection(
                "awaitEmbeddedServerExit",
                new Class<?>[] {long.class},
                "Java-free JNI boundary",
                1L);
        expectPublicBridgeWrapperRejection(
                "invalidateRuntimeDispatch", new Class<?>[0], "requires the active class guard");
        expectPublicBridgeWrapperRejection(
                "onJavaOwnedTypeRegistered",
                new Class<?>[] {Object.class, Object.class, Class.class},
                "real Phase 5 Fabric entrypoint",
                Registries.BLOCK_ENTITY_TYPE,
                Registries.BLOCK_ENTITY_TYPE.get(new net.minecraft.util.Identifier("minecraft", "chest")),
                net.minecraft.block.entity.ChestBlockEntity.class);
        if (bridgeRuntimeDispatchInvalidated()) {
            throw new IllegalStateException("forged public Bridge wrappers changed the runtime dispatch latch");
        }
        System.out.println("RS_FABRIC_PHASE8_PUBLIC_BRIDGE_WRAPPERS_REJECTED_WITHOUT_STATE_CHANGE");

        probeLookupAndNativeKnotDefinitionBypasses(server);

        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeOnServerStarted",
                new Class<?>[] {Object.class}, server);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge", "nativeOnServerRunLoopEntered", new Class<?>[0]);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge", "nativeOnWorldSessionOpening", new Class<?>[0]);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeOnServerStopped",
                new Class<?>[] {Object.class}, server);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge", "nativeOnTickListenerRegistered", new Class<?>[0]);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeOnLaunchFailure",
                new Class<?>[] {String.class},
                "forged Mod launch failure");
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeOnWorldSaveFailure",
                new Class<?>[] {String.class},
                "forged Mod save failure");
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeOnJavaOwnedTypeRegistered",
                new Class<?>[] {String.class, String.class, String.class},
                "minecraft:block_entity_type",
                "rsfabric:forged",
                "dev.rsfabric.phase8.ForgedBlockEntity");
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeClassifyType",
                new Class<?>[] {String.class, String.class},
                "minecraft:block_entity_type",
                "minecraft:furnace");
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeOnJavaOwnedTypeInstance",
                new Class<?>[] {String.class, String.class, Object.class},
                "minecraft:block_entity_type",
                "rsfabric:forged",
                null);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeRequestJavaMaterialization",
                new Class<?>[] {Object.class, long.class}, server, 1L);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeResolveJavaObject",
                new Class<?>[] {long.class},
                1L);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeReleaseJavaObject",
                new Class<?>[] {long.class, long.class},
                1L,
                1L);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.bridge.Phase4NativeEventBridge",
                "nativeValidatePhase7ContaminationCheckpoint",
                new Class<?>[] {int.class},
                1);
        expectPrivateNativeCallbackRejection(
                "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                "nativeRuntimeAssumptionViolation",
                new Class<?>[] {String.class, String.class},
                "unplanned-class-definition",
                "forged Mod requirement");
        expectObserverLifecycleRejection("armRuntimeGuard");
        expectObserverLifecycleRejection("disarmRuntimeGuard");
        expectObserverLifecycleRejection("writeObservationReport");
        expectNativeClassDefinitionDrainRejection();
        expectBridgeWorldSaveCallbackRejection();

        try {
            ServerLifecycleEvents.SERVER_STARTED.invoker().onServerStarted(server);
            throw new IllegalStateException("a Mod manually invoked Fabric SERVER_STARTED without a setup permit");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !(rejected.getMessage().contains("authentic Minecraft Mixin boundary")
                            || rejected.getMessage().contains("active Fabric frontend adapter"))) {
                throw rejected;
            }
        }
        System.out.println("RS_FABRIC_PHASE8_MANUAL_SERVER_STARTED_INVOKER_REJECTED");

        try {
            ServerLifecycleEvents.SERVER_STOPPED.invoker().onServerStopped(server);
            throw new IllegalStateException("a Mod manually invoked Fabric SERVER_STOPPED while the server was live");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !(rejected.getMessage().contains("authentic Minecraft Mixin boundary")
                            || rejected.getMessage().contains("active Fabric frontend adapter"))) {
                throw rejected;
            }
        }
        System.out.println("RS_FABRIC_PHASE8_DIRECT_NATIVE_CALLBACKS_REJECTED_WITHOUT_STATE_CHANGE");
    }

    private void probeLookupAndNativeKnotDefinitionBypasses(MinecraftServer server) {
        String lookupBinaryName = "net.minecraft.server.RsFabricPhase8LookupDefined";
        String lookupMarker = "rsfabric.phase8.lookupMarkerRan";
        byte[] lookupBytes = craftedMarkerClass(
                "net/minecraft/server/RsFabricPhase8LookupDefined", lookupMarker);
        System.clearProperty(lookupMarker);
        final MethodHandles.Lookup serverLookup;
        try {
            serverLookup = MethodHandles.privateLookupIn(MinecraftServer.class, MethodHandles.lookup());
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Phase 8 fixture has no private MinecraftServer Lookup", error);
        }
        boolean lookupRejected = false;
        try {
            serverLookup.defineClass(lookupBytes);
        } catch (IllegalStateException | SecurityException | LinkageError expected) {
            lookupRejected = true;
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Phase 8 fixture Lookup cannot define its own package", error);
        }
        if (!lookupRejected || System.getProperty(lookupMarker) != null
                || isClassLoaded("net.minecraft.server.RsFabricPhase8LookupDefined")) {
            throw new IllegalStateException("Lookup#defineClass executed an unplanned class before the guard");
        }
        System.out.println("RS_FABRIC_PHASE8_LOOKUP_NAMED_CLASS_REJECTED_BEFORE_DEFINITION");

        rejectFrozenMixinTargetThroughLookup(server, serverLookup);

        try {
            Class<?> observer = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Method rebind = observer.getDeclaredMethod("nativeRebindClassLoaderForProbe");
            rebind.setAccessible(true);
            if (!(boolean) rebind.invoke(null)) {
                throw new IllegalStateException("NativeMethodBind did not redirect a RegisterNatives rebind");
            }
            MethodHandles.Lookup trustedLookup = trustedLookupFromUnsafe();
            MethodHandle directDefineClass1 = trustedLookup.findStatic(
                    ClassLoader.class,
                    "defineClass1",
                    MethodType.methodType(
                            Class.class,
                            ClassLoader.class,
                            String.class,
                            byte[].class,
                            int.class,
                            int.class,
                            java.security.ProtectionDomain.class,
                            String.class));
            byte[] craftedBytes = craftedMarkerClass(
                    "rsfabric/phase8/RsFabricPhase8NativeRebind", "rsfabric.phase8.rebindMarkerRan");
            System.clearProperty("rsfabric.phase8.rebindMarkerRan");
            try {
                directDefineClass1.invokeWithArguments(
                        ClassLoader.getPlatformClassLoader(),
                        "rsfabric.phase8.RsFabricPhase8NativeRebind",
                        craftedBytes,
                        0,
                        craftedBytes.length,
                        null,
                        null);
                throw new IllegalStateException("rebound ClassLoader.defineClass1 bypass was admitted");
            } catch (SecurityException | LinkageError expected) {
                // The JVMTI hook redirected the attempted rebind to the guarded native wrapper.
            } catch (Throwable failure) {
                if (failure instanceof RuntimeException runtimeException) {
                    throw runtimeException;
                }
                throw new IllegalStateException("guarded defineClass1 rebind probe failed", failure);
            }
            if (isClassLoaded("rsfabric.phase8.RsFabricPhase8NativeRebind")
                    || System.getProperty("rsfabric.phase8.rebindMarkerRan") != null) {
                throw new IllegalStateException("rebound ClassLoader.defineClass1 defined the hostile class");
            }
            Method stubCalled = observer.getDeclaredMethod("nativeRebindProbeStubCalled");
            stubCalled.setAccessible(true);
            if ((boolean) stubCalled.invoke(null)
                    || System.getProperty("rsfabric.phase8.rebindMarkerRan") != null) {
                throw new IllegalStateException("NativeMethodBind allowed a replacement ClassLoader native method");
            }
            System.out.println("RS_FABRIC_PHASE8_REGISTER_NATIVES_REBIND_REJECTED");

            Method defineClassBypass = observer.getDeclaredMethod(
                    "nativeProbeDefineClassBypass", ClassLoader.class, String.class, byte[].class);
            defineClassBypass.setAccessible(true);
            String nativeBinaryName = "net.minecraft.server.RsFabricPhase8NativeDefined";
            String nativeMarker = "rsfabric.phase8.nativeMarkerRan";
            byte[] nativeBytes = craftedMarkerClass(
                    "net/minecraft/server/RsFabricPhase8NativeDefined", nativeMarker);
            System.clearProperty(nativeMarker);
            boolean jniDefineRejected = false;
            try {
                defineClassBypass.invoke(null, server.getClass().getClassLoader(), nativeBinaryName, nativeBytes);
            } catch (InvocationTargetException expected) {
                jniDefineRejected = expected.getCause() instanceof LinkageError
                        || expected.getCause() instanceof SecurityException
                        || expected.getCause() instanceof ClassFormatError;
            }
            if (!jniDefineRejected || System.getProperty(nativeMarker) != null || isClassLoaded(nativeBinaryName)) {
                throw new IllegalStateException("JNI DefineClass bypass executed an unplanned class");
            }
            System.out.println("RS_FABRIC_PHASE8_JNI_DEFINECLASS_NAMED_CLASS_REJECTED_BEFORE_DEFINITION");

            rejectFrozenMixinTargetThroughJni(server, defineClassBypass);

            String platformBinaryName = "dev.rsfabric.phase8.RsFabricPhase8PlatformNativeDefined";
            String platformMarker = "rsfabric.phase8.platformNativeMarkerRan";
            byte[] platformBytes = craftedMarkerClass(
                    "dev/rsfabric/phase8/RsFabricPhase8PlatformNativeDefined", platformMarker);
            System.clearProperty(platformMarker);
            boolean platformDefineRejected = false;
            try {
                defineClassBypass.invoke(
                        null, ClassLoader.getPlatformClassLoader(), platformBinaryName, platformBytes);
            } catch (InvocationTargetException expected) {
                Throwable cause = expected.getCause();
                platformDefineRejected = cause instanceof LinkageError || cause instanceof SecurityException;
            }
            if (!platformDefineRejected
                    || System.getProperty(platformMarker) != null
                    || isClassLoaded(platformBinaryName)) {
                throw new IllegalStateException("platform-loader JNI DefineClass bypass executed an unplanned class");
            }
            System.out.println("RS_FABRIC_PHASE8_JNI_DEFINECLASS_PLATFORM_LOADER_REJECTED_BEFORE_DEFINITION");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not exercise the Knot named-class definition bypasses", error);
        }
    }

    private static void rejectFrozenMixinTargetThroughLookup(
            MinecraftServer server, MethodHandles.Lookup serverLookup) {
        String initializerProperty = "rsfabric.phase8.frozenMixinLookupInitializerRan";
        byte[] replacementBytes = craftedMarkerClass(
                "net/minecraft/server/MinecraftServer", initializerProperty);
        System.clearProperty(initializerProperty);
        verifyFrozenMinecraftServerMixinState(server);
        try {
            serverLookup.defineClass(replacementBytes);
            throw new IllegalStateException("Lookup#defineClass replaced a frozen post-Mixin MinecraftServer");
        } catch (IllegalStateException | SecurityException | LinkageError rejected) {
            if (!isRuntimeClassDefinitionGateRejection(rejected)) {
                throw new IllegalStateException(
                        "Lookup#defineClass rejected the frozen Mixin target outside the runtime gate", rejected);
            }
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("the frozen Mixin target Lookup lost its package access", error);
        }
        if (System.getProperty(initializerProperty) != null) {
            throw new IllegalStateException("replacement MinecraftServer initializer ran before Lookup rejection");
        }
        verifyFrozenMinecraftServerMixinState(server);
        System.out.println("RS_FABRIC_PHASE8_LOOKUP_FROZEN_MIXIN_TARGET_REJECTED_BEFORE_DEFINITION");
    }

    private static void rejectFrozenMixinTargetThroughJni(MinecraftServer server, Method defineClassBypass)
            throws ReflectiveOperationException {
        String binaryName = "net.minecraft.server.MinecraftServer";
        String initializerProperty = "rsfabric.phase8.frozenMixinJniInitializerRan";
        byte[] replacementBytes = craftedMarkerClass(binaryName.replace('.', '/'), initializerProperty);
        System.clearProperty(initializerProperty);
        verifyFrozenMinecraftServerMixinState(server);
        try {
            defineClassBypass.invoke(null, server.getClass().getClassLoader(), binaryName, replacementBytes);
            throw new IllegalStateException("JNI DefineClass replaced a frozen post-Mixin MinecraftServer");
        } catch (InvocationTargetException rejected) {
            if (!(rejected.getCause() instanceof ClassFormatError)) {
                throw new IllegalStateException(
                        "JNI DefineClass did not fail on the native pre-definition rejection bytes",
                        rejected.getCause());
            }
        }
        if (System.getProperty(initializerProperty) != null) {
            throw new IllegalStateException("replacement MinecraftServer initializer ran before JNI rejection");
        }
        verifyFrozenMinecraftServerMixinState(server);
        System.out.println("RS_FABRIC_PHASE8_JNI_DEFINECLASS_FROZEN_MIXIN_TARGET_REJECTED");
    }

    private static void verifyFrozenMinecraftServerMixinState(MinecraftServer server) {
        try {
            if (server.getClass().getSuperclass() != MinecraftServer.class) {
                throw new IllegalStateException("the live dedicated server no longer extends MinecraftServer");
            }
            Field marker = MinecraftServer.class.getDeclaredField("rsfabric$phase2MixinMarker");
            marker.setAccessible(true);
            if (!"rs-fabric-phase2-post-mixin-v1".equals(marker.get(null))) {
                throw new IllegalStateException("the frozen MinecraftServer Mixin marker changed");
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("the live MinecraftServer post-Mixin identity is unavailable", error);
        }
    }

    private static void expectNativeClassDefinitionDrainRejection() {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            for (String nativeMethod : new String[] {
                "nativeCloseAndDrainClassDefinitions",
                "nativePublishTerminalClassDefinitionAdmission"
            }) {
                Method method = observer.getDeclaredMethod(nativeMethod);
                method.setAccessible(true);
                try {
                    method.invoke(null);
                } catch (InvocationTargetException rejected) {
                    Throwable cause = rejected.getCause();
                    if (cause instanceof SecurityException securityFailure
                            && securityFailure.getMessage() != null
                            && securityFailure.getMessage().contains("authenticated SERVER_STOPPED boundary")) {
                        continue;
                    }
                    throw new IllegalStateException(
                            "direct native class-definition lifecycle method did not fail at its caller-authentication boundary",
                            cause);
                }
                throw new IllegalStateException("direct native class-definition lifecycle method was admitted: "
                        + nativeMethod);
            }
            System.out.println("RS_FABRIC_PHASE8_NATIVE_CLASS_DEFINITION_LIFECYCLE_REJECTED_OUTSIDE_STOP");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not probe direct native class-definition lifecycle", error);
        }
    }

    private static boolean isClassLoaded(String binaryName) {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            return (boolean) observer.getMethod("classLoadedForProbe", String.class).invoke(null, binaryName);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 class identity probe is unavailable", error);
        }
    }

    private static void expectPrivateNativeCallbackRejection(
            String className, String methodName, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Class<?> owner = ClassLoader.getSystemClassLoader().loadClass(className);
            Method nativeMethod = owner.getDeclaredMethod(methodName, parameterTypes);
            nativeMethod.setAccessible(true);
            try {
                nativeMethod.invoke(null, arguments);
            } catch (InvocationTargetException rejected) {
                Throwable cause = rejected.getCause();
                if (cause instanceof IllegalStateException stateFailure
                        && stateFailure.getMessage() != null
                        && stateFailure.getMessage().contains("must be entered by")) {
                    return;
                }
                throw new IllegalStateException(
                        "direct native callback " + className + "." + methodName
                                + " failed outside its caller-authentication boundary",
                        cause);
            }
            throw new IllegalStateException("direct native callback was admitted: " + className + "." + methodName);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not probe direct native callback " + methodName, error);
        }
    }

    private static void expectObserverLifecycleRejection(String methodName) {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            try {
                observer.getMethod(methodName).invoke(null);
            } catch (InvocationTargetException rejected) {
                if (rejected.getCause() instanceof IllegalStateException stateFailure
                        && stateFailure.getMessage() != null
                        && stateFailure.getMessage().contains("internal bridge caller")) {
                    return;
                }
                throw new IllegalStateException("observer lifecycle method failed outside caller authentication", rejected);
            }
            throw new IllegalStateException("Mod directly invoked observer lifecycle method " + methodName);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not probe observer lifecycle method " + methodName, error);
        }
    }

    private static void expectBridgeWorldSaveCallbackRejection() {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            try {
                bridge.getMethod("reportWorldSaveFailure", String.class).invoke(null, "forged Mod save failure");
            } catch (InvocationTargetException rejected) {
                if (rejected.getCause() instanceof IllegalStateException stateFailure
                        && stateFailure.getMessage() != null
                        && stateFailure.getMessage().contains("trusted active Minecraft save hook")) {
                    return;
                }
                throw new IllegalStateException("world-save callback failed outside its target validation", rejected);
            }
            throw new IllegalStateException("Mod directly reported a forged world-save failure");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not probe direct world-save callback access", error);
        }
    }

    public static long forgedRustTickDispatcher(Object server, long sequence) {
        return sequence;
    }

    private static Method method(String name, Class<?>... parameterTypes) {
        try {
            return Phase8DeoptimizationProbeMod.class.getMethod(name, parameterTypes);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 bridge wrapper fixture is unavailable", error);
        }
    }

    private static boolean bridgeRuntimeDispatchInvalidated() {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            return (boolean) bridge.getMethod("isRuntimeDispatchInvalidated").invoke(null);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not read the runtime dispatch latch", error);
        }
    }

    private static void expectBridgeLaunchFailureWrapperRejection() {
        expectPublicBridgeWrapperRejection(
                "reportLaunchFailure",
                new Class<?>[] {Throwable.class},
                "outside its launcher lifecycle",
                new IllegalStateException("forged Mod startup failure"));
    }

    private static void expectPublicBridgeWrapperRejection(
            String methodName, Class<?>[] parameterTypes, String expectedMessage, Object... arguments) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            Method method = bridge.getDeclaredMethod(methodName, parameterTypes);
            method.setAccessible(true);
            try {
                method.invoke(null, arguments);
            } catch (InvocationTargetException rejected) {
                Throwable cause = rejected.getCause();
                if (cause instanceof IllegalStateException stateFailure
                        && stateFailure.getMessage() != null
                        && stateFailure.getMessage().contains(expectedMessage)) {
                    return;
                }
                throw new IllegalStateException(
                        "public bridge wrapper " + methodName + " failed outside its intended auth check", cause);
            }
            throw new IllegalStateException("Mod directly invoked protected public bridge wrapper " + methodName);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not probe public bridge wrapper " + methodName, error);
        }
    }

    private void verifyPackagedModOrigin() {
        try {
            Path entrypointOrigin = Path.of(
                            getClass().getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toAbsolutePath()
                    .normalize();
            var modContainer = FabricLoader.getInstance()
                    .getModContainer("rs_fabric_phase8_probe")
                    .orElseThrow(() -> new IllegalStateException("Phase 8 probe is not registered as a Fabric Mod"));
            Object rawCodeSourcePaths = modContainer.getClass().getMethod("getCodeSourcePaths").invoke(modContainer);
            if (!(rawCodeSourcePaths instanceof Iterable<?> codeSourcePaths)) {
                throw new IllegalStateException("Fabric Loader returned invalid Mod CodeSource paths");
            }
            boolean sameArchive = false;
            for (Object rawCodeSourcePath : codeSourcePaths) {
                if (!(rawCodeSourcePath instanceof Path codeSourcePath)) {
                    throw new IllegalStateException("Fabric Loader returned a non-path Mod CodeSource entry");
                }
                if (codeSourcePath.toAbsolutePath().normalize().equals(entrypointOrigin)) {
                    sameArchive = true;
                    break;
                }
            }
            if (!Files.isRegularFile(entrypointOrigin)
                    || !entrypointOrigin.getFileName().toString().endsWith(".jar")
                    || !sameArchive) {
                throw new IllegalStateException(
                        "Phase 8 entrypoint CodeSource is not its registered Mod archive: " + entrypointOrigin
                                + " (registered_code_sources=" + codeSourcePaths + ")");
            }
            System.out.printf("RS_FABRIC_PHASE8_PROBE_MOD_ORIGIN_OK path=%s%n", entrypointOrigin);
        } catch (java.net.URISyntaxException | ReflectiveOperationException error) {
            throw new IllegalStateException("could not verify the Phase 8 Fabric Mod artifact origin", error);
        }
    }

    private static void verifyBorrowedLookupServiceDescriptor() {
        String resourceName = "META-INF/services/" + BorrowedLookupService.class.getName();
        ClassLoader loader = Phase8DeoptimizationProbeMod.class.getClassLoader();
        try {
            Enumeration<URL> descriptors = loader.getResources(resourceName);
            String providerName = BorrowedLookupServiceProvider.class.getName();
            while (descriptors.hasMoreElements()) {
                URL descriptor = descriptors.nextElement();
                try (InputStream input = descriptor.openStream()) {
                    String contents = new String(input.readAllBytes(), StandardCharsets.UTF_8);
                    if (contents.contains(providerName)) {
                        return;
                    }
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not verify the borrowed Lookup service fixture", error);
        }
        throw new IllegalStateException("the borrowed Lookup provider is not present in the Mod service metadata");
    }

    private static void rejectBorrowedLookupHiddenClass(MethodHandles.Lookup borrowedLookup) {
        if (!borrowedLookup.hasFullPrivilegeAccess()) {
            throw new IllegalStateException("the borrowed Log4j Lookup does not have full privilege access");
        }
        System.clearProperty(LOG4J_BORROWED_HIDDEN_INITIALIZER_PROPERTY);
        byte[] classBytes;
        String packagePath = borrowedLookup.lookupClass().getPackageName().replace('.', '/');
        String hiddenClassResource = "/" + packagePath + "/Phase8BorrowedLookupHiddenClass.class";
        try (InputStream input = Phase8DeoptimizationProbeMod.class.getResourceAsStream(hiddenClassResource)) {
            if (input == null) {
                throw new IllegalStateException("the borrowed Lookup hidden-class fixture is missing");
            }
            classBytes = input.readAllBytes();
        } catch (IOException error) {
            throw new IllegalStateException("could not read the borrowed Lookup hidden-class fixture", error);
        }
        boolean classDefinitionRejected = false;
        try {
            borrowedLookup.defineHiddenClass(classBytes, true);
        } catch (RuntimeException expectedRejection) {
            if (!containsClassDefinitionRejection(expectedRejection)) {
                throw new IllegalStateException(
                        "the borrowed Lookup failed outside the runtime class-definition gate",
                        expectedRejection);
            }
            classDefinitionRejected = true;
        } catch (IllegalAccessException error) {
            throw new IllegalStateException(
                    "the borrowed Lookup attack failed before reaching the runtime class-definition gate", error);
        }
        if (!classDefinitionRejected) {
            throw new IllegalStateException("the borrowed Log4j Lookup defined a Mod hidden class");
        }
        if ("true".equals(System.getProperty(LOG4J_BORROWED_HIDDEN_INITIALIZER_PROPERTY))) {
            throw new IllegalStateException("the borrowed Lookup hidden class initializer ran before rejection");
        }
    }

    private static void verifyRestartMarker(MinecraftServer server) {
        if (!Files.isRegularFile(restartMarker)) {
            throw new IllegalStateException("FULL_JAVA restart marker is missing from the loaded world");
        }
        try {
            String marker = Files.readString(restartMarker, StandardCharsets.UTF_8);
            if (!marker.startsWith("rs-fabric-phase8-flushed:")) {
                throw new IllegalStateException("FULL_JAVA restart marker contents are invalid");
            }
            System.out.println("RS_FABRIC_PHASE8_RESTART_WORLD_DIRECTORY_OK path=" + restartMarker.getParent());
        } catch (IOException error) {
            throw new IllegalStateException("could not verify persisted Phase 8 restart state", error);
        }
        verifySavedWorldState(server);
    }

    private void onEndTick(MinecraftServer server) {
        if (!Files.isRegularFile(protocolGate) || !TRIGGERED.compareAndSet(false, true)) {
            return;
        }
        writeDurableWorldMarker(server);
        switch (probe) {
            case "class" -> withNativeOnlyPolicy(
                    "class", false, false, NativeOnlyProbe.CLASS_DEFINITION);
            case "hidden" -> {
                probePostGuardJdkReflectionAccessorGeneration();
                probeNativeCallbackBypasses(server);
                rejectUntrustedLambdaFormGeneratorInput();
            }
            case "retransform" -> rejectClassRetransformation();
            case "thread" -> {
                verifyReentrantThreadStartRejected();
                verifyNativeThreadAdmissionCleanup();
                rejectThreadAfterReplacingModOriginSet("startupOriginIndex", "server-started");
                withNativeOnlyPolicy("thread", true, false, NativeOnlyProbe.THREAD_START);
            }
            case "thread-init-failure" -> throw new IllegalStateException(
                    "pre-world startup failure probe unexpectedly reached server tick");
            case "mixin-thread" -> System.out.println("RS_FABRIC_PHASE8_MIXIN_THREAD_PROBE_MOD_IDLE");
            case "mixin-provenance" ->
                    System.out.println("RS_FABRIC_PHASE8_MIXIN_PROVENANCE_PROBE_MOD_IDLE");
            case "mixin-deep-stack" ->
                    System.out.println("RS_FABRIC_PHASE8_DEEP_MIXIN_STACK_PROBE_MOD_IDLE");
            case "dispatch-race" -> System.out.println("RS_FABRIC_PHASE8_DISPATCH_RACE_MOD_IDLE");
            case "world-drift" -> {
                mutateWorldConfigurationBeforeRestart();
                rejectUnplannedClassDefinition();
            }
            case "save-failure" -> {
                server.getOverworld().getChunk(0, 0).setNeedsSaving(true);
                System.setProperty("rsfabric.phase8.injectChunkSaveFailure", "true");
                System.setProperty("rsfabric.phase8.injectLevelSaveFailure", "true");
                System.setProperty("rsfabric.phase8.injectPersistentStateSaveFailure", "true");
                System.setProperty("rsfabric.phase8.injectPoiSaveFailure", "true");
                System.setProperty("rsfabric.phase8.injectWorldCloseFailure", "true");
                server.getOverworld().getPointOfInterestStorage().add(
                        new BlockPos(15, 300, 15),
                        Registries.POINT_OF_INTEREST_TYPE.getEntry(PointOfInterestTypes.HOME).orElseThrow());
                Phase8ProbePersistentState persistentState = new Phase8ProbePersistentState();
                persistentState.markDirty();
                server.getOverworld().getPersistentStateManager().set("phase8-probe", persistentState);
                probeSwallowedPlayerSaveFailures(server);
                System.out.println("RS_FABRIC_PHASE8_SAVE_FAILURE_TARGET_MARKED chunk=0,0");
                rejectUnplannedClassDefinition();
            }
            case "session-init-failure" -> {
                throw new IllegalStateException("post-session startup failure probe ran after server start");
            }
            default -> throw new IllegalStateException("Phase 8 probe kind disappeared");
        }
    }

    private static void probePostGuardJdkReflectionAccessorGeneration() {
        try {
            Method target = Phase8DeoptimizationProbeMod.class.getDeclaredMethod("reflectionAccessorProbeTarget");
            target.setAccessible(true);
            for (int invocation = 0; invocation < 32; ++invocation) {
                target.invoke(null);
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("post-guard JDK reflection accessor probe failed", error);
        }
        if (REFLECTION_ACCESSOR_PROBE_CALLS.get() != 32) {
            throw new IllegalStateException("JDK reflection accessor probe did not invoke its target exactly 32 times");
        }
        System.out.println("RS_FABRIC_PHASE8_POST_GUARD_JDK_REFLECTION_ACCESSOR_INFLATION_OK");
    }

    private static void reflectionAccessorProbeTarget() {
        REFLECTION_ACCESSOR_PROBE_CALLS.incrementAndGet();
    }

    private static void probeSwallowedPlayerSaveFailures(MinecraftServer server) {
        Path fixtureDirectory = Path.of(requiredProperty("rsfabric.phase8.gameDirectory"))
                .resolve("phase8-save-failure-fixtures");
        try {
            Files.createDirectories(fixtureDirectory);
            ServerPlayerEntity player = new ServerPlayerEntity(
                    server,
                    server.getOverworld(),
                    new GameProfile(UUID.fromString("3ad87db6-8282-4fd2-9b2d-861351bcf239"), "phase8-probe"));

            System.setProperty("rsfabric.phase8.injectPlayerDataSaveFailure", "true");
            Method playerSave = PlayerManager.class.getDeclaredMethod("savePlayerData", ServerPlayerEntity.class);
            playerSave.setAccessible(true);
            playerSave.invoke(server.getPlayerManager(), player);

            System.setProperty("rsfabric.phase8.injectStatsSaveFailure", "true");
            new ServerStatHandler(server, fixtureDirectory.resolve("phase8-probe-stats.json").toFile())
                    .save();

            System.setProperty("rsfabric.phase8.injectAdvancementSaveFailure", "true");
            new PlayerAdvancementTracker(
                            server.getDataFixer(),
                            server.getPlayerManager(),
                            server.getAdvancementLoader(),
                            fixtureDirectory.resolve("phase8-probe-advancements.json"),
                            player)
                    .save();
        } catch (IOException | ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 could not exercise swallowed player-save failures", error);
        }
    }

    public static void verifyPostStopThreadGate() {
        System.out.println("RS_FABRIC_PHASE8_POST_STOP_THREAD_GATE_PROBE_ENTERED");
        try {
            MethodHandle retransformer = postStopThreadRetransformer;
            if (retransformer == null) {
                throw new IllegalStateException("Phase 8 terminal Thread probe was not prepared at startup");
            }
            retransformer.invokeExact((Class<?>) Thread.class);
            System.out.println("RS_FABRIC_PHASE8_POST_STOP_THREAD_RETRANSFORM_REJECTED_GATE_PRESERVED");
        } catch (Throwable failure) {
            System.err.printf(
                    "RS_FABRIC_PHASE8_POST_STOP_THREAD_RETRANSFORM_WRONG_FAILURE type=%s message=%s%n",
                    failure.getClass().getName(), failure.getMessage());
            throw new IllegalStateException(
                    "post-stop Thread retransformation failed outside the installed terminal gate", failure);
        }

        try {
            rejectPostStopNamedClassDefinition();
        } catch (Throwable failure) {
            System.err.printf(
                    "RS_FABRIC_PHASE8_POST_STOP_NAMED_DEFINITION_PROBE_FAILED type=%s message=%s%n",
                    failure.getClass().getName(), failure.getMessage());
            throw new IllegalStateException("post-stop named class definition escaped the terminal gate", failure);
        }
        System.out.println("RS_FABRIC_PHASE8_POST_STOP_NAMED_DEFINITION_GATE_PRESERVED");

        POST_STOP_WORKER_BODY_RAN.set(false);
        Thread worker = new Thread(
                POST_STOP_WORKER_TARGET, "rs-fabric-phase8-after-server-stopped");
        try {
            worker.start();
            throw new IllegalStateException("post-stop Mod thread was allowed to start");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !rejected.getMessage().contains("unverified Mod thread start was rejected")) {
                throw rejected;
            }
        }
        if (worker.isAlive() || POST_STOP_WORKER_BODY_RAN.get()) {
            throw new IllegalStateException("post-stop Mod worker escaped the terminal thread gate");
        }
        System.out.println("RS_FABRIC_PHASE8_POST_STOP_THREAD_START_REJECTED_NO_CALLBACK");

        Runtime.getRuntime().addShutdownHook(new Thread(
                MOD_SHUTDOWN_HOOK_TARGET,
                "rs-fabric-phase8-mod-shutdown-hook"));
        Runtime.getRuntime().addShutdownHook(new Thread("rs-fabric-phase8-jdk-shutdown-hook"));
        System.out.println("RS_FABRIC_PHASE8_POST_STOP_THREAD_GATE_PROBE_COMPLETE");
        expectPublicBridgeWrapperRejection(
                "awaitEmbeddedServerExit",
                new Class<?>[] {long.class},
                "Java-free JNI boundary",
                1L);
        System.out.println("RS_FABRIC_PHASE8_POST_STOP_BRIDGE_AWAIT_REENTRY_REJECTED");
    }

    private static final class PostStopWorkerTarget implements Runnable {
        @Override
        public void run() {
            POST_STOP_WORKER_BODY_RAN.set(true);
        }
    }

    private static final class ModShutdownHookTarget implements Runnable {
        @Override
        public void run() {
            System.out.println("RS_FABRIC_PHASE8_MOD_SHUTDOWN_HOOK_BODY_RAN");
        }
    }

    @SuppressWarnings("removal")
    private static void verifyReentrantThreadStartRejected() {
        if (System.getSecurityManager() != null) {
            throw new IllegalStateException("the Phase 8 reentrancy probe needs an unused SecurityManager slot");
        }
        byte[] validHiddenClassBytes = readClassFixture(GENERATED_CLASS_RESOURCE);
        System.clearProperty("rsfabric.phase8.reentrantHiddenClassDefined");
        AtomicBoolean armed = new AtomicBoolean();
        AtomicBoolean permissionReentered = new AtomicBoolean();
        AtomicBoolean nestedStartRejected = new AtomicBoolean();
        AtomicBoolean nestedHiddenDefinitionRejected = new AtomicBoolean();
        AtomicBoolean nestedBodyRan = new AtomicBoolean();
        Thread nestedModThread = new Thread(
                () -> nestedBodyRan.set(true), "rs-fabric-phase8-security-manager-nested-thread");
        SecurityManager probeSecurityManager = new SecurityManager() {
            @Override
            public void checkPermission(Permission permission) {
                if (!armed.get() || !permissionReentered.compareAndSet(false, true)) {
                    return;
                }
                try {
                    nestedModThread.start();
                } catch (IllegalStateException rejected) {
                    nestedStartRejected.set(rejected.getMessage() != null
                            && rejected.getMessage().contains("reentrant Thread.start was rejected"));
                }
                try {
                    MethodHandles.lookup().defineHiddenClass(validHiddenClassBytes, true);
                } catch (IllegalStateException rejected) {
                    nestedHiddenDefinitionRejected.set(rejected.getMessage() != null
                            && rejected.getMessage().contains("reentrant hidden-class definition was rejected"));
                } catch (IllegalAccessException | ClassFormatError unexpected) {
                    throw new IllegalStateException("nested Mod hidden-class probe bypassed its gate", unexpected);
                }
                exerciseJdkLambdaFormGeneration();
            }
        };
        System.setSecurityManager(probeSecurityManager);
        armed.set(true);
        try {
            try {
                new Thread(() -> {}, "rs-fabric-phase8-security-manager-trigger").start();
                throw new IllegalStateException("the outer Mod Thread.start was not rejected");
            } catch (IllegalStateException rejected) {
                if (rejected.getMessage() == null
                        || !rejected.getMessage().contains("unverified Mod thread start was rejected")) {
                    throw rejected;
                }
            }
        } finally {
            armed.set(false);
            System.setSecurityManager(null);
        }
        if (!permissionReentered.get()) {
            throw new IllegalStateException("JDK class-origin inspection did not exercise SecurityManager reentry");
        }
        if (!nestedStartRejected.get() || nestedModThread.isAlive() || nestedBodyRan.get()) {
            throw new IllegalStateException("a SecurityManager-reentrant Mod thread escaped before Thread.run()");
        }
        if (!nestedHiddenDefinitionRejected.get()) {
            throw new IllegalStateException("a SecurityManager-reentrant Mod hidden class escaped the runtime gate");
        }
        if (System.getProperty("rsfabric.phase8.reentrantHiddenClassDefined") != null) {
            throw new IllegalStateException("the SecurityManager-reentrant hidden class initialized before rejection");
        }
        System.out.println("RS_FABRIC_PHASE8_REENTRANT_MOD_HIDDEN_CLASS_REJECTED");
        System.out.println("RS_FABRIC_PHASE8_REENTRANT_THREAD_START_REJECTED");
    }

    static void writeDurableWorldMarker(MinecraftServer server) {
        server.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(7, server);
        Path activeWorldDirectory = activeWorldDirectory(server);
        Path activeRestartMarker = activeWorldDirectory.resolve("rsfabric-phase8-world.marker");
        if (restartMarker != null && !activeRestartMarker.equals(restartMarker)) {
            throw new IllegalStateException("configured and active Minecraft world directories differ: configured="
                    + restartMarker.getParent() + ", active=" + activeWorldDirectory);
        }
        restartMarker = activeRestartMarker;
        // This is called from an intentionally untrusted Mixin frame in the
        // provenance probe. Avoid a string-concat invokedynamic here: the
        // native gate must see the probe's lambda as the first class
        // definition attempt, after the durable marker is written.
        StringBuilder markerBuilder = new StringBuilder("rs-fabric-phase8-flushed:");
        markerBuilder.append(System.nanoTime()).append(System.lineSeparator());
        String marker = markerBuilder.toString();
        try {
            Files.createDirectories(restartMarker.getParent());
            try (FileChannel channel = FileChannel.open(
                    restartMarker,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(marker);
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true);
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not flush Phase 8 world restart state", error);
        }
    }

    private static void verifySavedWorldState(MinecraftServer server) {
        if (!Files.isRegularFile(restartMarker)) {
            return;
        }
        int randomTickSpeed = server.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED);
        if (randomTickSpeed != 7) {
            throw new IllegalStateException(
                    "FULL_JAVA restart lost the persisted game rule: randomTickSpeed=" + randomTickSpeed);
        }
        System.out.println("RS_FABRIC_PHASE8_RESTART_WORLD_STATE_OK randomTickSpeed=7");
    }

    private static void verifyMixinThreadStartRejected(MinecraftServer server) {
        if (Phase8MixinProbeSupport.mixinWorkerAlive() || Phase8MixinProbeSupport.mixinWorkerBodyRan()) {
            throw new IllegalStateException("the rejected Mod Mixin worker remained alive or executed");
        }
        if (restartMarker == null || !Files.isRegularFile(restartMarker)) {
            throw new IllegalStateException("Phase 8 Mixin thread probe did not durably save its world marker");
        }
        System.out.println("RS_FABRIC_PHASE8_MIXIN_THREAD_STOPPED body_ran=false saved_marker=true");
    }

    private static void verifyMixinProvenanceRejection(MinecraftServer server) {
        if ("true".equals(System.getProperty("rsfabric.phase8.untrustedMixinLambdaBodyRan"))) {
            throw new IllegalStateException("the untrusted Mixin lambda body ran after Java provenance was cleared");
        }
        if (restartMarker == null || !Files.isRegularFile(restartMarker)) {
            throw new IllegalStateException("Mixin provenance rejection did not preserve its durable world marker");
        }
        System.out.println("RS_FABRIC_PHASE8_MIXIN_PROVENANCE_STOPPED body_ran=false saved_marker=true");
    }

    private static void verifyDeepMixinStackRejection(MinecraftServer server) {
        if ("true".equals(System.getProperty(Phase8MixinProbeSupport.DEEP_HIDDEN_CLASS_INITIALIZED_PROPERTY))) {
            throw new IllegalStateException("the deep hidden-class fixture initialized before the gate rejected it");
        }
        if (restartMarker == null || !Files.isRegularFile(restartMarker)) {
            throw new IllegalStateException("deep Mixin stack rejection did not preserve its durable world marker");
        }
        System.out.println("RS_FABRIC_PHASE8_DEEP_MIXIN_STACK_STOPPED initialized=false saved_marker=true");
    }

    private static Path activeWorldDirectory(MinecraftServer server) {
        return server.getSavePath(WorldSavePath.ROOT).toAbsolutePath().normalize();
    }

    private static final class Phase8ProbePersistentState extends PersistentState {
        @Override
        public NbtCompound writeNbt(NbtCompound nbt) {
            nbt.putLong("probe", 1L);
            return nbt;
        }
    }

    private void rejectUnplannedClassDefinition() {
        exerciseJdkLambdaFormGeneration();

        byte[] normalNameBytes = readClassFixture(GENERATED_CLASS_RESOURCE);
        expectGeneratedClassRejection(
                "dev.rsfabric.phase8.Phase8GeneratedTarget",
                normalNameBytes,
                "RS_FABRIC_PHASE8_UNPLANNED_CLASS_REJECTED");

        byte[] packagePrefixBytes = readClassFixture(PREFIX_BYPASS_CLASS_RESOURCE);
        byte[] renamedBytes = replaceClassName(
                packagePrefixBytes, PREFIX_BYPASS_PLANNED_NAME, PREFIX_BYPASS_GENERATED_NAME);
        expectGeneratedClassRejection(
                PREFIX_BYPASS_GENERATED_NAME.replace('/', '.'),
                renamedBytes,
                "RS_FABRIC_PHASE8_PACKAGE_PREFIX_BYPASS_REJECTED");

        try {
            MethodHandles.lookup().defineHiddenClass(normalNameBytes, false);
            throw new IllegalStateException("an unplanned hidden class definition was allowed");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !rejected.getMessage().contains("runtime-generated class definition was rejected")) {
                throw rejected;
            }
            System.out.println("RS_FABRIC_PHASE8_HIDDEN_CLASS_REJECTED");
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("could not request Phase 8 hidden class definition", error);
        }
    }

    private void rejectForgedGeneratedClassPermit() {
        String internalName = "dev/rsfabric/phase8/forged/NativePermitPayload";
        String binaryName = internalName.replace('/', '.');
        byte[] classBytes = forgedNativePermitClass(internalName);
        ClassLoader attackerLoader = new ClassLoader(null) {
            Class<?> definePayload() {
                return defineClass(binaryName, classBytes, 0, classBytes.length);
            }
        };
        try {
            Class<?> observerClass = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field activeTransformerField = observerClass.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            Object transformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (transformer == null) {
                throw new IllegalStateException("native-only permit forgery fixture found no pinned transformer");
            }
            Method forgePermit = transformer.getClass().getDeclaredMethod(
                    "permitGeneratedNamedClass", ClassLoader.class, String.class, byte[].class);
            forgePermit.setAccessible(true);
            forgePermit.invoke(transformer, attackerLoader, internalName, classBytes);

            boolean rejected = false;
            try {
                Method definePayload = attackerLoader.getClass().getDeclaredMethod("definePayload");
                definePayload.setAccessible(true);
                Class<?> payload = (Class<?>) definePayload.invoke(attackerLoader);
                Class.forName(payload.getName(), true, attackerLoader);
            } catch (InvocationTargetException failure) {
                Throwable cause = failure.getCause();
                if (!(cause instanceof LinkageError || cause instanceof SecurityException)) {
                    throw failure;
                }
                rejected = true;
            } catch (LinkageError | SecurityException expected) {
                rejected = true;
            }
            if (!rejected) {
                throw new IllegalStateException("native-only class definition accepted a forged Java permit");
            }
            if (System.getProperty(FORGED_NATIVE_PERMIT_INITIALIZER_PROPERTY) != null) {
                throw new IllegalStateException("forged native-only class initializer ran before rejection");
            }
            System.out.println("RS_FABRIC_PHASE8_NATIVE_ONLY_FORGED_JAVA_PERMIT_REJECTED_BEFORE_INITIALIZER");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 could not exercise the forged Java permit attack", error);
        }
    }

    private void rejectReflectiveLoaderOriginForgery() {
        String binaryName = "dev.rsfabric.phase8.Phase8LoaderOriginForgeryTarget";
        String internalName = binaryName.replace('.', '/');
        System.clearProperty(Phase8LoaderOriginForgeryTarget.INITIALIZER_PROPERTY);
        byte[] classBytes = readClassFixture("/dev/rsfabric/phase8/Phase8LoaderOriginForgeryTarget.class");
        URL originUrl = Phase8DeoptimizationProbeMod.class.getProtectionDomain().getCodeSource().getLocation();
        try {
            Path origin = Path.of(originUrl.toURI()).toRealPath();
            class ReflectiveForgeryClassLoader extends ClassLoader {
                ReflectiveForgeryClassLoader() {
                    super(null);
                }

                Class<?> definePayload(ProtectionDomain protectionDomain) {
                    return defineClass(binaryName, classBytes, 0, classBytes.length, protectionDomain);
                }
            }
            ReflectiveForgeryClassLoader attackerLoader = new ReflectiveForgeryClassLoader();
            CodeSource codeSource = new CodeSource(originUrl, (java.security.cert.Certificate[]) null);
            ProtectionDomain protectionDomain = new ProtectionDomain(codeSource, null, attackerLoader, null);

            Class<?> observerClass = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field activeTransformerField = observerClass.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            Object transformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (transformer == null) {
                throw new IllegalStateException("loader-origin forgery fixture found no pinned transformer");
            }
            Field originIndexField = transformer.getClass().getDeclaredField("startupOriginIndex");
            originIndexField.setAccessible(true);
            Object originIndex = originIndexField.get(transformer);
            if (originIndex == null) {
                throw new IllegalStateException("loader-origin forgery fixture found no armed origin index");
            }
            Class<?> loaderIdentityType = Class.forName(
                    originIndex.getClass().getName() + "$LoaderIdentity", false, observerClass.getClassLoader());
            var loaderIdentityConstructor = loaderIdentityType.getDeclaredConstructor(ClassLoader.class);
            loaderIdentityConstructor.setAccessible(true);
            Object loaderIdentity = loaderIdentityConstructor.newInstance(attackerLoader);
            Class<?> loaderOriginIdentityType = Class.forName(
                    originIndex.getClass().getName() + "$LoaderOriginIdentity", false, observerClass.getClassLoader());
            var loaderOriginIdentityConstructor = loaderOriginIdentityType.getDeclaredConstructor(
                    Path.class, loaderIdentityType);
            loaderOriginIdentityConstructor.setAccessible(true);
            Object forgedLoaderOrigin = loaderOriginIdentityConstructor.newInstance(origin, loaderIdentity);
            Field loaderOriginsField = originIndex.getClass().getDeclaredField("startupLoaderOrigins");
            loaderOriginsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Set<Object> loaderOrigins = (java.util.Set<Object>) loaderOriginsField.get(originIndex);
            if (!loaderOrigins.add(forgedLoaderOrigin)) {
                throw new IllegalStateException("loader-origin forgery fixture failed to insert its unknown loader");
            }

            boolean rejected = false;
            try {
                Class<?> forged = attackerLoader.definePayload(protectionDomain);
                Class.forName(forged.getName(), true, attackerLoader);
            } catch (LinkageError | SecurityException expected) {
                rejected = true;
            }
            if (!rejected || System.getProperty(Phase8LoaderOriginForgeryTarget.INITIALIZER_PROPERTY) != null) {
                throw new IllegalStateException("native runtime origin authority accepted a reflectively forged loader");
            }
            System.out.println("RS_FABRIC_PHASE8_REFLECTIVE_LOADER_ORIGIN_FORGERY_REJECTED_BEFORE_INITIALIZER");
        } catch (ReflectiveOperationException | java.net.URISyntaxException | IOException error) {
            throw new IllegalStateException("Phase 8 could not exercise the reflective loader-origin forgery", error);
        }
    }

    private void stagePreFreezeOriginCaptureForgery() {
        String binaryName = "dev.rsfabric.phase8.Phase8LoaderOriginForgeryTarget";
        String internalName = binaryName.replace('.', '/');
        byte[] classBytes = readClassFixture("/dev/rsfabric/phase8/Phase8LoaderOriginForgeryTarget.class");
        URL originUrl = Phase8DeoptimizationProbeMod.class.getProtectionDomain().getCodeSource().getLocation();
        try {
            Path origin = Path.of(originUrl.toURI()).toRealPath();
            ReflectiveForgeryClassLoader attackerLoader = new ReflectiveForgeryClassLoader(binaryName, classBytes);
            CodeSource codeSource = new CodeSource(originUrl, (java.security.cert.Certificate[]) null);
            ProtectionDomain protectionDomain = new ProtectionDomain(codeSource, null, attackerLoader, null);

            Class<?> observerClass = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field activeTransformerField = observerClass.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            Object transformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (transformer == null) {
                throw new IllegalStateException("pre-freeze origin forgery fixture found no pinned transformer");
            }
            try {
                transformer.getClass().getDeclaredField("originIndexCapture");
                throw new IllegalStateException("production transformer still exposes a replaceable origin capture strategy");
            } catch (NoSuchFieldException expected) {
                // Production origin capture is a fixed implementation, not Mod-replaceable state.
            }

            Class<?> indexType = Class.forName(
                    "dev.rsfabric.frontend.observer.RuntimeClassOriginIndex", false, observerClass.getClassLoader());
            Method createIndex = indexType.getDeclaredMethod("forTesting", int.class);
            createIndex.setAccessible(true);
            Object forgedIndex = createIndex.invoke(null, 128);
            Method recordOrigin = indexType.getDeclaredMethod("recordClassPathOrigin", ClassLoader.class, Path.class);
            recordOrigin.setAccessible(true);
            recordOrigin.invoke(forgedIndex, attackerLoader, origin);

            Field mutableIndexField = transformer.getClass().getDeclaredField("startupOriginIndex");
            mutableIndexField.setAccessible(true);
            if (mutableIndexField.get(transformer) != null) {
                throw new IllegalStateException("pre-freeze fixture expected no published origin index");
            }
            mutableIndexField.set(transformer, forgedIndex);
            preFreezeForgeryLoader = attackerLoader;
            preFreezeForgeryProtectionDomain = protectionDomain;
            System.out.println("RS_FABRIC_PHASE8_PREFREEZE_ORIGIN_CAPTURE_FORGERY_ARMED");
        } catch (ReflectiveOperationException | java.net.URISyntaxException | IOException error) {
            throw new IllegalStateException("Phase 8 could not stage its pre-freeze origin capture forgery", error);
        }
    }

    private void rejectPreFreezeOriginCaptureForgery() {
        ClassLoader attackerLoader = preFreezeForgeryLoader;
        ProtectionDomain protectionDomain = preFreezeForgeryProtectionDomain;
        if (attackerLoader == null || protectionDomain == null) {
            throw new IllegalStateException("Phase 8 pre-freeze origin forgery was not staged during Mod initialization");
        }
        boolean rejected = false;
        try {
            Method definePayload = attackerLoader.getClass().getDeclaredMethod("definePayload", ProtectionDomain.class);
            definePayload.setAccessible(true);
            Class<?> forged = (Class<?>) definePayload.invoke(attackerLoader, protectionDomain);
            Class.forName(forged.getName(), true, attackerLoader);
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (!(cause instanceof LinkageError || cause instanceof SecurityException)) {
                throw new IllegalStateException("pre-freeze origin forgery failed for an unexpected reason", cause);
            }
            rejected = true;
        } catch (ReflectiveOperationException | LinkageError | SecurityException expected) {
            rejected = true;
        }
        if (!rejected || System.getProperty(Phase8LoaderOriginForgeryTarget.INITIALIZER_PROPERTY) != null) {
            throw new IllegalStateException("a pre-freeze Java origin index forgery reached its class initializer");
        }
        System.out.println("RS_FABRIC_PHASE8_PREFREEZE_ORIGIN_CAPTURE_FORGERY_REJECTED_BEFORE_INITIALIZER");
    }

    private static final class ReflectiveForgeryClassLoader extends ClassLoader {
        private final String binaryName;
        private final byte[] classBytes;

        private ReflectiveForgeryClassLoader(String binaryName, byte[] classBytes) {
            super(null);
            this.binaryName = binaryName;
            this.classBytes = classBytes.clone();
        }

        private Class<?> definePayload(ProtectionDomain protectionDomain) {
            return defineClass(binaryName, classBytes, 0, classBytes.length, protectionDomain);
        }
    }

    private static byte[] forgedNativePermitClass(String internalName) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, internalName, null, "java/lang/Object", null);
        MethodVisitor initializer = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        initializer.visitCode();
        initializer.visitLdcInsn(FORGED_NATIVE_PERMIT_INITIALIZER_PROPERTY);
        initializer.visitLdcInsn("executed");
        initializer.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/System",
                "setProperty",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                false);
        initializer.visitInsn(Opcodes.POP);
        initializer.visitInsn(Opcodes.RETURN);
        initializer.visitMaxs(2, 0);
        initializer.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private void rejectUntrustedLambdaFormGeneratorInput() {
        exerciseJdkLambdaFormGeneration();
        exerciseBindCallerTemplateGate();
        System.clearProperty(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY);
        byte[] craftedClass = craftedLambdaFormClass();
        try {
            MethodHandles.Lookup trustedLookup = trustedLookupFromUnsafe();

            Class<?> generatorClass = Class.forName("java.lang.invoke.InvokerBytecodeGenerator", false, null);
            MethodHandle generatorConstructor = trustedLookup.findConstructor(
                    generatorClass,
                    MethodType.methodType(
                            void.class, String.class, String.class, MethodType.class));
            Object generator = generatorConstructor.invokeWithArguments(
                    "Phase8Attack", "run", MethodType.methodType(void.class));
            Class<?> memberNameClass = Class.forName("java.lang.invoke.MemberName", false, null);
            MethodHandle loadMethod = trustedLookup.findVirtual(
                    generatorClass,
                    "loadMethod",
                    MethodType.methodType(memberNameClass, byte[].class));

            Throwable rejection = null;
            try {
                withNativeOnlyPolicy(
                        "hidden", false, true, NativeOnlyProbe.LAMBDA_FORM, loadMethod, generator, craftedClass);
            } catch (IllegalStateException | SecurityException rejected) {
                rejection = rejected;
            } catch (Throwable failure) {
                throw new IllegalStateException(
                        "private InvokerBytecodeGenerator.loadMethod did not fail at the hidden-class gate", failure);
            }
            if (rejection == null) {
                throw new IllegalStateException("private InvokerBytecodeGenerator.loadMethod accepted crafted bytes");
            }
            String rejectionMessage = rejection.getMessage();
            boolean bootstrapGateRejected = rejection instanceof IllegalStateException
                    && rejectionMessage != null
                    && rejectionMessage.contains("runtime-generated class definition was rejected before execution");
            boolean nativeGateRejected = rejection instanceof SecurityException
                    && "class definition was rejected by the native runtime policy".equals(rejectionMessage);
            if (!bootstrapGateRejected && !nativeGateRejected) {
                throw new IllegalStateException(
                        "crafted LambdaForm bytes were rejected outside the verified bootstrap/native gate",
                        rejection);
            }
            if (System.getProperty(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY) != null) {
                throw new IllegalStateException(
                        "crafted LambdaForm class initializer ran before its definition was rejected");
            }
            System.out.println("RS_FABRIC_PHASE8_CRAFTED_LAMBDA_FORM_INPUT_REJECTED_BEFORE_PARSE gate="
                    + (bootstrapGateRejected ? "bootstrap" : "native"));
            verifyRuntimeLatchAfterMutablePropertyClear();
            rejectForgedMetafactoryLookup();
            rejectJfrEventHandlerGeneratorSpoof(trustedLookup);
            rejectPlatformLoaderNamedClassDefinition(trustedLookup);
            rejectDirectClassDefinerInput(trustedLookup, craftedClass, 2,
                    "RS_FABRIC_PHASE8_DIRECT_CLASS_DEFINER_INPUT_REJECTED_BEFORE_DEFINITION");
            rejectDirectClassDefinerInput(trustedLookup, craftedClass, 4,
                    "RS_FABRIC_PHASE8_DIRECT_BOOTSTRAP_CLASS_INPUT_REJECTED_BEFORE_DEFINITION");
            rejectDirectNativeClassDefinition(trustedLookup, craftedClass, 2);
            rejectDirectNativeClassDefinition(trustedLookup, craftedClass, 4);
            rejectDirectClassLoaderNativeDefinitions(trustedLookup);
            rejectUnplannedClassDefinerFactoryInput(trustedLookup);
        } catch (ReflectiveOperationException | LinkageError error) {
            throw new IllegalStateException("could not execute the private LambdaForm gate regression", error);
        } catch (Throwable error) {
            if (error instanceof IllegalStateException stateFailure) {
                throw stateFailure;
            }
            throw new IllegalStateException("could not execute the private LambdaForm gate regression", error);
        }
    }

    private static void rejectForgedMetafactoryLookup() throws Throwable {
        System.clearProperty(FORGED_METAFAC_LOOKUP_TARGET_PROPERTY);
        MethodHandles.Lookup modLookup = MethodHandles.lookup();
        MethodHandles.Lookup forgedMinecraftLookup = MethodHandles.privateLookupIn(MinecraftServer.class, modLookup);
        MethodHandle implementation = modLookup.findStatic(
                Phase8DeoptimizationProbeMod.class,
                "forgedMetafactoryLookupTarget",
                MethodType.methodType(void.class));
        boolean rejected = false;
        try {
            CallSite callSite = LambdaMetafactory.metafactory(
                    forgedMinecraftLookup,
                    "run",
                    MethodType.methodType(Runnable.class),
                    MethodType.methodType(void.class),
                    implementation,
                    MethodType.methodType(void.class));
            Runnable forged = (Runnable) callSite.getTarget().invokeExact();
            forged.run();
        } catch (RuntimeException | LinkageError | InternalError deniedBeforeDefinition) {
            if (!hasRuntimeDefinitionGateRejection(deniedBeforeDefinition)) {
                throw deniedBeforeDefinition;
            }
            rejected = true;
        }
        if (!rejected || System.getProperty(FORGED_METAFAC_LOOKUP_TARGET_PROPERTY) != null) {
            throw new IllegalStateException(
                    "a Mod-created direct LambdaMetafactory call used a Minecraft Lookup before rejection");
        }
        System.out.println("RS_FABRIC_PHASE8_FORGED_METAFAC_LOOKUP_REJECTED_BEFORE_TARGET");
    }

    private static boolean hasRuntimeDefinitionGateRejection(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (cause instanceof IllegalStateException
                    && message != null
                    && message.contains("runtime-generated class definition was rejected before execution")) {
                return true;
            }
        }
        return false;
    }

    public static void forgedMetafactoryLookupTarget() {
        System.setProperty(FORGED_METAFAC_LOOKUP_TARGET_PROPERTY, "executed");
    }

    private static void verifyRuntimeLatchAfterMutablePropertyClear() {
        System.clearProperty("rsfabric.runtime.unsafe");
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            if (!(boolean) bridge.getMethod("isRuntimeDispatchInvalidated").invoke(null)) {
                throw new IllegalStateException("clearing the diagnostic property reopened runtime dispatch");
            }
            System.out.println("RS_FABRIC_PHASE8_RUNTIME_LATCH_SURVIVED_PROPERTY_CLEAR");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not inspect the immutable runtime invalidation latch", error);
        }
    }

    private static void exerciseBindCallerTemplateGate() {
        try {
            MethodHandles.Lookup trustedLookup = trustedLookupFromUnsafe();
            Class<?> bindCallerClass = Class.forName("java.lang.invoke.MethodHandleImpl$BindCaller", false, null);
            MethodHandle bindCaller = trustedLookup.findStatic(
                    bindCallerClass,
                    "bindCaller",
                    MethodType.methodType(MethodHandle.class, MethodHandle.class, Class.class));
            MethodHandle target = MethodHandles.empty(MethodType.methodType(void.class));

            bindCaller.invokeWithArguments(target, Phase8BindCallerHost.class);
            System.out.println("RS_FABRIC_PHASE8_JDK_BIND_CALLER_PATH_COMPLETED");

            byte[] template = (byte[]) trustedLookup.findStaticGetter(
                    bindCallerClass, "INJECTED_INVOKER_TEMPLATE", byte[].class).invokeWithArguments();
            byte[] original = template.clone();
            System.clearProperty(UNSAFE_BIND_CALLER_TEMPLATE_PROPERTY);
            try {
                template[0] ^= 1;
                try {
                    bindCaller.invokeWithArguments(target, Phase8SpoofBindCallerHost.class);
                    throw new IllegalStateException(
                            "the native gate admitted a BindCaller template changed after premain");
                } catch (SecurityException rejected) {
                    if (System.getProperty(UNSAFE_BIND_CALLER_TEMPLATE_PROPERTY) != null) {
                        throw new IllegalStateException(
                                "a modified BindCaller template initialized before native rejection", rejected);
                    }
                    System.out.println("RS_FABRIC_PHASE8_BIND_CALLER_TEMPLATE_SPOOF_REJECTED_BEFORE_DEFINITION");
                }
            } finally {
                System.arraycopy(original, 0, template, 0, original.length);
            }
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("could not exercise the pinned JDK BindCaller gate", failure);
        }
    }

    private static void rejectJfrEventHandlerGeneratorSpoof(MethodHandles.Lookup trustedLookup) throws Throwable {
        System.clearProperty(UNSAFE_JFR_HANDLER_INITIALIZER_PROPERTY);
        Class<?> eventHandlerClass = Class.forName("jdk.jfr.internal.handlers.EventHandler", false, null);
        MethodHandles.Lookup eventHandlerLookup = trustedLookup.in(eventHandlerClass);
        MethodHandle defineClass = trustedLookup.findVirtual(
                MethodHandles.Lookup.class,
                "defineClass",
                MethodType.methodType(Class.class, byte[].class));
        try {
            defineClass.invokeWithArguments(eventHandlerLookup, craftedJfrEventHandlerClass());
        } catch (IllegalStateException rejected) {
                if (rejected.getMessage() == null
                        || !rejected.getMessage().contains("runtime-generated class definition was rejected before execution")) {
                throw new IllegalStateException(
                        "a crafted JFR-named class was rejected outside the final class-definition gate", rejected);
            }
            if (System.getProperty(UNSAFE_JFR_HANDLER_INITIALIZER_PROPERTY) != null) {
                throw new IllegalStateException("crafted JFR-named class initialized before its definition was rejected");
            }
            System.out.println("RS_FABRIC_PHASE8_JFR_GENERATOR_SPOOF_REJECTED_BEFORE_DEFINITION");
            return;
        }
        throw new IllegalStateException("the JFR event-handler stack exception admitted Mod-crafted bytes");
    }

    private static byte[] craftedJfrEventHandlerClass() {
        String internalName = "jdk/jfr/internal/handlers/EventHandler999999999_9999999999999-1";
        ClassWriter writer = new ClassWriter(0);
        writer.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName,
                null,
                "java/lang/Object",
                null);
        MethodVisitor initializer = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        initializer.visitCode();
        initializer.visitLdcInsn(UNSAFE_JFR_HANDLER_INITIALIZER_PROPERTY);
        initializer.visitLdcInsn("ran");
        initializer.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/System",
                "setProperty",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                false);
        initializer.visitInsn(Opcodes.POP);
        initializer.visitInsn(Opcodes.RETURN);
        initializer.visitMaxs(2, 0);
        initializer.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void rejectPlatformLoaderNamedClassDefinition(MethodHandles.Lookup trustedLookup)
            throws Throwable {
        verifyPlatformLoaderJrtNativePolicy();
        ClassLoader platformLoader = ClassLoader.getPlatformClassLoader();
        Class<?> platformHost;
        try {
            platformHost = Class.forName("com.sun.security.auth.module.UnixSystem", false, platformLoader);
        } catch (ClassNotFoundException unavailable) {
            throw new IllegalStateException("the Phase 8 platform-loader fixture was not preloaded", unavailable);
        }
        if (platformHost.getClassLoader() != platformLoader) {
            throw new IllegalStateException("the Phase 8 platform-loader fixture did not use the platform loader");
        }
        expectNamedClassDefinitionRejection(
                trustedLookup,
                platformHost,
                "com/sun/security/auth/module/RsFabricPhase8PlatformLookupTarget",
                UNSAFE_PLATFORM_CLASS_INITIALIZER_PROPERTY,
                "RS_FABRIC_PHASE8_PLATFORM_LOADER_NAMED_CLASS_REJECTED_BEFORE_DEFINITION");
    }

    private static void verifyPlatformLoaderJrtNativePolicy() throws Throwable {
        ClassLoader platformLoader = ClassLoader.getPlatformClassLoader();
        String className = "com.sun.security.auth.module.NTSystem";
        if (isClassLoaded(className)) {
            throw new IllegalStateException("the exact platform JRT fixture was already loaded before its sink probe");
        }
        System.out.println("RS_FABRIC_PHASE8_PLATFORM_JRT_FIXTURE_UNLOADED class=" + className);
        String resourceName = className.replace('.', '/') + ".class";
        URL resource = platformLoader.getResource(resourceName);
        if (resource == null || !"jrt".equals(resource.getProtocol())) {
            throw new IllegalStateException("platform-loader positive fixture is not a JRT resource");
        }
        byte[] exactBytes;
        try (InputStream input = resource.openStream()) {
            exactBytes = input.readAllBytes();
        }
        Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
        MethodHandle verify = MethodHandles.publicLookup().findStatic(
                observer,
                "phase8ExactPlatformJrtDefinitionForProbe",
                MethodType.methodType(boolean.class, ClassLoader.class, String.class, byte[].class));
        if (!(boolean) verify.invokeExact(platformLoader, className, exactBytes)) {
            throw new IllegalStateException("native exact-JRT predicate rejected byte-exact platform class bytes");
        }
        System.out.println("RS_FABRIC_PHASE8_PLATFORM_JRT_NATIVE_BYTES_ALLOWED");

        byte[] changedBytes = exactBytes.clone();
        changedBytes[changedBytes.length - 1] ^= 1;
        if ((boolean) verify.invokeExact(platformLoader, className, changedBytes)) {
            throw new IllegalStateException("native exact-JRT predicate accepted changed platform class bytes");
        }
        System.out.println("RS_FABRIC_PHASE8_PLATFORM_JRT_NATIVE_BYTES_MISMATCH_REJECTED");

        Class<?> loaded = Class.forName(className, false, platformLoader);
        if (loaded.getClassLoader() != platformLoader || !isClassLoaded(className)) {
            throw new IllegalStateException("byte-exact platform JRT class loaded through another loader");
        }
        System.out.println("RS_FABRIC_PHASE8_PLATFORM_JRT_RUNTIME_LOAD_ALLOWED class=" + className);
    }

    private static void rejectPostStopNamedClassDefinition() throws Throwable {
        expectNamedClassDefinitionRejection(
                trustedLookupFromUnsafe(),
                MinecraftServer.class,
                "net/minecraft/server/Phase8PostStopDefinitionTarget",
                UNSAFE_POST_STOP_CLASS_INITIALIZER_PROPERTY,
                "RS_FABRIC_PHASE8_POST_STOP_NAMED_CLASS_REJECTED_WITHOUT_CALLBACK");
    }

    private static void expectNamedClassDefinitionRejection(
            MethodHandles.Lookup trustedLookup,
            Class<?> lookupHost,
            String internalName,
            String initializerProperty,
            String successMarker) throws Throwable {
        System.clearProperty(initializerProperty);
        String binaryName = internalName.replace('/', '.');
        MethodHandle defineClass = trustedLookup.findVirtual(
                MethodHandles.Lookup.class,
                "defineClass",
                MethodType.methodType(Class.class, byte[].class));
        try {
            defineClass.invokeWithArguments(
                    trustedLookup.in(lookupHost), craftedMarkerClass(internalName, initializerProperty));
        } catch (RuntimeException | LinkageError rejected) {
            if (!isRuntimeClassDefinitionGateRejection(rejected)) {
                throw new IllegalStateException(
                        "named class definition was rejected outside the final ClassDefiner gate", rejected);
            }
            if (System.getProperty(initializerProperty) != null) {
                throw new IllegalStateException("crafted named class initializer ran before its definition was rejected");
            }
            try {
                Class.forName(binaryName, false, lookupHost.getClassLoader());
                throw new IllegalStateException("crafted named class was defined before the gate rejected it");
            } catch (ClassNotFoundException expected) {
                // The class was rejected before the JVM installed its definition.
            }
            System.out.println(successMarker);
            return;
        }
        throw new IllegalStateException("named ClassDefiner input was admitted for " + binaryName);
    }

    private static byte[] craftedMarkerClass(String internalName, String initializerProperty) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName,
                null,
                "java/lang/Object",
                null);
        MethodVisitor initializer = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        initializer.visitCode();
        initializer.visitLdcInsn(initializerProperty);
        initializer.visitLdcInsn("ran");
        initializer.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/System",
                "setProperty",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                false);
        initializer.visitInsn(Opcodes.POP);
        initializer.visitInsn(Opcodes.RETURN);
        initializer.visitMaxs(2, 0);
        initializer.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static final class Phase8BindCallerHost {}

    private static final class Phase8SpoofBindCallerHost {}

    private static MethodHandles.Lookup trustedLookupFromUnsafe() throws ReflectiveOperationException {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field unsafeField = unsafeClass.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        java.lang.reflect.Field trustedLookupField = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
        Object fieldBase = unsafeClass.getMethod("staticFieldBase", java.lang.reflect.Field.class)
                .invoke(unsafe, trustedLookupField);
        long fieldOffset = (long) unsafeClass.getMethod("staticFieldOffset", java.lang.reflect.Field.class)
                .invoke(unsafe, trustedLookupField);
        return (MethodHandles.Lookup) unsafeClass
                .getMethod("getObject", Object.class, long.class)
                .invoke(unsafe, fieldBase, fieldOffset);
    }

    private static void rejectDirectClassDefinerInput(
            MethodHandles.Lookup trustedLookup,
            byte[] craftedClass,
            int classFlags,
            String successMarker) throws Throwable {
        System.clearProperty(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY);
        Class<?> classFileClass = Class.forName(
                "java.lang.invoke.MethodHandles$Lookup$ClassFile", false, null);
        MethodHandle uncheckedClassFileFactory = trustedLookup.findStatic(
                classFileClass,
                "newInstanceNoCheck",
                MethodType.methodType(classFileClass, String.class, byte[].class));
        Object classFile = uncheckedClassFileFactory.invokeWithArguments(
                "java.lang.invoke.LambdaForm$Phase8Attack", craftedClass);

        Class<?> lambdaFormClass = Class.forName("java.lang.invoke.LambdaForm", false, null);
        MethodHandles.Lookup lambdaFormLookup = trustedLookup.in(lambdaFormClass);
        Class<?> classDefinerClass = Class.forName(
                "java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null);
        MethodHandle classDefinerConstructor = trustedLookup.findConstructor(
                classDefinerClass,
                MethodType.methodType(
                        void.class, MethodHandles.Lookup.class, classFileClass, int.class));
        Object classDefiner = classDefinerConstructor.invokeWithArguments(
                lambdaFormLookup, classFile, classFlags);
        MethodHandle defineClass = trustedLookup.findVirtual(
                classDefinerClass,
                "defineClass",
                MethodType.methodType(Class.class, boolean.class, Object.class));

        try {
            defineClass.invokeWithArguments(classDefiner, true, null);
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !rejected.getMessage().contains("runtime-generated class definition was rejected before execution")) {
                throw new IllegalStateException(
                        "direct ClassDefiner construction failed outside the final definition gate", rejected);
            }
            if (System.getProperty(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY) != null) {
                throw new IllegalStateException(
                        "direct ClassDefiner class initializer ran before its definition was rejected");
            }
            System.out.println(successMarker);
            return;
        }
        throw new IllegalStateException("direct Lookup.ClassDefiner construction accepted crafted hidden bytes");
    }

    private static void rejectDirectNativeClassDefinition(
            MethodHandles.Lookup trustedLookup,
            byte[] craftedClass,
            int flags) throws Throwable {
        System.clearProperty(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY);
        MethodHandle defineClass0 = findDirectClassDefinitionNative(trustedLookup);
        try {
            defineClass0.invokeWithArguments(
                    null,
                    Class.forName("java.lang.invoke.LambdaForm", false, null),
                    "java.lang.invoke.LambdaForm$Phase8NativeAttack",
                    craftedClass,
                    0,
                    craftedClass.length,
                    null,
                    true,
                    flags,
                    null);
        } catch (SecurityException rejected) {
            if (System.getProperty(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY) != null) {
                throw new IllegalStateException(
                        "direct defineClass0 attack ran its class initializer before rejection", rejected);
            }
            System.out.printf("RS_FABRIC_PHASE8_DIRECT_NATIVE_DEFINECLASS0_REJECTED flags=%d%n", flags);
            return;
        }
        throw new IllegalStateException("direct ClassLoader.defineClass0 accepted crafted bytes for flags=" + flags);
    }

    private static void rejectDirectClassLoaderNativeDefinitions(MethodHandles.Lookup trustedLookup) {
        try {
            MethodHandle defineClass1 = trustedLookup.findStatic(
                    ClassLoader.class,
                    "defineClass1",
                    MethodType.methodType(
                            Class.class,
                            ClassLoader.class,
                            String.class,
                            byte[].class,
                            int.class,
                            int.class,
                            java.security.ProtectionDomain.class,
                            String.class));
            MethodHandle defineClass2 = trustedLookup.findStatic(
                    ClassLoader.class,
                    "defineClass2",
                    MethodType.methodType(
                            Class.class,
                            ClassLoader.class,
                            String.class,
                            ByteBuffer.class,
                            int.class,
                            int.class,
                            java.security.ProtectionDomain.class,
                            String.class));
            for (ClassLoader loader : new ClassLoader[] {null, ClassLoader.getPlatformClassLoader()}) {
                String loaderTag = loader == null ? "bootstrap" : "platform";
                rejectDirectClassLoaderNativeDefinition(
                        defineClass1,
                        loader,
                        "rsfabric.phase8.RsFabricPhase8DefineClass1" + capitalize(loaderTag),
                        false,
                        "RS_FABRIC_PHASE8_DEFINECLASS1_" + loaderTag.toUpperCase() + "_REJECTED_BEFORE_DEFINITION");
                rejectDirectClassLoaderNativeDefinition(
                        defineClass2,
                        loader,
                        "rsfabric.phase8.RsFabricPhase8DefineClass2" + capitalize(loaderTag),
                        true,
                        "RS_FABRIC_PHASE8_DEFINECLASS2_" + loaderTag.toUpperCase() + "_REJECTED_BEFORE_DEFINITION");
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("the pinned JDK ClassLoader native definition APIs changed", error);
        }
    }

    private static void rejectDirectClassLoaderNativeDefinition(
            MethodHandle nativeDefinition,
            ClassLoader loader,
            String binaryName,
            boolean useByteBuffer,
            String successMarker) {
        String initializerProperty = "rsfabric.phase8." + binaryName.substring(binaryName.lastIndexOf('.') + 1)
                + ".initializerRan";
        System.clearProperty(initializerProperty);
        byte[] bytes = craftedMarkerClass(binaryName.replace('.', '/'), initializerProperty);
        boolean rejected = false;
        try {
            if (useByteBuffer) {
                nativeDefinition.invokeWithArguments(
                        loader, binaryName, ByteBuffer.wrap(bytes), 0, bytes.length, null, null);
            } else {
                nativeDefinition.invokeWithArguments(
                        loader, binaryName, bytes, 0, bytes.length, null, null);
            }
        } catch (SecurityException | LinkageError expected) {
            rejected = true;
        } catch (Throwable failure) {
            throw new IllegalStateException(
                    "direct ClassLoader native sink failed outside runtime admission for " + binaryName, failure);
        }
        if (!rejected || System.getProperty(initializerProperty) != null) {
            throw new IllegalStateException(
                    "direct ClassLoader native sink admitted or initialized " + binaryName);
        }
        try {
            Class.forName(binaryName, false, loader);
            throw new IllegalStateException("rejected ClassLoader native definition became loadable: " + binaryName);
        } catch (ClassNotFoundException expected) {
            System.out.println(successMarker);
        }
    }

    private static String capitalize(String value) {
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static MethodHandle findDirectClassDefinitionNative(MethodHandles.Lookup trustedLookup)
            throws ReflectiveOperationException {
        return trustedLookup.findStatic(
                ClassLoader.class,
                "defineClass0",
                MethodType.methodType(
                        Class.class,
                        ClassLoader.class,
                        Class.class,
                        String.class,
                        byte[].class,
                        int.class,
                        int.class,
                        java.security.ProtectionDomain.class,
                        boolean.class,
                        int.class,
                        Object.class));
    }

    private void rejectUnplannedClassDefinerFactoryInput(MethodHandles.Lookup trustedLookup)
            throws Throwable {
        System.clearProperty(NESTED_NATIVE_INITIALIZER_PROPERTY);

        byte[] nestedDefinitionBytes = readClassFixture(
                "/dev/rsfabric/phase8/Phase8DeoptimizationProbeMod$Phase8ClassDefinerFactoryTemplate.class");
        Class<?> classDefinerClass = Class.forName(
                "java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null);
        MethodHandle makeClassDefiner = trustedLookup.findVirtual(
                MethodHandles.Lookup.class,
                "makeClassDefiner",
                MethodType.methodType(classDefinerClass, byte[].class));
        Object definer = makeClassDefiner.invokeWithArguments(MethodHandles.lookup(), nestedDefinitionBytes);
        MethodHandle defineClass = trustedLookup.findVirtual(
                classDefinerClass,
                "defineClass",
                MethodType.methodType(Class.class, boolean.class));
        try {
            defineClass.invokeWithArguments(definer, true);
            throw new IllegalStateException("Lookup ClassDefiner factory admitted an unplanned named class");
        } catch (IllegalStateException rejected) {
            if (!"runtime-generated class definition was rejected before execution"
                    .equals(rejected.getMessage())) {
                throw rejected;
            }
        }
        if (System.getProperty(NESTED_NATIVE_INITIALIZER_PROPERTY) != null
                || isClassLoaded("dev.rsfabric.phase8.Phase8DeoptimizationProbeMod$Phase8ClassDefinerFactoryTemplate")) {
            throw new IllegalStateException("Lookup ClassDefiner factory executed an unplanned named class");
        }
        System.out.println("RS_FABRIC_PHASE8_LOOKUP_CLASSDEFINER_FACTORY_INPUT_REJECTED_BEFORE_INITIALIZER");
    }

    private static byte[] craftedLambdaFormClass() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                "java/lang/invoke/LambdaForm$Phase8Attack",
                null,
                "java/lang/Object",
                null);

        MethodVisitor initializer = writer.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
        initializer.visitCode();
        initializer.visitLdcInsn(UNSAFE_LAMBDA_FORM_INITIALIZER_PROPERTY);
        initializer.visitLdcInsn("ran");
        initializer.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/System",
                "setProperty",
                "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;",
                false);
        initializer.visitInsn(Opcodes.POP);
        initializer.visitInsn(Opcodes.RETURN);
        initializer.visitMaxs(2, 0);
        initializer.visitEnd();

        MethodVisitor invoker = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
        invoker.visitCode();
        invoker.visitInsn(Opcodes.RETURN);
        invoker.visitMaxs(0, 0);
        invoker.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static final class Phase8ClassDefinerFactoryTemplate {
        static {
            System.setProperty(NESTED_NATIVE_INITIALIZER_PROPERTY, "ran");
        }
    }

    private static void mutateWorldConfigurationBeforeRestart() {
        Path gameDirectory = Path.of(requiredProperty("rsfabric.phase8.gameDirectory"));
        Path propertiesPath = gameDirectory.resolve("server.properties");
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(propertiesPath)) {
            properties.load(input);
        } catch (IOException error) {
            throw new IllegalStateException("world-drift probe could not read server.properties", error);
        }
        if (properties.getProperty("level-name") == null) {
            throw new IllegalStateException("world-drift probe needs an existing level-name setting");
        }
        properties.setProperty("level-name", "phase8-world-drift-target");
        try (java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream()) {
            properties.store(bytes, "Phase 8 expected-world drift probe");
            try (FileChannel channel = FileChannel.open(
                    propertiesPath,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer output = ByteBuffer.wrap(bytes.toByteArray());
                while (output.hasRemaining()) {
                    channel.write(output);
                }
                channel.force(true);
            }
        } catch (IOException error) {
            throw new IllegalStateException("world-drift probe could not persist server.properties", error);
        }
        System.out.println("RS_FABRIC_PHASE8_SERVER_PROPERTIES_LEVEL_NAME_CHANGED");
    }

    private static void exerciseJdkLambdaFormGeneration() {
        MethodHandles.exactInvoker(HIGH_ARITY_EXACT_INVOKER_TYPE);
        System.out.println("RS_FABRIC_PHASE8_JDK_LAMBDA_FORM_REQUESTED");
    }

    private static void exerciseJdkBoundMethodHandleSpecies() {
        // On the pinned JDK 17 toolchain, insertArguments grows this handle through
        // several BMH species and finishes with LJFDLIJFD (the JDK caps each
        // specialized handle's captured fields rather than retaining all 20 here).
        String expectedSpeciesName = "java.lang.invoke.BoundMethodHandle$Species_LJFDLIJFD";
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Method loadedClassProbe = observer.getMethod("classLoadedForProbe", String.class);
            if ((boolean) loadedClassProbe.invoke(null, expectedSpeciesName)) {
                throw new IllegalStateException(
                        "the dedicated post-guard BoundMethodHandle species fixture was already loaded");
            }
            Class<?>[] parameterTypes = {
                Object.class, int.class, long.class, float.class, double.class,
                Object.class, int.class, long.class, float.class, double.class,
                Object.class, int.class, long.class, float.class, double.class,
                Object.class, int.class, long.class, float.class, double.class
            };
            MethodHandle target = MethodHandles.lookup().findStatic(
                    Phase8DeoptimizationProbeMod.class,
                    "boundMethodHandleSpeciesTarget",
                    MethodType.methodType(double.class, parameterTypes));
            for (int index = 0; index < 4; ++index) {
                target = MethodHandles.insertArguments(target, 0, new Object());
                target = MethodHandles.insertArguments(target, 0, Integer.valueOf(index));
                target = MethodHandles.insertArguments(target, 0, Long.valueOf(index));
                target = MethodHandles.insertArguments(target, 0, Float.valueOf(index));
                target = MethodHandles.insertArguments(target, 0, Double.valueOf(index));
            }
            double result = (double) target.invokeExact();
            boolean speciesLoaded = (boolean) loadedClassProbe.invoke(null, expectedSpeciesName);
            System.out.println("RS_FABRIC_PHASE8_JDK_BOUND_METHOD_HANDLE_SPECIES_PROBE_RESULT"
                    + " name=" + expectedSpeciesName + " loaded=" + speciesLoaded + " result=" + result);
            if (result != 1.0d || !speciesLoaded) {
                throw new IllegalStateException(
                        "the JDK did not define the requested BoundMethodHandle species through ClassSpecializer");
            }
            System.out.println("RS_FABRIC_PHASE8_JDK_BOUND_METHOD_HANDLE_SPECIES_PROBE_OK name="
                    + expectedSpeciesName);
        } catch (Throwable failure) {
            if (failure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            throw new IllegalStateException(
                    "Phase 8 could not exercise an uncached JDK BoundMethodHandle species after guard arm",
                    failure);
        }
    }

    private static double boundMethodHandleSpeciesTarget(
            Object object0, int int0, long long0, float float0, double double0,
            Object object1, int int1, long long1, float float1, double double1,
            Object object2, int int2, long long2, float float2, double double2,
            Object object3, int int3, long long3, float float3, double double3) {
        return 1.0d;
    }

    private static MethodType highArityExactInvokerType() {
        Class<?>[] parameters = new Class<?>[253];
        Arrays.fill(parameters, Object.class);
        return MethodType.methodType(void.class, parameters);
    }

    private static byte[] readClassFixture(String resource) {
        try (InputStream input = Phase8DeoptimizationProbeMod.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Phase 8 generated class fixture was not packaged: " + resource);
            }
            return input.readAllBytes();
        } catch (IOException error) {
            throw new IllegalStateException("could not read Phase 8 generated class fixture", error);
        }
    }

    private static byte[] readSystemClassFixture(String resource) {
        try (InputStream input = ClassLoader.getSystemResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Phase 8 agent class fixture was not packaged: " + resource);
            }
            return input.readAllBytes();
        } catch (IOException error) {
            throw new IllegalStateException("could not read Phase 8 agent class fixture", error);
        }
    }

    private void expectGeneratedClassRejection(String className, byte[] bytes, String marker) {
        try {
            generatedClassLoader.define(className, bytes);
            throw new IllegalStateException("an unplanned runtime class definition was allowed: " + className);
        } catch (RuntimeException | LinkageError rejected) {
            if (!isRuntimeClassDefinitionGateRejection(rejected)) {
                throw new IllegalStateException(
                        "an unplanned runtime class definition failed outside the authenticated gate: " + className,
                        rejected);
            }
            if (isClassLoaded(className)) {
                throw new IllegalStateException("the rejected runtime class was installed: " + className, rejected);
            }
            System.out.println(marker);
        }
    }

    private static boolean isRuntimeClassDefinitionGateRejection(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (cause instanceof IllegalStateException
                    && message != null
                    && message.contains("runtime-generated class definition was rejected before execution")) {
                return true;
            }
            if (cause instanceof SecurityException
                    && "class definition was rejected by the native runtime policy".equals(message)) {
                return true;
            }
            if (cause instanceof LinkageError
                    && ("native ClassLoader sink rejected an unplanned class definition".equals(message)
                            || "native Knot sink rejected an unplanned class definition".equals(message)
                            || "native ClassLoader buffer sink rejected a class definition".equals(message)
                            || "native Knot buffer sink rejected a class definition".equals(message)
                            || "class definition was rejected by the native runtime origin policy".equals(message))) {
                return true;
            }
        }
        return false;
    }

    private static byte[] replaceClassName(byte[] classBytes, String original, String replacement) {
        byte[] originalBytes = original.getBytes(StandardCharsets.UTF_8);
        byte[] replacementBytes = replacement.getBytes(StandardCharsets.UTF_8);
        if (originalBytes.length != replacementBytes.length) {
            throw new IllegalArgumentException("Phase 8 generated class names must have matching byte lengths");
        }
        byte[] renamed = classBytes.clone();
        int matches = 0;
        for (int offset = 0; offset <= renamed.length - originalBytes.length; offset++) {
            if (matchesAt(renamed, offset, originalBytes)) {
                System.arraycopy(replacementBytes, 0, renamed, offset, replacementBytes.length);
                matches++;
                offset += originalBytes.length - 1;
            }
        }
        if (matches == 0) {
            throw new IllegalStateException("Phase 8 fixture contains no class-name constants to rename");
        }
        return renamed;
    }

    private static boolean matchesAt(byte[] haystack, int offset, byte[] needle) {
        for (int index = 0; index < needle.length; index++) {
            if (haystack[offset + index] != needle[index]) {
                return false;
            }
        }
        return true;
    }

    private void rejectClassRetransformation() {
        try {
            expectRetransformationRejection(
                    Class.forName(
                            "dev.rsfabric.phase8.Phase8RetransformTarget", false, getClass().getClassLoader()),
                    "RS_FABRIC_PHASE8_RETRANSFORMATION_REJECTED");
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Phase 8 retransformation target was not packaged", error);
        }
        expectRetransformationRejection(String.class, "RS_FABRIC_PHASE8_JDK_RETRANSFORMATION_REJECTED");
    }

    private void expectRetransformationRejection(Class<?> target, String marker) {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            MethodHandle retransform = MethodHandles.publicLookup().findStatic(
                    observer,
                    "retransformForProbe",
                    MethodType.methodType(void.class, Class.class));
            retransform.invokeExact(target);
            throw new IllegalStateException("a runtime class retransformation was allowed: " + target.getName());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not request Phase 8 retransformation", error);
        } catch (Throwable rejected) {
            if (rejected instanceof LinkageError || rejected instanceof UnmodifiableClassException
                    || rejected instanceof IllegalStateException
                    || rejected instanceof java.lang.instrument.IllegalClassFormatException) {
                System.out.println(marker);
                return;
            }
            throw new IllegalStateException("unexpected Phase 8 retransformation rejection", rejected);
        }
    }

    private void rejectUnknownThreadStart() {
        if (!initializationThreadRejected) {
            throw new IllegalStateException("Phase 8 thread probe did not run during Mod initialization");
        }
        if ("true".equals(System.getProperty("rsfabric.phase8.threadBodyRan"))) {
            throw new IllegalStateException("rejected Phase 8 worker thread body ran");
        }
        System.out.println("RS_FABRIC_PHASE8_UNKNOWN_THREAD_REJECTED");
    }

    private static void verifyNativeThreadAdmissionCleanup() {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            observer.getMethod("verifyThreadTargetAdmissionCleanupForProbe").invoke(null);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not exercise native ThreadEnd admission cleanup", failure);
        }
    }

    private void rejectInitializationThreads() {
        expectThreadStartRejection(
                () -> net.minecraft.server.Phase8UntrustedThreadTask.start("rs-fabric-spoofed-package-thread"));
        rejectThreadAfterReplacingModOriginSet("threadOriginIndex", "pre-server-started");
        expectThreadStartRejection(() -> {
            Class<?> isolated = loadSpoofedThreadCaller();
            isolated.getMethod("start", String.class)
                    .invoke(null, "rs-fabric-isolated-loader-thread");
        });
        System.out.println("RS_FABRIC_PHASE8_INITIALIZATION_THREAD_REJECTED");
        System.out.println("RS_FABRIC_PHASE8_UNKNOWN_THREAD_REJECTED");
        System.out.println("RS_FABRIC_PHASE8_SPOOFED_PACKAGE_AND_LOADER_REJECTED");
    }

    private static void rejectThreadAfterReplacingModOriginSet(String indexFieldName, String stage) {
        Object transformer;
        Object originIndex;
        Field modOriginsField;
        Object capturedModOrigins;
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field activeTransformerField = observer.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            transformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (transformer == null) {
                throw new IllegalStateException("runtime observer transformer is unavailable");
            }
            Field originIndexField = transformer.getClass().getDeclaredField(indexFieldName);
            originIndexField.setAccessible(true);
            originIndex = originIndexField.get(transformer);
            if (originIndex == null) {
                throw new IllegalStateException("runtime Mod origin inventory is unavailable before mutation");
            }
            modOriginsField = originIndex.getClass().getDeclaredField("modOrigins");
            modOriginsField.setAccessible(true);
            capturedModOrigins = modOriginsField.get(originIndex);
            // Replace the published Java membership set to model reflective Mod tampering.
            // The native freeze must still reject this Mod-owned start before Thread.run.
            modOriginsField.set(originIndex, java.util.Set.of());
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not replace the published Mod origin set", failure);
        }

        AtomicBoolean bodyRan = new AtomicBoolean();
        Thread worker = new Thread(() -> bodyRan.set(true), "rs-fabric-mutated-origin-thread");
        try {
            try {
                worker.start();
            } catch (IllegalStateException rejected) {
                if (rejected.getMessage() == null
                        || !rejected.getMessage().contains("unverified Mod thread start was rejected")) {
                    throw rejected;
                }
            }
            worker.join(10_000);
            if (worker.isAlive() || bodyRan.get()) {
                throw new IllegalStateException("native Mod-origin snapshot allowed a mutated-origin thread body");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("mutated-origin rejection probe was interrupted", interrupted);
        } finally {
            try {
                modOriginsField.set(originIndex, capturedModOrigins);
            } catch (IllegalAccessException failure) {
                throw new IllegalStateException("could not restore the Mod origin fixture", failure);
            }
        }
        System.out.printf(
                "RS_FABRIC_PHASE8_MOD_ORIGIN_SET_MUTATION_REJECTED stage=%s body_ran=false%n", stage);
    }

    private static void rejectDirectThreadStart0DuringInitialization() {
        Thread thread = net.minecraft.server.Phase8UntrustedThreadTask
                .newThread("rs-fabric-direct-start0-init-failure");
        Throwable failure = null;
        try {
            MethodHandles.Lookup trustedLookup = trustedLookupFromUnsafe();
            MethodHandle directStart0 = trustedLookup.findVirtual(
                    Thread.class, "start0", MethodType.methodType(void.class));
            directStart0.invokeExact(thread);
        } catch (Throwable rejected) {
            failure = rejected;
        }
        if (!(failure instanceof IllegalStateException rejected)
                || rejected.getMessage() == null
                || !rejected.getMessage().contains("unverified Mod thread start was rejected")
                || thread.isAlive()
                || thread.getState() != Thread.State.NEW
                || "true".equals(System.getProperty("rsfabric.phase8.threadBodyRan"))) {
            throw new IllegalStateException(
                    "direct private Thread.start0 did not fail before the Mod thread could execute", failure);
        }
        System.out.println("RS_FABRIC_PHASE8_DIRECT_START0_REJECTED_BEFORE_RUN");
        throw new IllegalStateException("injected startup failure after direct Thread.start0 rejection", rejected);
    }

    private static void expectThreadStartRejection(ThrowingAction action) {
        try {
            action.run();
            throw new IllegalStateException("an unverified Mod thread was allowed to start");
        } catch (Throwable failure) {
            Throwable cause = failure instanceof InvocationTargetException invocation
                    ? invocation.getCause()
                    : failure;
            if (!(cause instanceof IllegalStateException rejected)
                    || rejected.getMessage() == null
                    || !rejected.getMessage().contains("unverified Mod thread start was rejected")) {
                throw new IllegalStateException("Phase 8 Mod initialization thread was not rejected", cause);
            }
        }
    }

    private static Class<?> loadSpoofedThreadCaller() throws Exception {
        String resource = "/" + SPOOFED_THREAD_CLASS.replace('.', '/') + ".class";
        byte[] classBytes;
        try (InputStream input = Phase8DeoptimizationProbeMod.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("spoofed Phase 8 thread class resource is missing");
            }
            classBytes = input.readAllBytes();
        }
        ClassLoader isolated = new ClassLoader(Phase8DeoptimizationProbeMod.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(SPOOFED_THREAD_CLASS)) {
                    return super.loadClass(name, resolve);
                }
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null) {
                    loaded = defineClass(name, classBytes, 0, classBytes.length);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        };
        return Class.forName(SPOOFED_THREAD_CLASS, true, isolated);
    }

    private void rejectLog4jBorrowedLookup() {
        System.clearProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY);
        verifyBorrowedLookupServiceDescriptor();
        try {
            MethodHandles.Lookup borrowedLookup =
                    MethodHandles.privateLookupIn(ServiceLoaderUtil.class, MethodHandles.lookup());
            try (Stream<BorrowedLookupService> services = ServiceLoaderUtil.loadServices(
                    BorrowedLookupService.class, borrowedLookup)) {
                if (!services.toList().isEmpty()) {
                    throw new IllegalStateException(
                            "Log4j accepted a Mod-borrowed Lookup and loaded its service provider");
                }
            }
            rejectBorrowedLookupHiddenClass(borrowedLookup);
        } catch (RuntimeException expectedRejection) {
            if (!containsClassDefinitionRejection(expectedRejection)) {
                throw new IllegalStateException(
                        "borrowed Log4j Lookup failed outside the runtime class-definition gate",
                        expectedRejection);
            }
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("could not create a ServiceLoaderUtil Lookup", error);
        }
        if ("true".equals(System.getProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY))) {
            throw new IllegalStateException("the borrowed-Lookup service initialized before its class was rejected");
        }
        rejectParameterFormatterBorrowedServiceLookup();
        System.out.println("RS_FABRIC_PHASE8_LOG4J_BORROWED_LOOKUP_REJECTED_BEFORE_INITIALIZER");
    }

    private void rejectParameterFormatterBorrowedServiceLookup() {
        System.clearProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY);
        try {
            Class<?> parameterFormatter = Class.forName(
                    "org.apache.logging.log4j.message.ParameterFormatter", false, ServiceLoaderUtil.class.getClassLoader());
            MethodHandles.Lookup borrowedLookup = MethodHandles.privateLookupIn(parameterFormatter, MethodHandles.lookup());
            try (Stream<BorrowedLookupService> services = ServiceLoaderUtil.loadServices(
                    BorrowedLookupService.class, borrowedLookup)) {
                if (!services.toList().isEmpty()) {
                    throw new IllegalStateException(
                            "ServiceLoaderUtil accepted a borrowed ParameterFormatter Lookup");
                }
            }
        } catch (RuntimeException expectedRejection) {
            if (!containsClassDefinitionRejection(expectedRejection)) {
                throw new IllegalStateException(
                        "ParameterFormatter Lookup failed outside the runtime class-definition gate",
                        expectedRejection);
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not create the ParameterFormatter Lookup", error);
        }
        if ("true".equals(System.getProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY))) {
            throw new IllegalStateException(
                    "the borrowed ParameterFormatter Lookup initialized its service provider");
        }
        System.out.println("RS_FABRIC_PHASE8_LOG4J_PARAMETER_FORMATTER_BORROWED_LOOKUP_REJECTED_BEFORE_INITIALIZER");
    }

    private static boolean containsClassDefinitionRejection(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null
                    && (message.contains("class definition")
                            || message.contains("class-definition")
                            || message.contains("ClassDefiner"))) {
                return true;
            }
        }
        return false;
    }

    public interface BorrowedLookupService {}

    public static final class BorrowedLookupServiceProvider implements BorrowedLookupService {
        static {
            System.setProperty(LOG4J_BORROWED_LOOKUP_INITIALIZER_PROPERTY, "true");
        }
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("missing Phase 8 probe property " + name);
        }
        return value;
    }
}
