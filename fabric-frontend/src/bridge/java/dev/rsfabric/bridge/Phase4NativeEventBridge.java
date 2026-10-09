package dev.rsfabric.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.StackWalker;
import java.lang.StackWalker.StackFrame;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Set;

/** Parent-loaded JNI target and lifecycle handle for the embedded Fabric test server. */
public final class Phase4NativeEventBridge {
    private static final Object LAUNCHER_LIFECYCLE_MONITOR = new Object();
    private static final long LAUNCHER_RETURN_STARTUP_GRACE_MILLIS = 30_000;
    private static final String RUST_TICK_FIELD = "rsfabric$phase4RustTick";
    private static final LaunchPolicy LAUNCH_POLICY = captureLaunchPolicy();
    private static final String EXPECTED_WORLD_DIRECTORY = LAUNCH_POLICY.expectedWorldDirectory();
    private static final boolean RUNTIME_GUARD_ENABLED = LAUNCH_POLICY.runtimeGuardEnabled();
    private static final boolean EMBEDDED_HOST_ENABLED = LAUNCH_POLICY.embeddedHostEnabled();
    private static final boolean DISPATCH_RACE_ENABLED = LAUNCH_POLICY.dispatchRaceEnabled();
    private static final String PHASE8_PROBE = LAUNCH_POLICY.phase8Probe();
    private static final boolean PHASE8_RECEIVER_IDENTITY_PROBE =
            "1".equals(System.getenv("RS_FABRIC_PHASE8_RECEIVER_IDENTITY_PROBE"));
    private static final StackWalker CALLER_WALKER = StackWalker.getInstance(Set.of(
            StackWalker.Option.RETAIN_CLASS_REFERENCE,
            StackWalker.Option.SHOW_HIDDEN_FRAMES,
            StackWalker.Option.SHOW_REFLECT_FRAMES));
    private static final Function<Stream<StackFrame>, StackFrame[]> CALLER_FRAME_ARRAY =
            new CallerFrameArrayCollector();
    private static final Set<String> WORLD_SAVE_FAILURE_TARGETS = Set.of(
            "net.minecraft.server.MinecraftServer#save",
            "net.minecraft.server.MinecraftServer#shutdown",
            "net.minecraft.world.level.storage.LevelStorage$Session#backupLevelDataFile",
            "net.minecraft.world.PersistentState#save",
            "net.minecraft.advancement.PlayerAdvancementTracker#save",
            "net.minecraft.world.storage.SerializingRegionBasedStorage#serialize",
            "net.minecraft.world.storage.SerializingRegionBasedStorage#save",
            "net.minecraft.stat.ServerStatHandler#save",
            "net.minecraft.world.storage.StorageIoWorker#write",
            "net.minecraft.world.storage.StorageIoWorker#method_27946",
            "net.minecraft.world.storage.StorageIoWorker#close",
            "net.minecraft.server.world.ThreadedAnvilChunkStorage#save",
            "net.minecraft.world.level.storage.WorldSaveHandler#save");
    private static final AtomicReference<Object> SERVER = new AtomicReference<>();
    private static final AtomicReference<MethodHandle> SERVER_THREAD_CHECK = new AtomicReference<>();
    private static final AtomicReference<MethodHandle> SERVER_EXECUTOR = new AtomicReference<>();
    private static final AtomicReference<MethodHandle> SERVER_STOPPER = new AtomicReference<>();
    private static final AtomicReference<MethodHandle> RUST_EVENT_DISPATCHER = new AtomicReference<>();
    private static final AtomicReference<MethodHandle> PHASE8_POST_STOP_THREAD_PROBE = new AtomicReference<>();
    private static volatile RuntimeObserverLifecycle runtimeObserverLifecycle;
    private static final AtomicReference<JavaObjectMaterializer> JAVA_OBJECT_MATERIALIZER =
            new AtomicReference<>();
    private static final Object DISPATCH_ADMISSION_LOCK = new Object();
    private static final AtomicBoolean DISPATCH_RACE_PROBED = new AtomicBoolean();
    private static final AtomicBoolean RUNTIME_DISPATCH_INVALIDATED = new AtomicBoolean();
    private static final AtomicBoolean FABRIC_LAUNCH_STARTED = new AtomicBoolean();
    private static final AtomicReference<ServerStartPermit> SERVER_START_PERMIT = new AtomicReference<>();
    private static final AtomicReference<ServerStopPermit> SERVER_STOP_PERMIT = new AtomicReference<>();
    private static final AtomicReference<ServerRunLoopPermit> SERVER_RUN_LOOP_PERMIT = new AtomicReference<>();
    private static final ThreadLocal<FabricLifecycleFanoutPermit> FABRIC_LIFECYCLE_FANOUT_PERMIT =
            new ThreadLocal<>();
    private static final ThreadLocal<LaunchFailurePermit> LAUNCH_FAILURE_PERMIT = new ThreadLocal<>();
    private static final AtomicBoolean PHASE8_STARTED_SUBSCRIBER_IDENTITY_VERIFIED = new AtomicBoolean();
    private static final AtomicBoolean PHASE8_STOPPED_SUBSCRIBER_IDENTITY_VERIFIED = new AtomicBoolean();
    private static final AtomicBoolean SERVER_EXIT_AWAIT_CLAIMED = new AtomicBoolean();
    private static final CountDownLatch SERVER_STOP_FANOUT_COMPLETED = new CountDownLatch(1);
    private static final CountDownLatch SERVER_EXIT_AWAIT_STARTED = new CountDownLatch(1);
    private static volatile Thread launcherThread;
    private static volatile InputStream hostStandardInput;
    private static volatile EmbeddedConsoleInputStream embeddedConsoleInput;
    private static volatile boolean serverStarted;
    private static volatile boolean serverStopped;
    private static volatile boolean serverStopFanoutCompleted;
    private static volatile boolean serverRunLoopEntered;
    private static volatile boolean worldSessionOpening;
    private static volatile boolean worldSessionOpened;
    private static volatile boolean consoleInputReleasePending;
    private static volatile String launchFailure;

    private record LaunchPolicy(
            boolean runtimeGuardEnabled,
            boolean embeddedHostEnabled,
            String phase8Probe,
            String expectedWorldDirectory,
            boolean dispatchRaceEnabled) {}

    private record RuntimeObserverLifecycle(
            MethodHandle invalidateStartupProbe,
            MethodHandle armRuntimeGuard,
            MethodHandle disarmRuntimeGuard,
            MethodHandle writeObservationReport) {
        private MethodHandle method(String methodName) {
            return switch (methodName) {
                case "invalidateRuntimeAssumptionForStartupProbe" -> invalidateStartupProbe;
                case "armRuntimeGuard" -> armRuntimeGuard;
                case "disarmRuntimeGuard" -> disarmRuntimeGuard;
                case "writeObservationReport" -> writeObservationReport;
                default -> null;
            };
        }
    }

    private record ServerStopPermit(Object server, Thread thread) {}

    private record ServerStartPermit(Object server, Thread thread) {}

    private record ServerRunLoopPermit(Object server, Thread thread) {}

    private record FabricLifecycleFanoutPermit(
            Object server, Thread thread, boolean starting, LifecycleFanoutFrames frames) {}

    private record LifecycleFanoutFrames(
            WeakReference<Class<?>> lifecycleClass,
            WeakReference<Class<?>> invokerClass,
            WeakReference<Class<?>> mixinTargetClass,
            WeakReference<Class<?>> minecraftClass,
            String fanoutMethod,
            String eventMethod,
            String eventDescriptor,
            String mixinHandlerMethod,
            String mixinHandlerDescriptor,
            String minecraftMethod,
            String minecraftDescriptor) {
        private static LifecycleFanoutFrames capture(StackFrame[] frames, int fanoutIndex) {
            StackFrame fanout = frames[fanoutIndex];
            StackFrame invoker = frames[fanoutIndex + 1];
            StackFrame mixinHandler = frames[fanoutIndex + 2];
            StackFrame minecraft = frames[fanoutIndex + 3];
            return new LifecycleFanoutFrames(
                    new WeakReference<>(fanout.getDeclaringClass()),
                    new WeakReference<>(invoker.getDeclaringClass()),
                    new WeakReference<>(mixinHandler.getDeclaringClass()),
                    new WeakReference<>(minecraft.getDeclaringClass()),
                    fanout.getMethodName(),
                    invoker.getMethodName(),
                    invoker.getDescriptor(),
                    mixinHandler.getMethodName(),
                    mixinHandler.getDescriptor(),
                    minecraft.getMethodName(),
                    minecraft.getDescriptor());
        }

        private boolean matches(StackFrame[] frames, int fanoutIndex) {
            StackFrame fanout = frames[fanoutIndex];
            StackFrame invoker = frames[fanoutIndex + 1];
            StackFrame mixinHandler = frames[fanoutIndex + 2];
            StackFrame minecraft = frames[fanoutIndex + 3];
            return lifecycleClass.get() == fanout.getDeclaringClass()
                    && invokerClass.get() == invoker.getDeclaringClass()
                    && mixinTargetClass.get() == mixinHandler.getDeclaringClass()
                    && minecraftClass.get() == minecraft.getDeclaringClass()
                    && fanoutMethod.equals(fanout.getMethodName())
                    && eventMethod.equals(invoker.getMethodName())
                    && eventDescriptor.equals(invoker.getDescriptor())
                    && mixinHandlerMethod.equals(mixinHandler.getMethodName())
                    && mixinHandlerDescriptor.equals(mixinHandler.getDescriptor())
                    && minecraftMethod.equals(minecraft.getMethodName())
                    && minecraftDescriptor.equals(minecraft.getDescriptor());
        }
    }

    private record LaunchFailurePermit(Thread thread, Throwable failure) {}

    private Phase4NativeEventBridge() {}

    private static LaunchPolicy captureLaunchPolicy() {
        try {
            Class<?> agent = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                    false,
                    ClassLoader.getSystemClassLoader());
            return new LaunchPolicy(
                    (boolean) agent.getMethod("runtimeGuardEnabledAtLaunch").invoke(null),
                    (boolean) agent.getMethod("embeddedHostEnabledAtLaunch").invoke(null),
                    (String) agent.getMethod("phase8ProbeAtLaunch").invoke(null),
                    (String) agent.getMethod("expectedWorldDirectoryAtLaunch").invoke(null),
                    (boolean) agent.getMethod("dispatchRaceEnabledAtLaunch").invoke(null));
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("the premain-frozen runtime launch policy is unavailable", error);
        }
    }

    private static void requireNativeCallbackCaller(String nativeMethod, String wrapperMethod) {
        StackFrame[] frames = callerFrames();
        for (int index = 0; index < frames.length; index++) {
            StackFrame frame = frames[index];
            if (frame.getDeclaringClass() != Phase4NativeEventBridge.class
                    || !frame.getMethodName().equals(nativeMethod)) {
                continue;
            }
            if (index + 1 < frames.length
                    && frames[index + 1].getDeclaringClass() == Phase4NativeEventBridge.class
                    && frames[index + 1].getMethodName().equals(wrapperMethod)) {
                return;
            }
            throw new IllegalStateException(
                    "Rust callback " + nativeMethod + " must be entered by bridge wrapper " + wrapperMethod);
        }
        throw new IllegalStateException("Rust callback validation could not find native frame " + nativeMethod);
    }

    private static void requireBridgeCaller(String... allowedMethods) {
        String caller = "";
        for (StackFrame frame : callerFrames()) {
            if (frame.getDeclaringClass() == Phase4NativeEventBridge.class
                    && !frame.getMethodName().equals("requireBridgeCaller")
                    && !frame.getMethodName().equals("invokeRuntimeObserverLifecycle")) {
                caller = frame.getMethodName();
                break;
            }
        }
        for (String allowedMethod : allowedMethods) {
            if (caller.equals(allowedMethod)) {
                return;
            }
        }
        throw new IllegalStateException("bridge operation requires its internal caller, got " + caller);
    }

    private static StackFrame[] callerFrames() {
        return CALLER_WALKER.walk(CALLER_FRAME_ARRAY);
    }

    private static boolean hasExactFrame(StackFrame[] frames, String className, String methodName, ClassLoader loader) {
        for (StackFrame frame : frames) {
            Class<?> declaringClass = frame.getDeclaringClass();
            if (declaringClass.getName().equals(className)
                    && declaringClass.getClassLoader() == loader
                    && frame.getMethodName().equals(methodName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFrontendMixinHandler(StackFrame frame, String methodName, ClassLoader loader) {
        String runtimeMethod = frame.getMethodName();
        String expectedMixinClass = frontendMixinClass(frame.getClassName(), methodName);
        boolean sourceVerified = expectedMixinClass != null
                && isMixinMergedFromMod(frame, expectedMixinClass, "rs_fabric_frontend_probe");
        return expectedMixinClass != null
                && frame.getClassName().equals(frame.getDeclaringClass().getName())
                && frame.getDeclaringClass().getClassLoader() == loader
                && (runtimeMethod.equals(methodName)
                        || runtimeMethod.endsWith("$rs_fabric_frontend_probe$" + methodName))
                && sourceVerified;
    }

    private static boolean isFabricLifecycleMixinHandler(StackFrame frame, String methodName, ClassLoader loader) {
        String runtimeMethod = frame.getMethodName();
        return frame.getClassName().equals("net.minecraft.server.MinecraftServer")
                && frame.getDeclaringClass().getClassLoader() == loader
                && (runtimeMethod.endsWith("$fabric_lifecycle_events_v1$" + methodName)
                        || runtimeMethod.endsWith("$fabric-lifecycle-events-v1$" + methodName))
                && isMixinMergedFromMod(
                        frame,
                        "net.fabricmc.fabric.mixin.event.lifecycle.MinecraftServerMixin",
                        "fabric-lifecycle-events-v1");
    }

    private static String frontendMixinClass(String targetClassName, String handlerMethod) {
        if (targetClassName.equals("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents")
                && (handlerMethod.equals("rsfabric$authorizeStartedFanout")
                        || handlerMethod.equals("rsfabric$authorizeStoppedFanout"))) {
            return "dev.rsfabric.frontend.mixin.ServerLifecycleEventsProbeMixin";
        }
        if (targetClassName.equals("net.minecraft.server.Main")
                && handlerMethod.equals("rsfabric$failAfterWorldSessionWhenProbed")) {
            return "dev.rsfabric.frontend.mixin.MainProbeMixin";
        }
        if (targetClassName.equals("net.minecraft.world.level.storage.LevelStorage")
                && (handlerMethod.equals("rsfabric$verifyWorldBeforeSessionOpen")
                        || handlerMethod.equals("rsfabric$recordWorldSessionOpened"))) {
            return "dev.rsfabric.frontend.mixin.LevelStorageProbeMixin";
        }
        if (targetClassName.equals("net.minecraft.server.MinecraftServer")
                && (handlerMethod.equals("rsfabric$markServerRunLoopEntered")
                        || handlerMethod.equals("rsfabric$authorizeCompletedServerSetup")
                        || handlerMethod.equals("rsfabric$authorizeCompletedShutdown"))) {
            return "dev.rsfabric.frontend.mixin.MinecraftServerProbeMixin";
        }
        return null;
    }

    private static boolean isMixinMergedFromMod(StackFrame frame, String expectedMixinClass, String modId) {
        if (frame == null || expectedMixinClass == null || modId == null) {
            return false;
        }
        try {
            Class<?> observer = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                    true,
                    ClassLoader.getSystemClassLoader());
            MethodHandle check = MethodHandles.publicLookup().findStatic(
                    observer,
                    "isTrustedMixinHandler",
                    MethodType.methodType(boolean.class, StackFrame.class, String.class, String.class));
            return (boolean) check.invokeExact(frame, expectedMixinClass, modId);
        } catch (Throwable unavailableFrozenMixinOrigin) {
            return false;
        }
    }

    private static boolean isExactHiddenMethodReference(
            StackFrame frame, String nestHostName, String methodName, String descriptor, ClassLoader loader) {
        Class<?> declaringClass = frame.getDeclaringClass();
        if (!frame.getClassName().equals(declaringClass.getName())
                || declaringClass.getClassLoader() != loader
                || !declaringClass.isHidden()
                || !frame.getMethodName().equals(methodName)
                || !frame.getDescriptor().equals(descriptor)) {
            return false;
        }
        Class<?> nestHost = declaringClass.getNestHost();
        return nestHost.getName().equals(nestHostName) && nestHost.getClassLoader() == loader;
    }

    private static boolean isReflectionDispatchFrame(StackFrame frame) {
        String className = frame.getClassName();
        return className.equals("java.lang.reflect.Method")
                || className.startsWith("jdk.internal.reflect.");
    }

    private static boolean isSystemBridgeDispatchFrame(StackFrame frame) {
        if (isReflectionDispatchFrame(frame)) {
            return true;
        }
        return frame.getClassName().startsWith("java.lang.invoke.")
                && frame.getDeclaringClass().getClassLoader() == null;
    }

    private static boolean hasDirectMixinBridgeCall(StackFrame[] frames, int handlerIndex, String targetClassName,
            String targetMethod, ClassLoader loader) {
        if (handlerIndex == 0 || handlerIndex + 1 >= frames.length) {
            return false;
        }
        StackFrame targetCaller = frames[handlerIndex + 1];
        if (!targetCaller.getClassName().equals(targetClassName)
                || targetCaller.getDeclaringClass().getClassLoader() != loader
                || !targetCaller.getMethodName().equals(targetMethod)) {
            return false;
        }
        int bridgeIndex = handlerIndex - 1;
        while (bridgeIndex >= 0 && isReflectionDispatchFrame(frames[bridgeIndex])) {
            bridgeIndex--;
        }
        if (bridgeIndex < 0 || frames[bridgeIndex].getDeclaringClass() != Phase4NativeEventBridge.class) {
            return false;
        }
        for (int index = bridgeIndex + 1; index < handlerIndex; index++) {
            if (!isReflectionDispatchFrame(frames[index])) {
                return false;
            }
        }
        return true;
    }

    private static void requireTrustedMixinHandler(
            Object target, String targetClassName, String targetMethod, String handlerMethod) {
        if (target == null) {
            throw new IllegalStateException("trusted Minecraft hook received a null target");
        }
        ClassLoader loader = target.getClass().getClassLoader();
        StackFrame[] frames = callerFrames();
        boolean directTrustedCall = false;
        for (int index = 0; index < frames.length; index++) {
            if (isFrontendMixinHandler(frames[index], handlerMethod, loader)
                    && hasDirectMixinBridgeCall(frames, index, targetClassName, targetMethod, loader)) {
                directTrustedCall = true;
                break;
            }
        }
        if (!directTrustedCall) {
            throw new IllegalStateException(
                    "bridge boundary requires a direct trusted Mixin call from "
                            + targetClassName + "." + targetMethod + " through " + handlerMethod);
        }
        try {
            Class<?> targetClass = Class.forName(targetClassName, false, loader);
            if (!targetClass.isInstance(target)) {
                throw new IllegalStateException("trusted Mixin hook target has the wrong Minecraft class identity");
            }
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("trusted Minecraft Mixin target class is unavailable", error);
        }
    }

    private static void requireTrustedMainMixinHandler(String handlerMethod) {
        StackFrame[] frames = callerFrames();
        ClassLoader loader = null;
        boolean directTrustedCall = false;
        for (int index = 0; index < frames.length; index++) {
            StackFrame frame = frames[index];
            if (!frame.getClassName().equals("net.minecraft.server.Main")) {
                continue;
            }
            ClassLoader candidateLoader = frame.getDeclaringClass().getClassLoader();
            if (isFrontendMixinHandler(frame, handlerMethod, candidateLoader)
                    && hasDirectMixinBridgeCall(
                            frames, index, "net.minecraft.server.Main", "main", candidateLoader)) {
                loader = candidateLoader;
                directTrustedCall = true;
                break;
            }
        }
        if (!directTrustedCall) {
            throw new IllegalStateException(
                    "bridge boundary requires a direct trusted Main.main Mixin call through " + handlerMethod);
        }
        try {
            Class<?> serverClass = Class.forName("net.minecraft.server.MinecraftServer", false, loader);
            if (serverClass.getClassLoader() != loader) {
                throw new IllegalStateException("Minecraft Main and MinecraftServer have different class loaders");
            }
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Minecraft Main class is unavailable at startup boundary", error);
        }
    }

    private static boolean isAuthenticFabricMainEntrypoint(
            StackFrame[] frames, String entrypointClassName, String methodName) {
        int adapterIndex = -1;
        StackFrame entrypointInvoker = null;
        boolean fabricServerHook = false;
        for (int index = 0; index < frames.length; index++) {
            StackFrame frame = frames[index];
            Class<?> declaringClass = frame.getDeclaringClass();
            if (declaringClass.getName().equals(entrypointClassName)
                    && frame.getMethodName().equals(methodName)
                    && adapterIndex < 0) {
                adapterIndex = index;
            }
            if (declaringClass.getName().equals("net.fabricmc.loader.impl.FabricLoaderImpl")
                    && frame.getMethodName().equals("invokeEntrypoints")) {
                entrypointInvoker = frame;
            }
            if (declaringClass.getName().equals("net.fabricmc.loader.impl.game.minecraft.Hooks")
                    && frame.getMethodName().equals("startServer")) {
                fabricServerHook = true;
            }
        }

        if (adapterIndex < 0 || entrypointInvoker == null || !fabricServerHook) {
            return false;
        }
        int entrypointIndex = -1;
        for (int index = adapterIndex + 1; index < frames.length; index++) {
            if (frames[index] == entrypointInvoker) {
                entrypointIndex = index;
                break;
            }
        }
        if (entrypointIndex <= adapterIndex) {
            return false;
        }
        ClassLoader fabricLoaderClassLoader = entrypointInvoker.getDeclaringClass().getClassLoader();
        for (int index = adapterIndex + 1; index < entrypointIndex; index++) {
            Class<?> callerType = frames[index].getDeclaringClass();
            String callerClass = callerType.getName();
            ClassLoader callerLoader = callerType.getClassLoader();
            boolean trustedJdkFrame = (callerClass.startsWith("java.")
                            || callerClass.startsWith("jdk.")
                            || callerClass.startsWith("sun."))
                    && (callerLoader == null || callerLoader == ClassLoader.getPlatformClassLoader());
            boolean trustedFabricLoaderFrame = callerClass.startsWith("net.fabricmc.loader.impl.")
                    && callerLoader == fabricLoaderClassLoader;
            if (!trustedJdkFrame && !trustedFabricLoaderFrame) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> framesForEntrypoint(
            StackFrame[] frames, String entrypointClassName, String methodName) {
        for (StackFrame frame : frames) {
            Class<?> declaringClass = frame.getDeclaringClass();
            if (declaringClass.getName().equals(entrypointClassName)
                    && frame.getMethodName().equals(methodName)) {
                return declaringClass;
            }
        }
        return null;
    }

    private static boolean isRegisteredModCodeSource(Class<?> entrypoint, String modId) {
        try {
            ClassLoader modClassLoader = entrypoint.getClassLoader();
            Class<?> fabricLoaderApi = Class.forName("net.fabricmc.loader.api.FabricLoader", false, modClassLoader);
            Object fabricLoader = fabricLoaderApi.getMethod("getInstance").invoke(null);
            Object rawModContainer = fabricLoaderApi
                    .getMethod("getModContainer", String.class)
                    .invoke(fabricLoader, modId);
            if (!(rawModContainer instanceof Optional<?> modContainer) || modContainer.isEmpty()) {
                return false;
            }
            Object rawCodeSourcePaths = modContainer.get().getClass().getMethod("getCodeSourcePaths")
                    .invoke(modContainer.get());
            if (!(rawCodeSourcePaths instanceof Iterable<?> codeSourcePaths)) {
                return false;
            }
            var codeSource = entrypoint.getProtectionDomain().getCodeSource();
            if (codeSource == null) {
                return false;
            }
            Path entrypointOrigin = Path.of(codeSource.getLocation().toURI()).toRealPath();
            for (Object rawCodeSourcePath : codeSourcePaths) {
                if (!(rawCodeSourcePath instanceof Path codeSourcePath)) {
                    return false;
                }
                if (codeSourcePath.toRealPath().equals(entrypointOrigin)) {
                    return true;
                }
            }
            return false;
        } catch (IOException | java.net.URISyntaxException | ReflectiveOperationException unavailable) {
            return false;
        }
    }

    private static void invokePhase8PostStopThreadProbe(MethodHandle probe) {
        try {
            probe.invokeExact();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Phase 8 terminal Thread probe failed", failure);
        }
    }

    private static void requireFabricFrontendAdapter(String methodName) {
        StackFrame[] frames = callerFrames();
        int adapterIndex = -1;
        for (int index = 0; index < frames.length; index++) {
            if (frames[index].getDeclaringClass().getName()
                            .equals("dev.rsfabric.frontend.Phase4EventProbeMod")
                    && frames[index].getMethodName().equals(methodName)) {
                adapterIndex = index;
                break;
            }
        }
        boolean authenticEntrypoint = methodName.equals("onInitialize")
                && isAuthenticFabricMainEntrypoint(
                        frames, "dev.rsfabric.frontend.Phase4EventProbeMod", methodName);

        boolean authenticLifecycleCallback = false;
        if ((methodName.equals("captureServer") || methodName.equals("releaseServer")) && adapterIndex >= 0) {
            boolean starting = methodName.equals("captureServer");
            String lifecycleHook = starting ? "afterSetupServer" : "afterShutdownServer";
            String lifecycleTarget = starting ? "runServer" : "shutdown";
            String adapterEventMethod = starting ? "onServerStarted" : "onServerStopped";
            String adapterEventDescriptor = "(Lnet/minecraft/server/MinecraftServer;)V";
            String eventFanoutMethod = starting ? "lambda$static$2" : "lambda$static$6";
            String eventFanoutDescriptor = starting
                    ? "([Lnet/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStarted;"
                            + "Lnet/minecraft/server/MinecraftServer;)V"
                    : "([Lnet/fabricmc/fabric/api/event/lifecycle/v1/ServerLifecycleEvents$ServerStopped;"
                            + "Lnet/minecraft/server/MinecraftServer;)V";
            authenticLifecycleCallback = adapterIndex > 0
                    && frames[adapterIndex - 1].getDeclaringClass()
                            == frames[adapterIndex].getDeclaringClass()
                    && frames[adapterIndex - 1].getMethodName().equals("invokeServerLifecycle")
                    && adapterIndex + 5 < frames.length
                    && isExactHiddenMethodReference(
                            frames[adapterIndex + 1],
                            "dev.rsfabric.frontend.Phase4EventProbeMod",
                            adapterEventMethod,
                            adapterEventDescriptor,
                            frames[adapterIndex].getDeclaringClass().getClassLoader())
                    && frames[adapterIndex + 2].getClassName()
                            .equals("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents")
                    && frames[adapterIndex + 2].getDeclaringClass().getClassLoader()
                            == frames[adapterIndex + 1].getDeclaringClass().getClassLoader()
                    && frames[adapterIndex + 2].getMethodName().equals(eventFanoutMethod)
                    && frames[adapterIndex + 2].getDescriptor().equals(eventFanoutDescriptor)
                    && isExactHiddenMethodReference(
                            frames[adapterIndex + 3],
                            "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents",
                            adapterEventMethod,
                            adapterEventDescriptor,
                            frames[adapterIndex + 2].getDeclaringClass().getClassLoader())
                    && isFabricLifecycleMixinHandler(
                            frames[adapterIndex + 4], lifecycleHook, frames[adapterIndex + 5].getDeclaringClass()
                                    .getClassLoader())
                    && frames[adapterIndex + 5].getClassName().equals("net.minecraft.server.MinecraftServer")
                    && frames[adapterIndex + 5].getMethodName().equals(lifecycleTarget);
        }

        if (!authenticEntrypoint && !authenticLifecycleCallback) {
            throw new IllegalStateException(
                    "bridge operation requires the active Fabric frontend adapter " + methodName);
        }
    }

    /** Allows the Fabric entrypoint adapter to authenticate before registering any event listeners. */
    public static void verifyFabricFrontendEntrypoint() {
        requireFabricFrontendAdapter("onInitialize");
    }

    private static void requireRuntimeViolationCaller() {
        StackFrame[] frames = callerFrames();
        Class<?> observer;
        Class<?> transformer;
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            observer = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent", false, systemLoader);
            transformer = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinClassFileTransformer", false, systemLoader);
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("runtime guard caller identities are unavailable", error);
        }
        boolean violationPath = false;
        boolean guardPath = false;
        for (StackFrame frame : frames) {
            if (frame.getDeclaringClass() == observer
                    && frame.getMethodName().equals("runtimeAssumptionViolation")) {
                violationPath = true;
            }
            if (frame.getDeclaringClass() == transformer
                    && Set.of("signalRequirement", "signalObserverFailure", "signalNativeClassDefinitionViolation")
                            .contains(frame.getMethodName())) {
                guardPath = true;
            }
        }
        if (!violationPath || !guardPath) {
            throw new IllegalStateException("runtime dispatch invalidation requires the active class guard");
        }
    }

    /** Rejects Java callers; this stack check does not authenticate a particular native library. */
    private static void requireDirectJniCaller(String bridgeMethod) {
        StackFrame[] frames = callerFrames();
        boolean foundBridgeMethod = false;
        for (StackFrame frame : frames) {
            if (frame.getDeclaringClass() == Phase4NativeEventBridge.class
                    && frame.getMethodName().equals(bridgeMethod)) {
                foundBridgeMethod = true;
                continue;
            }
            if (foundBridgeMethod && frame.getDeclaringClass() != Phase4NativeEventBridge.class) {
                throw new IllegalStateException(
                        bridgeMethod + " must be entered through a Java-free JNI boundary");
            }
        }
        if (!foundBridgeMethod) {
            throw new IllegalStateException("Rust JNI caller validation could not find " + bridgeMethod);
        }
    }

    public static boolean isEmbeddedHostEnabled() {
        return EMBEDDED_HOST_ENABLED;
    }

    public static boolean isRuntimeDispatchInvalidated() {
        return RUNTIME_DISPATCH_INVALIDATED.get();
    }

    private static void requireLifecycleTargetMethod(Object target, String className, String methodName) {
        if (target == null || !hasTargetMethodFrame(target, className, methodName)) {
            throw new IllegalStateException("lifecycle callback was not invoked from " + className + "." + methodName);
        }
    }

    private static void requireMinecraftServerMethod(Object target, String className, String methodName) {
        requireLifecycleTargetMethod(target, className, methodName);
    }

    private static void requireMinecraftMainFrame(String methodName) {
        StackFrame mainFrame = null;
        for (StackFrame frame : callerFrames()) {
            if (frame.getDeclaringClass().getName().equals("net.minecraft.server.Main")
                    && frame.getMethodName().equals(methodName)) {
                mainFrame = frame;
                break;
            }
        }
        if (mainFrame == null) {
            throw new IllegalStateException("Minecraft Main.main callback was not invoked at its real boundary");
        }
        try {
            Class<?> serverClass = Class.forName(
                    "net.minecraft.server.MinecraftServer", false, mainFrame.getDeclaringClass().getClassLoader());
            if (serverClass.getClassLoader() != mainFrame.getDeclaringClass().getClassLoader()) {
                throw new IllegalStateException("Minecraft Main and MinecraftServer have different class loaders");
            }
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Minecraft Main class is unavailable at startup boundary", error);
        }
    }

    private static boolean hasTargetMethodFrame(Object target, String className, String methodName) {
        if (target == null) {
            return false;
        }
        Class<?> expected;
        try {
            expected = Class.forName(className, false, target.getClass().getClassLoader());
        } catch (ClassNotFoundException error) {
            return false;
        }
        for (StackFrame frame : callerFrames()) {
            if (frame.getDeclaringClass() == expected && frame.getMethodName().equals(methodName)) {
                return true;
            }
        }
        return false;
    }

    private static native void nativeOnServerStarted(Object server);

    private static native void nativeOnServerRunLoopEntered();

    private static native void nativeOnWorldSessionOpening();

    private static native void nativeOnServerStopped(Object server);

    private static native void nativeOnTickListenerRegistered();

    private static native void nativeOnLaunchFailure(String message);

    private static native void nativeOnWorldSaveFailure(String message);

    private static native void nativeOnJavaOwnedTypeRegistered(
            String registryKey, String typeId, String runtimeClass);

    /** Returns 1 for Java-owned and 0 for unclassified. */
    private static native int nativeClassifyType(String registryKey, String typeId);

    /** Observes a live Java object for one exact registered type without retaining it. */
    private static native int nativeOnJavaOwnedTypeInstance(
            String registryKey, String typeId, Object instance);

    public static void onJavaOwnedTypeRegistered(Object registry, Object registeredType, Class<?> runtimeClass) {
        requirePhase5OwnershipProbeCaller();
        if (registry == null || registeredType == null || runtimeClass == null) {
            throw new IllegalArgumentException("Java-owned type registration requires live Fabric registry objects");
        }
        try {
            ClassLoader loader = runtimeClass.getClassLoader();
            Class<?> registriesClass = Class.forName("net.minecraft.registry.Registries", false, loader);
            Object blockEntityTypeRegistry = registriesClass.getField("BLOCK_ENTITY_TYPE").get(null);
            Class<?> blockEntityTypeClass = Class.forName("net.minecraft.block.entity.BlockEntityType", false, loader);
            Class<?> blockEntityClass = Class.forName("net.minecraft.block.entity.BlockEntity", false, loader);
            if (registry != blockEntityTypeRegistry
                    || !blockEntityTypeClass.isInstance(registeredType)
                    || !blockEntityClass.isAssignableFrom(runtimeClass)
                    || registeredType.getClass().getClassLoader() != loader
                    || runtimeClass.getClassLoader() != loader) {
                throw new IllegalArgumentException("Java-owned declaration does not reference a live BlockEntity registry type");
            }

            Object registryKey = invokeNoArg(registry, "getKey");
            Object registryIdentifier = invokeNoArg(registryKey, "getValue");
            String registryId = registryIdentifier.toString();
            Object typeIdentifier = invokeRegistryGetId(registry, registeredType, loader);
            if (typeIdentifier == null || invokeRegistryGet(registry, typeIdentifier, loader) != registeredType) {
                throw new IllegalArgumentException("Java-owned BlockEntityType is not the object registered under its ID");
            }

            Object factory = readBlockEntityFactory(registeredType);
            Class<?> factoryHost = factory.getClass().getNestHost();
            Class<?> phase5Probe = Class.forName(
                    "dev.rsfabric.phase5.Phase5OwnershipProbeMod", false, loader);
            if (factoryHost != phase5Probe
                    || runtimeClass.getClassLoader() != factoryHost.getClassLoader()
                    || !sameCodeSource(factoryHost, runtimeClass)) {
                throw new IllegalArgumentException(
                        "Java-owned runtime class is not defined by the registered Mod BlockEntity factory");
            }
            if (!"minecraft:block_entity_type".equals(registryId)) {
                throw new IllegalArgumentException("unexpected Java-owned registry " + registryId);
            }
            nativeOnJavaOwnedTypeRegistered(registryId, typeIdentifier.toString(), runtimeClass.getName());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not verify the actual Fabric BlockEntity registry entry", error);
        }
    }

    private static void requirePhase5OwnershipProbeCaller() {
        StackFrame[] frames = callerFrames();
        if (!isAuthenticFabricMainEntrypoint(
                frames, "dev.rsfabric.phase5.Phase5OwnershipProbeMod", "onInitialize")) {
            throw new IllegalStateException("Java-owned declarations require the real Phase 5 Fabric entrypoint");
        }
    }

    private static Object invokeNoArg(Object receiver, String methodName) throws ReflectiveOperationException {
        return receiver.getClass().getMethod(methodName).invoke(receiver);
    }

    private static Object invokeRegistryGetId(Object registry, Object registeredType, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> typeClass = Class.forName("net.minecraft.block.entity.BlockEntityType", false, loader);
        return registry.getClass().getMethod("getId", Object.class).invoke(registry, registeredType);
    }

    private static Object invokeRegistryGet(Object registry, Object identifier, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> identifierClass = Class.forName("net.minecraft.util.Identifier", false, loader);
        Method getter = registry.getClass().getMethod("get", identifierClass);
        return getter.invoke(registry, identifier);
    }

    private static Object readBlockEntityFactory(Object registeredType) throws ReflectiveOperationException {
        for (Class<?> type = registeredType.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field factoryField = type.getDeclaredField("factory");
                if (!factoryField.trySetAccessible()) {
                    throw new IllegalStateException("BlockEntityType factory field is not accessible");
                }
                Object factory = factoryField.get(registeredType);
                if (factory == null) {
                    throw new IllegalStateException("registered BlockEntityType has no factory");
                }
                return factory;
            } catch (NoSuchFieldException missingOnThisClass) {
                // Search a superclass because mappings may move the field between revisions.
            }
        }
        throw new NoSuchFieldException("BlockEntityType factory field");
    }

    private static boolean sameCodeSource(Class<?> first, Class<?> second) {
        if (first.getProtectionDomain() == null || second.getProtectionDomain() == null
                || first.getProtectionDomain().getCodeSource() == null
                || second.getProtectionDomain().getCodeSource() == null) {
            return false;
        }
        return first.getProtectionDomain().getCodeSource().getLocation().equals(
                second.getProtectionDomain().getCodeSource().getLocation());
    }

    public static int classifyType(String registryKey, String typeId) {
        return nativeClassifyType(registryKey, typeId);
    }

    public static int onJavaOwnedTypeInstance(String registryKey, String typeId, Object instance) {
        return nativeOnJavaOwnedTypeInstance(registryKey, typeId, instance);
    }

    public static long requestJavaMaterialization(Object server, long rustObjectId) {
        if (rustObjectId <= 0 || requireLiveServerThread() != server) {
            throw new IllegalStateException(
                    "Java object materialization must use a positive Rust object id on the captured server thread");
        }
        return nativeRequestJavaMaterialization(server, rustObjectId);
    }

    /** Returns null only when the supplied handle is stale or invalid. */
    public static Object resolveJavaObject(long handle) {
        requireLiveServerThread();
        return nativeResolveJavaObject(handle);
    }

    public static void releaseJavaObject(long rustObjectId, long handle) {
        if (rustObjectId <= 0) {
            throw new IllegalStateException("Java object release needs a positive Rust object id");
        }
        requireLiveServerThread();
        nativeReleaseJavaObject(rustObjectId, handle);
    }

    private static native long nativeRequestJavaMaterialization(Object server, long rustObjectId);

    private static native Object nativeResolveJavaObject(long handle);

    private static native void nativeReleaseJavaObject(long rustObjectId, long handle);

    public static void validatePhase7ContaminationCheckpoint(int stage) {
        requireLiveServerThread();
        nativeValidatePhase7ContaminationCheckpoint(stage);
    }

    private static native void nativeValidatePhase7ContaminationCheckpoint(int stage);

    public interface JavaObjectMaterializer {
        JavaObjectMaterialization materialize(long rustObjectId, Object server);

        void rollback(long rustObjectId, Object server, Object instance);
    }

    /** Installs the Fabric-owned factory used only for explicit Rust materialization requests. */
    public static void installJavaObjectMaterializer(JavaObjectMaterializer materializer) {
        if (materializer == null || !JAVA_OBJECT_MATERIALIZER.compareAndSet(null, materializer)) {
            throw new IllegalStateException("Java object materializer was missing or installed more than once");
        }
    }

    /** Called synchronously by Rust while servicing a Java access on the Minecraft server thread. */
    public static JavaObjectMaterialization materializeJavaObject(long rustObjectId, Object server) {
        JavaObjectMaterializer materializer = JAVA_OBJECT_MATERIALIZER.get();
        if (rustObjectId <= 0 || materializer == null || requireLiveServerThread() != server) {
            throw new IllegalStateException("Java object materialization request is invalid or unregistered");
        }
        return materializer.materialize(rustObjectId, server);
    }

    /** Coarse metadata captured atomically with the Java-owned object reference. */
    public record JavaObjectMaterialization(
            Object instance,
            String registryKey,
            String typeId,
            String dimensionKey,
            int blockX,
            int blockZ) {
        public JavaObjectMaterialization {
            if (instance == null || registryKey == null || typeId == null || dimensionKey == null) {
                throw new IllegalArgumentException("Java object materialization metadata is incomplete");
            }
        }
    }

    /** Removes a Fabric object when Rust cannot commit its JNI handle after creation. */
    public static void rollbackJavaMaterializedObject(long rustObjectId, Object server, Object instance) {
        JavaObjectMaterializer materializer = JAVA_OBJECT_MATERIALIZER.get();
        if (rustObjectId <= 0 || instance == null || materializer == null
                || requireLiveServerThread() != server) {
            throw new IllegalStateException("Java object rollback request is invalid or unregistered");
        }
        materializer.rollback(rustObjectId, server, instance);
    }

    private static Object requireLiveServerThread() {
        if (RUNTIME_DISPATCH_INVALIDATED.get()) {
            throw new IllegalStateException("runtime assumptions were invalidated; Hybrid callbacks are quiesced");
        }
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("Java object access requires a live Fabric server");
        }
        MethodHandle threadCheck = SERVER_THREAD_CHECK.get();
        if (threadCheck == null) {
            throw new IllegalStateException("Minecraft server thread check is unavailable");
        }
        try {
            if (!Boolean.TRUE.equals(threadCheck.invokeWithArguments())) {
                throw new IllegalStateException(
                        "Java object access must run synchronously on the Minecraft server thread");
            }
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("could not verify the Minecraft server thread", failure);
        }
        return server;
    }

    public static String minecraftServerRuntimeClass(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Fabric server lifecycle received a null server");
        }
        Class<?> runtimeClass = server.getClass();
        for (Class<?> type = runtimeClass; type != null; type = type.getSuperclass()) {
            if (type.getName().equals("net.minecraft.server.MinecraftServer")) {
                return runtimeClass.getName();
            }
        }
        throw new IllegalArgumentException(
                "Fabric lifecycle object is not a MinecraftServer: " + runtimeClass.getName());
    }

    /** Returns the world root Minecraft resolved for this server instance. */
    public static String minecraftServerWorldPath(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Fabric lifecycle received a null MinecraftServer");
        }
        try {
            ClassLoader loader = server.getClass().getClassLoader();
            Class<?> worldSavePath = Class.forName("net.minecraft.util.WorldSavePath", false, loader);
            Object root = worldSavePath.getField("ROOT").get(null);
            MethodHandle getSavePath = MethodHandles.publicLookup()
                    .unreflect(server.getClass().getMethod("getSavePath", worldSavePath))
                    .bindTo(server);
            Object path = getSavePath.invokeWithArguments(root);
            if (!(path instanceof java.nio.file.Path worldPath)) {
                throw new IllegalStateException("MinecraftServer.getSavePath returned a non-Path value");
            }
            return worldPath.toAbsolutePath().normalize().toString();
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not resolve the active Minecraft world directory", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Minecraft world-directory API is unavailable", error);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Minecraft world-directory lookup failed", failure);
        }
    }

    /** Refuses a FULL_JAVA launch whose resolved world differs from the saved embedded world. */
    public static void verifyExpectedWorldDirectory(Object server) {
        String expectedSetting = EXPECTED_WORLD_DIRECTORY;
        if (expectedSetting == null || expectedSetting.isBlank()) {
            return;
        }
        verifyExpectedWorldDirectory(Path.of(minecraftServerWorldPath(server)), "server-start");
    }

    /** Checks the configured save path before LevelStorage creates a world session or lock. */
    public static void verifyExpectedWorldDirectoryBeforeOpen(Object levelStorage, Object prospectiveWorldDirectory) {
        requireTrustedMixinHandler(
                levelStorage,
                "net.minecraft.world.level.storage.LevelStorage",
                "createSession",
                "rsfabric$verifyWorldBeforeSessionOpen");
        String expectedSetting = EXPECTED_WORLD_DIRECTORY;
        if (expectedSetting == null || expectedSetting.isBlank()) {
            return;
        }
        if (!(prospectiveWorldDirectory instanceof Path actual)) {
            throw new IllegalStateException("LevelStorage resolved the prospective world to a non-Path value");
        }
        Path verified = verifyExpectedWorldDirectory(actual, "before-session");
        System.out.println("RS_FABRIC_PHASE8_WORLD_DIRECTORY_CHECKED_BEFORE_SESSION path=" + verified);
    }

    /** Records entry to LevelStorage before it can create directories or acquire SessionLock. */
    public static void worldSessionOpening(Object levelStorage) {
        requireTrustedMixinHandler(
                levelStorage,
                "net.minecraft.world.level.storage.LevelStorage",
                "createSession",
                "rsfabric$verifyWorldBeforeSessionOpen");
        if (!EMBEDDED_HOST_ENABLED) {
            return;
        }
        if (worldSessionOpening) {
            throw new IllegalStateException("embedded Fabric attempted to open more than one world session");
        }
        nativeOnWorldSessionOpening();
        worldSessionOpening = true;
        System.out.println("RS_FABRIC_PHASE8_WORLD_SESSION_OPENING_RECORDED");
    }

    /** Records that createSession returned successfully before server construction. */
    public static void worldSessionOpened(Object levelStorage) {
        requireTrustedMixinHandler(
                levelStorage,
                "net.minecraft.world.level.storage.LevelStorage",
                "createSession",
                "rsfabric$recordWorldSessionOpened");
        if (EMBEDDED_HOST_ENABLED) {
            if (!worldSessionOpening || worldSessionOpened) {
                throw new IllegalStateException("Minecraft world session returned outside its opening boundary");
            }
            worldSessionOpened = true;
            System.out.println("RS_FABRIC_PHASE8_WORLD_SESSION_OPENED_BEFORE_SERVER_START");
        }
    }

    /** Test-only failure located after LevelStorage returns and immediately before server creation. */
    public static void failPostSessionStartupProbe() {
        requireTrustedMainMixinHandler("rsfabric$failAfterWorldSessionWhenProbed");
        if (!"session-init-failure".equals(PHASE8_PROBE)) {
            return;
        }
        if (!worldSessionOpened || serverRunLoopEntered || serverStarted) {
            throw new IllegalStateException("post-session startup probe did not run at its required boundary");
        }
        String message = "injected server startup failure after world session open and before runServer";
        invokeRuntimeObserverLifecycle("invalidateRuntimeAssumptionForStartupProbe");
        System.err.println("RS_FABRIC_PHASE8_POST_SESSION_STARTUP_FAILURE_INJECTED");
        throw new IllegalStateException(message);
    }

    /** Receives swallowed Minecraft storage errors while the embedded native callback is live. */
    public static void reportWorldSaveFailure(String message) {
        if (EMBEDDED_HOST_ENABLED) {
            requireMinecraftWorldSaveFailureTarget();
            nativeOnWorldSaveFailure(message);
        }
    }

    private static void requireMinecraftWorldSaveFailureTarget() {
        Object server = SERVER.get();
        if (server == null) {
            throw new IllegalStateException("Minecraft world-save failure target has no captured server");
        }
        ClassLoader expectedLoader = server.getClass().getClassLoader();
        StackFrame[] frames = callerFrames();
        boolean activeMinecraftSaveMethod = false;
        for (StackFrame frame : frames) {
            if (frame.getDeclaringClass().getClassLoader() == expectedLoader
                    && WORLD_SAVE_FAILURE_TARGETS.contains(
                            frame.getDeclaringClass().getName() + "#" + frame.getMethodName())) {
                activeMinecraftSaveMethod = true;
                break;
            }
        }
        boolean trustedReporter = false;
        for (StackFrame frame : frames) {
            if (frame.getDeclaringClass().getClassLoader() != expectedLoader) {
                continue;
            }
            String mixinHandler = frame.getDeclaringClass().getName() + "#" + frame.getMethodName();
            if (Set.of(
                            "net.minecraft.server.MinecraftServer#rsfabric$reportWorldCloseFailure",
                            "net.minecraft.server.MinecraftServer#rsfabric$reportWorldUnlockFailure",
                            "net.minecraft.world.level.storage.LevelStorage$Session#rsfabric$reportLevelMetadataSaveFailure",
                            "net.minecraft.world.PersistentState#rsfabric$reportPersistentStateSaveFailure",
                            "net.minecraft.advancement.PlayerAdvancementTracker#rsfabric$reportAdvancementSaveFailure",
                            "net.minecraft.world.storage.SerializingRegionBasedStorage#rsfabric$reportSerializationFailure",
                            "net.minecraft.world.storage.SerializingRegionBasedStorage#rsfabric$reportNonCompoundSave",
                            "net.minecraft.stat.ServerStatHandler#rsfabric$reportStatsSaveFailure",
                            "net.minecraft.world.storage.StorageIoWorker#rsfabric$reportFailedChunkWrite",
                            "net.minecraft.world.storage.StorageIoWorker#rsfabric$reportFailedChunkSynchronization",
                            "net.minecraft.world.storage.StorageIoWorker#rsfabric$reportStorageCloseFailure",
                            "net.minecraft.server.world.ThreadedAnvilChunkStorage#rsfabric$reportCaughtChunkSaveFailure",
                            "net.minecraft.world.WorldSaveHandler#rsfabric$reportPlayerDataSaveFailure")
                    .contains(mixinHandler)) {
                trustedReporter = true;
                break;
            }
        }
        if (!activeMinecraftSaveMethod || !trustedReporter) {
            throw new IllegalStateException(
                    "world-save failure callback did not originate in a trusted active Minecraft save hook");
        }
    }

    private static Path verifyExpectedWorldDirectory(Path prospectiveWorldDirectory, String stage) {
        String expectedSetting = EXPECTED_WORLD_DIRECTORY;
        if (expectedSetting == null || expectedSetting.isBlank()) {
            return prospectiveWorldDirectory.toAbsolutePath().normalize();
        }
        try {
            Path expected = canonicalizeProspectivePath(Path.of(expectedSetting));
            Path actual = canonicalizeProspectivePath(prospectiveWorldDirectory);
            if (!expected.equals(actual)) {
                System.err.printf(
                        "RS_FABRIC_PHASE8_EXPECTED_WORLD_DIRECTORY_MISMATCH stage=%s expected=%s actual=%s%n",
                        stage,
                        expected,
                        actual);
                throw new IllegalStateException(
                        "FULL_JAVA resolved a different Minecraft world: expected=" + expected + ", actual=" + actual);
            }
            if (stage.equals("server-start")) {
                System.out.println("RS_FABRIC_PHASE8_EXPECTED_WORLD_DIRECTORY_MATCH path=" + actual);
            }
            return actual;
        } catch (IOException error) {
            throw new IllegalStateException("could not verify the saved Minecraft world before opening it", error);
        }
    }

    private static Path canonicalizeProspectivePath(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path ancestor = absolute;
        ArrayDeque<Path> missing = new ArrayDeque<>();
        while (ancestor != null && !Files.exists(ancestor, LinkOption.NOFOLLOW_LINKS)) {
            Path name = ancestor.getFileName();
            if (name != null) {
                missing.addFirst(name);
            }
            ancestor = ancestor.getParent();
        }
        if (ancestor == null) {
            return absolute;
        }
        Path canonical = ancestor.toRealPath();
        for (Path component : missing) {
            canonical = canonical.resolve(component);
        }
        return canonical.normalize();
    }

    public static void registerRustServerTickDispatcher(Method dispatcher) {
        requireFabricFrontendAdapter("onInitialize");
        if (dispatcher == null
                || !Modifier.isStatic(dispatcher.getModifiers())
                || dispatcher.getParameterCount() != 2
                || dispatcher.getParameterTypes()[0] != Object.class
                || dispatcher.getParameterTypes()[1] != long.class
                || dispatcher.getReturnType() != long.class) {
            throw new IllegalArgumentException("Rust Fabric dispatcher must have signature (Object,long)long");
        }
        final MethodHandle dispatcherHandle;
        try {
            dispatcherHandle = MethodHandles.publicLookup().unreflect(dispatcher);
        } catch (IllegalAccessException error) {
            throw new IllegalArgumentException("Rust Fabric dispatcher is not publicly invocable", error);
        }
        if (!RUST_EVENT_DISPATCHER.compareAndSet(null, dispatcherHandle)) {
            throw new IllegalStateException("Rust Fabric event dispatcher was registered more than once");
        }
        nativeOnTickListenerRegistered();
    }

    /** Registers the terminal Thread check for execution after the embedded launcher has exited. */
    public static void registerPhase8PostStopThreadProbe(MethodHandle probe) {
        StackFrame[] frames = callerFrames();
        if (!"thread".equals(PHASE8_PROBE)
                || !EMBEDDED_HOST_ENABLED
                || !isAuthenticFabricMainEntrypoint(
                        frames, "dev.rsfabric.phase8.Phase8DeoptimizationProbeMod", "onInitialize")) {
            throw new IllegalStateException("terminal Thread probe requires the authentic Phase 8 entrypoint");
        }
        if (probe == null || !probe.type().equals(MethodType.methodType(void.class))) {
            throw new IllegalArgumentException("terminal Thread probe must have signature ()void");
        }
        final MethodHandleInfo target;
        try {
            target = MethodHandles.publicLookup().revealDirect(probe);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("terminal Thread probe must be a direct public method handle", error);
        }
        Class<?> entrypoint = framesForEntrypoint(
                frames, "dev.rsfabric.phase8.Phase8DeoptimizationProbeMod", "onInitialize");
        if (entrypoint == null
                || target.getReferenceKind() != MethodHandleInfo.REF_invokeStatic
                || target.getDeclaringClass() != entrypoint
                || !target.getName().equals("verifyPostStopThreadGate")
                || !isRegisteredModCodeSource(entrypoint, "rs_fabric_phase8_probe")) {
            throw new IllegalStateException("terminal Thread probe is not owned by the registered Phase 8 Mod");
        }
        // Resolve this exact invokeExact call site during Mod initialization, while runtime
        // generated-class admission is still active. The real callback runs only after the
        // embedded launcher exits, so it cannot interrupt Fabric's SERVER_STOPPED fanout.
        invokePhase8PostStopThreadProbe(MethodHandles.empty(MethodType.methodType(void.class)));
        if (!PHASE8_POST_STOP_THREAD_PROBE.compareAndSet(null, probe)) {
            throw new IllegalStateException("terminal Thread probe was registered more than once");
        }
    }

    /** Publishes a terminal admission latch before waiting for any in-flight callback. */
    public static void invalidateRuntimeDispatch() {
        requireRuntimeViolationCaller();
        // Publish before waiting for any callback already admitted under the lock.
        RUNTIME_DISPATCH_INVALIDATED.set(true);
    }

    /** Called by Rust once per fixed tick only when the listener-interest bit is set. */
    public static long dispatchRustServerTick(long sequence) {
        requireDirectJniCaller("dispatchRustServerTick");
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot dispatch a Rust tick before the Fabric server is running");
        }
        MethodHandle execute = SERVER_EXECUTOR.get();
        if (execute == null) {
            throw new IllegalStateException("Minecraft server execution handle is unavailable");
        }
        MethodHandle dispatcher = RUST_EVENT_DISPATCHER.get();
        if (dispatcher == null) {
            throw new IllegalStateException("Rust tick dispatch has no registered Fabric listener");
        }

        CompletableFuture<Long> dispatched = new CompletableFuture<>();
        boolean raceProbe = DISPATCH_RACE_ENABLED
                && DISPATCH_RACE_PROBED.compareAndSet(false, true);
        CountDownLatch callbackInFlight = raceProbe ? new CountDownLatch(1) : null;
        CountDownLatch releaseCallback = raceProbe ? new CountDownLatch(1) : null;
        Runnable invoke = createDispatchTask(
                server, dispatcher, sequence, dispatched, callbackInFlight, releaseCallback, false);

        try {
            // The Fabric test server is launched on its own Java thread, while Rust
            // invokes this method from the Valence runtime thread.
            executeOnServerThread(execute, invoke);
            if (raceProbe) {
                if (!callbackInFlight.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Phase 8 dispatch-race callback never entered its admitted call");
                }
                CompletableFuture<Long> queuedNext = new CompletableFuture<>();
                try {
                    Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                            "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
                    MethodHandle invalidateForProbe = MethodHandles.publicLookup().findStatic(
                            observer,
                            "invalidateRuntimeAssumptionForProbe",
                            MethodType.methodType(void.class));
                    try {
                        invalidateForProbe.invokeExact();
                    } catch (RuntimeException | Error failure) {
                        throw failure;
                    } catch (Throwable failure) {
                        throw new IllegalStateException("could not invalidate the queued dispatch probe", failure);
                    }
                    System.out.println("RS_FABRIC_PHASE8_DISPATCH_RACE_INVALIDATED_IN_FLIGHT");

                    executeOnServerThread(execute, createDispatchTask(
                            server, dispatcher, sequence + 1, queuedNext, null, null, true));
                    System.out.println("RS_FABRIC_PHASE8_QUEUED_NEXT_DISPATCH_ENQUEUED");
                } finally {
                    releaseCallback.countDown();
                }
                long observed = dispatched.get(30, TimeUnit.SECONDS);
                if (observed != sequence) {
                    throw new IllegalStateException(
                            "Fabric event completed Rust tick " + observed + ", expected " + sequence);
                }
                try {
                    Long queuedSequence = queuedNext.get(30, TimeUnit.SECONDS);
                    throw new IllegalStateException(
                            "queued next Fabric event escaped runtime invalidation with sequence " + queuedSequence);
                } catch (java.util.concurrent.ExecutionException cancelled) {
                    Throwable cause = cancelled.getCause();
                    if (!(cause instanceof IllegalStateException)
                            || cause.getMessage() == null
                            || !cause.getMessage().contains("invalidated before queued Fabric event admission")) {
                        throw new IllegalStateException("queued next Fabric event failed for another reason", cause);
                    }
                }
                return observed;
            }
            long observed = dispatched.get(30, TimeUnit.SECONDS);
            if (observed != sequence) {
                throw new IllegalStateException(
                        "Fabric event completed Rust tick " + observed + ", expected " + sequence);
            }
            return observed;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the Fabric tick event", error);
        } catch (ReflectiveOperationException | java.util.concurrent.TimeoutException error) {
            throw new IllegalStateException("could not dispatch Rust tick on the Fabric server thread", error);
        } catch (java.util.concurrent.ExecutionException error) {
            throw new IllegalStateException("Fabric tick event failed", error.getCause());
        }
    }

    private static void executeOnServerThread(MethodHandle executor, Runnable task)
            throws ReflectiveOperationException {
        try {
            executor.invokeWithArguments(task);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (ReflectiveOperationException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new ReflectiveOperationException("Minecraft server task submission failed", failure);
        }
    }

    private static Runnable createDispatchTask(
            Object server,
            MethodHandle dispatcher,
            long sequence,
            CompletableFuture<Long> dispatched,
            CountDownLatch callbackInFlight,
            CountDownLatch releaseCallback,
            boolean queuedNext) {
        return () -> {
            try {
                synchronized (DISPATCH_ADMISSION_LOCK) {
                    if (RUNTIME_DISPATCH_INVALIDATED.get()) {
                        if (queuedNext) {
                            System.out.println("RS_FABRIC_PHASE8_QUEUED_NEXT_DISPATCH_CANCELLED");
                        }
                        throw new IllegalStateException(
                                "runtime assumptions were invalidated before queued Fabric event admission");
                    }
                    Object result = dispatcher.invokeWithArguments(server, sequence);
                    if (!(result instanceof Long observed) || observed.longValue() != sequence) {
                        throw new IllegalStateException(
                                "Fabric event returned " + result + " for Rust tick " + sequence);
                    }
                    if (callbackInFlight != null) {
                        callbackInFlight.countDown();
                        if (!releaseCallback.await(30, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Phase 8 in-flight dispatch race probe timed out");
                        }
                    }
                    dispatched.complete(observed);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                dispatched.completeExceptionally(error);
            } catch (InvocationTargetException error) {
                dispatched.completeExceptionally(error.getCause());
            } catch (Throwable error) {
                dispatched.completeExceptionally(error);
            }
        };
    }

    public static long writeAndReadRustTickState(Object server, long rustTick) {
        if (SERVER.get() != server) {
            throw new IllegalStateException(
                    "Rust callback server identity mismatch: captured="
                            + describeServer(SERVER.get()) + ", tick=" + describeServer(server));
        }
        try {
            Field field = rustTickField(server);
            field.setLong(server, rustTick);
            return field.getLong(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Rust callback could not access the Mixin-owned tick state", error);
        }
    }

    public static long readRustTickState(Object server) {
        try {
            Field field = rustTickField(server);
            return field.getLong(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 4 Mixin tick state is unavailable", error);
        }
    }

    private static Field rustTickField(Object server) throws NoSuchFieldException {
        for (Class<?> type = server.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(RUST_TICK_FIELD);
                if (!type.getName().equals("net.minecraft.server.MinecraftServer")) {
                    throw new NoSuchFieldException(
                            RUST_TICK_FIELD + " was not declared on MinecraftServer");
                }
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException missingOnThisClass) {
                if (type.getName().equals("net.minecraft.server.MinecraftServer")) {
                    throw missingOnThisClass;
                }
            }
        }
        throw new NoSuchFieldException("MinecraftServer hierarchy has no " + RUST_TICK_FIELD);
    }

    public static void serverStarted(Object server) {
        requireFabricFrontendAdapter("captureServer");
        requireFabricLifecycleFanoutPermit(server, true);
        requireMinecraftServerMethod(server, "net.minecraft.server.MinecraftServer", "runServer");
        ServerStartPermit startPermit = SERVER_START_PERMIT.getAndSet(null);
        ServerRunLoopPermit runLoopPermit = SERVER_RUN_LOOP_PERMIT.get();
        if (startPermit == null || startPermit.server() != server || startPermit.thread() != Thread.currentThread()
                || runLoopPermit == null || runLoopPermit.server() != server
                || runLoopPermit.thread() != Thread.currentThread()) {
            throw new IllegalStateException("Fabric SERVER_STARTED callback did not follow Minecraft setup completion");
        }
        minecraftServerRuntimeClass(server);
        final MethodHandle threadCheck;
        final MethodHandle executor;
        final MethodHandle stopper;
        try {
            threadCheck = MethodHandles.publicLookup()
                    .unreflect(server.getClass().getMethod("isOnThread"))
                    .bindTo(server);
            executor = MethodHandles.publicLookup()
                    .unreflect(server.getClass().getMethod("execute", Runnable.class))
                    .bindTo(server);
            stopper = MethodHandles.publicLookup()
                    .unreflect(server.getClass().getMethod("stop", boolean.class))
                    .bindTo(server);
        } catch (IllegalAccessException | NoSuchMethodException error) {
            throw new IllegalStateException("Minecraft server execution APIs are unavailable", error);
        }
        if (!SERVER_THREAD_CHECK.compareAndSet(null, threadCheck)
                || !SERVER_EXECUTOR.compareAndSet(null, executor)
                || !SERVER_STOPPER.compareAndSet(null, stopper)) {
            SERVER_THREAD_CHECK.compareAndSet(threadCheck, null);
            SERVER_EXECUTOR.compareAndSet(executor, null);
            SERVER_STOPPER.compareAndSet(stopper, null);
            throw new IllegalStateException("Minecraft server execution handles were installed more than once");
        }
        if (!SERVER.compareAndSet(null, server)) {
            SERVER_THREAD_CHECK.compareAndSet(threadCheck, null);
            SERVER_EXECUTOR.compareAndSet(executor, null);
            SERVER_STOPPER.compareAndSet(stopper, null);
            throw new IllegalStateException("Fabric runtime replaced or recaptured the MinecraftServer object");
        }
        serverStopped = false;
        serverStarted = true;
        System.out.printf(
                "RS_FABRIC_PHASE4_SERVER_CAPTURE bridge_class=%s bridge_loader=%s runtime_class=%s identity=%d%n",
                Integer.toHexString(System.identityHashCode(Phase4NativeEventBridge.class)),
                Phase4NativeEventBridge.class.getClassLoader(),
                server.getClass().getName(),
                System.identityHashCode(server));
        preflightRuntimeGuardWorldSave(server);
        invokeRuntimeObserverLifecycle("armRuntimeGuard");
        nativeOnServerStarted(server);
    }

    /** Called by the Mixin at the exact setup boundary immediately before Fabric SERVER_STARTED. */
    public static void authorizeServerStartAtSetupBoundary(Object server) {
        requireTrustedMixinHandler(
                server,
                "net.minecraft.server.MinecraftServer",
                "runServer",
                "rsfabric$authorizeCompletedServerSetup");
        if (!EMBEDDED_HOST_ENABLED) {
            return;
        }
        ServerRunLoopPermit runLoopPermit = SERVER_RUN_LOOP_PERMIT.get();
        if (runLoopPermit == null || runLoopPermit.server() != server
                || runLoopPermit.thread() != Thread.currentThread() || serverStarted || serverStopped
                || !SERVER_START_PERMIT.compareAndSet(null, new ServerStartPermit(server, Thread.currentThread()))) {
            throw new IllegalStateException("Minecraft server setup boundary could not authorize SERVER_STARTED");
        }
    }

    private static void preflightRuntimeGuardWorldSave(Object server) {
        if (!RUNTIME_GUARD_ENABLED) {
            return;
        }
        try {
            MethodHandle save = MethodHandles.publicLookup()
                    .unreflect(server.getClass().getMethod(
                            "save", boolean.class, boolean.class, boolean.class))
                    .bindTo(server);
            boolean saved = (boolean) save.invokeExact(false, true, true);
            if (!saved) {
                throw new IllegalStateException("Minecraft did not save any world during runtime guard warmup");
            }
            System.out.println("RS_FABRIC_PHASE8_PREFLIGHT_WORLD_SAVE_OK");
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("could not warm the Minecraft world-save path before guard arming", failure);
        }
    }

    /** Marks the last boundary before Minecraft begins opening its world. */
    public static void serverRunLoopEntered(Object server) {
        requireTrustedMixinHandler(
                server,
                "net.minecraft.server.MinecraftServer",
                "runServer",
                "rsfabric$markServerRunLoopEntered");
        if (!EMBEDDED_HOST_ENABLED) {
            return;
        }
        boolean entered = false;
        synchronized (LAUNCHER_LIFECYCLE_MONITOR) {
            if (!serverRunLoopEntered) {
                if (!SERVER_RUN_LOOP_PERMIT.compareAndSet(
                        null, new ServerRunLoopPermit(server, Thread.currentThread()))) {
                    throw new IllegalStateException("Minecraft run loop entry permit was already recorded");
                }
                serverRunLoopEntered = true;
                LAUNCHER_LIFECYCLE_MONITOR.notifyAll();
                entered = true;
            } else {
                ServerRunLoopPermit permit = SERVER_RUN_LOOP_PERMIT.get();
                if (permit == null || permit.server() != server || permit.thread() != Thread.currentThread()) {
                    throw new IllegalStateException("Minecraft server run loop changed its server or thread identity");
                }
            }
        }
        if (entered) {
            if (PHASE8_PROBE != null) {
                System.out.printf(
                        "RS_FABRIC_PHASE8_RUN_LOOP_PERMIT_SET bridge_class=%x bridge_loader=%s server=%x thread=%x%n",
                        System.identityHashCode(Phase4NativeEventBridge.class),
                        Phase4NativeEventBridge.class.getClassLoader(),
                        System.identityHashCode(server),
                        System.identityHashCode(Thread.currentThread()));
            }
            nativeOnServerRunLoopEntered();
            System.out.println("RS_FABRIC_PHASE4_SERVER_RUN_LOOP_ENTERED");
        }
    }

    public static void serverStopped(Object server) {
        requireFabricFrontendAdapter("releaseServer");
        requireFabricLifecycleFanoutPermit(server, false);
        if (SERVER.get() != server || !serverStarted || serverStopped) {
            throw new IllegalStateException("Fabric server stop lifecycle did not match the captured server");
        }
        ServerStopPermit stopPermit = SERVER_STOP_PERMIT.getAndSet(null);
        ServerRunLoopPermit runLoopPermit = SERVER_RUN_LOOP_PERMIT.get();
        if (PHASE8_PROBE != null) {
            System.out.printf(
                    "RS_FABRIC_PHASE8_LIFECYCLE_AUTH_BRIDGE bridge_class=%x bridge_loader=%s runloop_permit=%s%n",
                    System.identityHashCode(Phase4NativeEventBridge.class),
                    Phase4NativeEventBridge.class.getClassLoader(),
                    runLoopPermit == null ? "missing" : "present");
        }
        if (stopPermit == null || stopPermit.server() != server || stopPermit.thread() != Thread.currentThread()
                || runLoopPermit == null || runLoopPermit.server() != server
                || runLoopPermit.thread() != Thread.currentThread()) {
            throw new IllegalStateException("Fabric server stop callback did not follow Minecraft shutdown completion");
        }
        try {
            // Drain every in-flight guard reader before publishing SERVER_STOPPED.
            try {
                invokeRuntimeObserverLifecycle("disarmRuntimeGuard");
                System.out.println("RS_FABRIC_PHASE4_RUNTIME_GUARD_DISARMED");
            } catch (RuntimeException | Error failure) {
                System.err.print("RS_FABRIC_PHASE4_RUNTIME_GUARD_DISARM_FAILED type=");
                System.err.print(failure.getClass().getName());
                System.err.print(" message=");
                System.err.println(failure.getMessage());
                throw failure;
            }
            serverStarted = false;
            serverStopped = true;
            try {
                nativeOnServerStopped(server);
                System.out.println("RS_FABRIC_PHASE4_SERVER_STOPPED_CALLBACK_DELIVERED");
            } catch (RuntimeException | Error failure) {
                System.err.print("RS_FABRIC_PHASE4_SERVER_STOPPED_CALLBACK_FAILED type=");
                System.err.print(failure.getClass().getName());
                System.err.print(" message=");
                System.err.println(failure.getMessage());
                throw failure;
            }
            if ("thread".equals(PHASE8_PROBE)) {
                awaitPhase8ServerExitWaiter();
            }
        } finally {
            SERVER_RUN_LOOP_PERMIT.compareAndSet(runLoopPermit, null);
            boolean materializerReleased = JAVA_OBJECT_MATERIALIZER.getAndSet(null) != null;
            boolean dispatcherReleased = RUST_EVENT_DISPATCHER.getAndSet(null) != null;
            boolean threadCheckReleased = SERVER_THREAD_CHECK.getAndSet(null) != null;
            boolean executorReleased = SERVER_EXECUTOR.getAndSet(null) != null;
            boolean stopperReleased = SERVER_STOPPER.getAndSet(null) != null;
            boolean serverReleased = SERVER.compareAndSet(server, null);
            if (materializerReleased) {
                System.out.println("RS_FABRIC_PHASE6_MATERIALIZER_RELEASED");
            }
            System.out.printf(
                    "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=%s rust_dispatcher=%s java_materializer=%s thread_check=%s executor=%s stopper=%s%n",
                    serverReleased, dispatcherReleased, materializerReleased,
                    threadCheckReleased, executorReleased, stopperReleased);
            consoleInputReleasePending = true;
        }
    }

    /** Stops an unauthenticated public lifecycle invoker before it can notify any Fabric listeners. */
    public static void authorizeFabricLifecycleFanout(Object server, boolean starting) {
        LifecycleFanoutFrames frames = requireAuthenticFabricLifecycleFanout(
                server,
                starting,
                "authorizeFabricLifecycleFanout",
                null);
        ServerRunLoopPermit runLoopPermit = SERVER_RUN_LOOP_PERMIT.get();
        boolean matchesActiveRunLoop = runLoopPermit != null
                && runLoopPermit.server() == server
                && runLoopPermit.thread() == Thread.currentThread();
        if (!matchesActiveRunLoop) {
            throw new IllegalStateException("Fabric lifecycle fanout did not match the active Minecraft server: "
                    + "permit=" + (runLoopPermit == null ? "missing" : "present")
                    + " serverMatch=" + (runLoopPermit != null && runLoopPermit.server() == server)
                    + " threadMatch=" + (runLoopPermit != null && runLoopPermit.thread() == Thread.currentThread())
                    + " callbackServer=" + Integer.toHexString(System.identityHashCode(server))
                    + " permitServer=" + (runLoopPermit == null ? "none"
                            : Integer.toHexString(System.identityHashCode(runLoopPermit.server())))
                    + " callbackThread=" + Thread.currentThread().getName()
                    + " permitThread=" + (runLoopPermit == null ? "none" : runLoopPermit.thread().getName())
                    + " bridgeLoader=" + Phase4NativeEventBridge.class.getClassLoader()
                    + " bridgeSystemIdentity=" + isSystemBridgeClassIdentity());
        }
        if (starting) {
            ServerStartPermit startPermit = SERVER_START_PERMIT.get();
            if (startPermit == null || startPermit.server() != server
                    || startPermit.thread() != Thread.currentThread()) {
                throw new IllegalStateException("SERVER_STARTED fanout did not match the authorized setup server");
            }
        } else {
            ServerStopPermit stopPermit = SERVER_STOP_PERMIT.get();
            if (stopPermit == null || stopPermit.server() != server
                    || stopPermit.thread() != Thread.currentThread()) {
                throw new IllegalStateException("SERVER_STOPPED fanout did not match the authorized shutdown server");
            }
        }
        if (FABRIC_LIFECYCLE_FANOUT_PERMIT.get() != null) {
            throw new IllegalStateException("nested Fabric lifecycle fanout was rejected");
        }
        FABRIC_LIFECYCLE_FANOUT_PERMIT.set(
                new FabricLifecycleFanoutPermit(server, Thread.currentThread(), starting, frames));
    }

    private static boolean isSystemBridgeClassIdentity() {
        try {
            return ClassLoader.getSystemClassLoader().loadClass(Phase4NativeEventBridge.class.getName())
                    == Phase4NativeEventBridge.class;
        } catch (ClassNotFoundException unavailableBridge) {
            return false;
        }
    }

    /** Completes the authorized event only after Fabric has visited every listener. */
    public static void completeFabricLifecycleFanout(Object server, boolean starting) {
        if (PHASE8_PROBE != null && !starting) {
            System.out.println("RS_FABRIC_PHASE8_STOPPED_FANOUT_COMPLETION_ENTERED");
        }
        FabricLifecycleFanoutPermit permit = FABRIC_LIFECYCLE_FANOUT_PERMIT.get();
        if (permit == null || permit.server() != server || permit.thread() != Thread.currentThread()
                || permit.starting() != starting) {
            FABRIC_LIFECYCLE_FANOUT_PERMIT.remove();
            throw new IllegalStateException("Fabric lifecycle fanout completion had no matching authorization");
        }
        try {
            requireAuthenticFabricLifecycleFanout(
                    server,
                    starting,
                    "completeFabricLifecycleFanout",
                    permit.frames());
        } catch (RuntimeException | Error failure) {
            FABRIC_LIFECYCLE_FANOUT_PERMIT.remove();
            if (PHASE8_PROBE != null && !starting) {
                System.err.printf("RS_FABRIC_PHASE8_STOPPED_FANOUT_COMPLETION_REJECTED type=%s message=%s%n",
                        failure.getClass().getName(), failure.getMessage());
            }
            throw failure;
        }
        if (PHASE8_PROBE != null && !starting) {
            System.out.println("RS_FABRIC_PHASE8_STOPPED_FANOUT_COMPLETION_AUTHENTIC");
        }
        FABRIC_LIFECYCLE_FANOUT_PERMIT.remove();
        if (!starting && consoleInputReleasePending) {
            consoleInputReleasePending = false;
            System.out.println("RS_FABRIC_PHASE4_SERVER_STOPPED_CALLBACKS_COMPLETE");
            releaseEmbeddedConsoleInput();
        }
        if (!starting) {
            serverStopFanoutCompleted = true;
            SERVER_STOP_FANOUT_COMPLETED.countDown();
        }
    }

    private static void awaitPhase8ServerExitWaiter() {
        try {
            if (!SERVER_EXIT_AWAIT_STARTED.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Rust supervisor did not begin waiting during SERVER_STOPPED");
            }
            System.out.println("RS_FABRIC_PHASE8_STOP_FANOUT_WAIT_HANDSHAKE_COMPLETE");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while synchronizing the Phase 8 exit-wait race probe", error);
        }
    }

    /** Verifies the server argument on the exact Fabric listener invocation after all Mixins run. */
    public static void verifyFabricLifecycleSubscriberServer(Object server, boolean starting) {
        FabricLifecycleFanoutPermit permit = FABRIC_LIFECYCLE_FANOUT_PERMIT.get();
        if (PHASE8_RECEIVER_IDENTITY_PROBE
                && !starting
                && permit != null
                && permit.thread() == Thread.currentThread()
                && !permit.starting()
                && permit.server() != server) {
            System.out.println("RS_FABRIC_PHASE8_FAKE_STOPPED_RECEIVER_REJECTED_AT_POST_MIXIN_GATE");
        }
        requireFabricLifecycleFanoutPermit(server, starting);
        if (PHASE8_PROBE != null) {
            AtomicBoolean verified = starting
                    ? PHASE8_STARTED_SUBSCRIBER_IDENTITY_VERIFIED
                    : PHASE8_STOPPED_SUBSCRIBER_IDENTITY_VERIFIED;
            if (verified.compareAndSet(false, true)) {
                System.out.println(starting
                        ? "RS_FABRIC_PHASE8_STARTED_SUBSCRIBER_IDENTITY_GUARD_ACTIVE"
                        : "RS_FABRIC_PHASE8_STOPPED_SUBSCRIBER_IDENTITY_GUARD_ACTIVE");
            }
        }
    }

    private static LifecycleFanoutFrames requireAuthenticFabricLifecycleFanout(
            Object server,
            boolean starting,
            String injectedHandler,
            LifecycleFanoutFrames previouslyAuthenticatedFrames) {
        String fanoutMethod = starting ? "lambda$static$2" : "lambda$static$6";
        String eventMethod = starting ? "onServerStarted" : "onServerStopped";
        String lifecycleHook = starting ? "afterSetupServer" : "afterShutdownServer";
        String minecraftMethod = starting ? "runServer" : "shutdown";
        StackFrame[] frames = callerFrames();
        int fanoutIndex = -1;
        for (int index = 0; index < frames.length; index++) {
            StackFrame frame = frames[index];
            if (frame.getClassName().equals("net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents")
                    && frame.getMethodName().equals(fanoutMethod)) {
                fanoutIndex = index;
                break;
            }
        }
        boolean authentic = fanoutIndex > 0 && fanoutIndex + 3 < frames.length;
        if (authentic) {
            ClassLoader lifecycleLoader = frames[fanoutIndex].getDeclaringClass().getClassLoader();
            authentic = hasSystemLoadedLifecycleBridgeDispatch(
                            frames, fanoutIndex, lifecycleLoader, injectedHandler)
                    && frames[fanoutIndex + 3].getClassName().equals("net.minecraft.server.MinecraftServer")
                    && frames[fanoutIndex + 3].getMethodName().equals(minecraftMethod)
                    && server != null
                    && frames[fanoutIndex + 3].getDeclaringClass().getClassLoader()
                            == server.getClass().getClassLoader();
            if (authentic && previouslyAuthenticatedFrames == null) {
                authentic = isExactHiddenMethodReference(
                                frames[fanoutIndex + 1],
                                "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents",
                                eventMethod,
                                "(Lnet/minecraft/server/MinecraftServer;)V",
                                lifecycleLoader)
                        && isFabricLifecycleMixinHandler(frames[fanoutIndex + 2], lifecycleHook,
                                frames[fanoutIndex + 3].getDeclaringClass().getClassLoader());
            } else if (authentic) {
                // The exact owner/source/mod proof was frozen at fanout entry before SERVER_STOPPED
                // can disarm class admission. Completion may reuse it only for this same class,
                // method, thread, and nested fanout continuation.
                authentic = previouslyAuthenticatedFrames.matches(frames, fanoutIndex);
            }
        }
        if (!authentic) {
            throw new IllegalStateException(
                    "Fabric lifecycle event invoker did not originate at its authentic Minecraft Mixin boundary");
        }
        if (previouslyAuthenticatedFrames == null) {
            requireMinecraftServerMethod(server, "net.minecraft.server.MinecraftServer", minecraftMethod);
            return LifecycleFanoutFrames.capture(frames, fanoutIndex);
        }
        return previouslyAuthenticatedFrames;
    }

    private static boolean hasSystemLoadedLifecycleBridgeDispatch(
            StackFrame[] frames, int fanoutIndex, ClassLoader lifecycleLoader, String bridgeMethod) {
        if (fanoutIndex < 2) {
            return false;
        }
        StackFrame dispatcher = frames[fanoutIndex - 1];
        if (!dispatcher.getClassName().equals(
                        "net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents")
                || !dispatcher.getMethodName().equals("rsfabric$invokeLifecycleBridge")
                || dispatcher.getDeclaringClass().getClassLoader() != lifecycleLoader) {
            return false;
        }
        int bridgeIndex = fanoutIndex - 2;
        while (bridgeIndex >= 0 && isSystemBridgeDispatchFrame(frames[bridgeIndex])) {
            bridgeIndex--;
        }
        if (bridgeIndex < 0
                || frames[bridgeIndex].getDeclaringClass() != Phase4NativeEventBridge.class
                || !frames[bridgeIndex].getMethodName().equals(bridgeMethod)) {
            return false;
        }
        for (int index = bridgeIndex + 1; index < fanoutIndex - 1; index++) {
            if (!isSystemBridgeDispatchFrame(frames[index])) {
                return false;
            }
        }
        return true;
    }

    private static void requireFabricLifecycleFanoutPermit(Object server, boolean starting) {
        FabricLifecycleFanoutPermit permit = FABRIC_LIFECYCLE_FANOUT_PERMIT.get();
        if (permit == null || permit.server() != server || permit.thread() != Thread.currentThread()
                || permit.starting() != starting) {
            throw new IllegalStateException("Fabric lifecycle callback was invoked outside an authorized fanout");
        }
    }

    /** Verifies in the Phase 8 adversarial fixture that the max-priority gate runs first. */
    public static void assertPhase8LifecycleFanoutAuthorized(Object server, boolean starting) {
        if (PHASE8_PROBE == null) {
            return;
        }
        requireFabricLifecycleFanoutPermit(server, starting);
        System.out.println(starting
                ? "RS_FABRIC_PHASE8_HIGH_PRIORITY_STARTED_MIXIN_AFTER_AUTHORIZATION"
                : "RS_FABRIC_PHASE8_HIGH_PRIORITY_STOPPED_MIXIN_AFTER_AUTHORIZATION");
    }

    /** Called from the shutdown-tail Mixin before Fabric publishes SERVER_STOPPED. */
    public static void authorizeServerStopAtShutdownBoundary(Object server) {
        requireTrustedMixinHandler(
                server,
                "net.minecraft.server.MinecraftServer",
                "shutdown",
                "rsfabric$authorizeCompletedShutdown");
        if (!EMBEDDED_HOST_ENABLED) {
            return;
        }
        ServerRunLoopPermit runLoopPermit = SERVER_RUN_LOOP_PERMIT.get();
        if (SERVER.get() != server || !serverStarted || serverStopped
                || runLoopPermit == null || runLoopPermit.server() != server
                || runLoopPermit.thread() != Thread.currentThread()
                || !SERVER_STOP_PERMIT.compareAndSet(null, new ServerStopPermit(server, Thread.currentThread()))) {
            throw new IllegalStateException("Minecraft shutdown boundary did not match the active Fabric server");
        }
    }

    /** Waits until the launcher exits after SERVER_STOPPED has flushed and closed the world. */
    public static void awaitEmbeddedServerExit(long timeoutMillis) {
        requireDirectJniCaller("awaitEmbeddedServerExit");
        if (!serverStopped || timeoutMillis <= 0) {
            throw new IllegalStateException("embedded server exit wait requires a stopped server");
        }
        if (!SERVER_EXIT_AWAIT_CLAIMED.compareAndSet(false, true)) {
            throw new IllegalStateException("embedded Fabric launcher exit wait was already claimed");
        }
        System.out.println("RS_FABRIC_PHASE8_SUPERVISOR_WAITING_FOR_STOP_FANOUT");
        SERVER_EXIT_AWAIT_STARTED.countDown();
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        long waitStartedAt = System.nanoTime();
        boolean exitAndFanoutConfirmed = false;
        try {
            try {
                if (!SERVER_STOP_FANOUT_COMPLETED.await(timeoutNanos, TimeUnit.NANOSECONDS)) {
                    throw new IllegalStateException(
                            "timed out waiting for SERVER_STOPPED listener fanout completion");
                }
                Thread thread = launcherThread;
                if (thread == null) {
                    throw new IllegalStateException("embedded Fabric launcher thread was already released");
                }
                long remainingNanos = timeoutNanos - (System.nanoTime() - waitStartedAt);
                if (thread.isAlive()) {
                    if (remainingNanos <= 0) {
                        throw new IllegalStateException("timed out waiting for embedded Fabric launcher exit");
                    }
                    long joinMillis = TimeUnit.NANOSECONDS.toMillis(remainingNanos);
                    int joinNanos = (int) (remainingNanos - TimeUnit.MILLISECONDS.toNanos(joinMillis));
                    thread.join(joinMillis, joinNanos);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while waiting for embedded Fabric exit", error);
            }
            Thread thread = launcherThread;
            if (thread == null || thread.isAlive()) {
                throw new IllegalStateException("embedded Fabric launcher did not exit after SERVER_STOPPED");
            }
            if (!serverStopFanoutCompleted || consoleInputReleasePending || embeddedConsoleInput != null) {
                throw new IllegalStateException(
                        "embedded Fabric launcher exited before SERVER_STOPPED listener fanout completed");
            }
            exitAndFanoutConfirmed = true;
            launcherThread = null;
            if ("thread".equals(PHASE8_PROBE)) {
                MethodHandle probe = PHASE8_POST_STOP_THREAD_PROBE.getAndSet(null);
                if (probe == null) {
                    throw new IllegalStateException("Phase 8 terminal Thread probe was not registered");
                }
                System.out.println("RS_FABRIC_PHASE4_EMBEDDED_LAUNCHER_THREAD_EXITED");
                invokePhase8PostStopThreadProbe(probe);
                System.out.println("RS_FABRIC_PHASE8_POST_STOP_THREAD_PROBE_CALLBACK_RETURNED");
            }
            invokeRuntimeObserverLifecycle("writeObservationReport");
            System.out.println("RS_FABRIC_PHASE8_EMBEDDED_LAUNCHER_EXITED");
        } finally {
            if (!exitAndFanoutConfirmed) {
                SERVER_EXIT_AWAIT_CLAIMED.set(false);
            }
        }
    }

    /** Waits for a Mod-initialization failure before the server enters world loading. */
    public static void awaitEmbeddedStartupFailureBeforeWorldOpen(long timeoutMillis) {
        if (timeoutMillis <= 0 || launchFailure == null || worldSessionOpening || worldSessionOpened
                || serverRunLoopEntered || serverStarted
                || SERVER.get() != null) {
            throw new IllegalStateException(
                    "FULL_JAVA startup fallback requires a failed launch before Minecraft world loading");
        }
        Thread thread = launcherThread;
        if (thread == null) {
            throw new IllegalStateException("embedded Fabric launcher thread was already released");
        }
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for failed Fabric startup", error);
        }
        if (thread.isAlive()) {
            throw new IllegalStateException("failed Fabric launcher did not exit before FULL_JAVA fallback");
        }
        launcherThread = null;
        invokeRuntimeObserverLifecycle("writeObservationReport");
        System.out.println("RS_FABRIC_PHASE8_FAILED_STARTUP_EXITED_BEFORE_WORLD_OPEN");
    }

    /** Joins and reports a failed startup after SessionLock was acquired; it cannot fall back. */
    public static void awaitEmbeddedStartupFailureAfterWorldSession(long timeoutMillis) {
        if (timeoutMillis <= 0 || launchFailure == null || !worldSessionOpening || !worldSessionOpened
                || serverRunLoopEntered || serverStarted || SERVER.get() != null) {
            throw new IllegalStateException(
                    "post-session startup failure did not stop before Minecraft server construction");
        }
        Thread thread = launcherThread;
        if (thread == null) {
            throw new IllegalStateException("embedded Fabric launcher thread was already released");
        }
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for post-session Fabric failure", error);
        }
        if (thread.isAlive()) {
            throw new IllegalStateException("failed post-session Fabric launcher did not exit");
        }
        launcherThread = null;
        invokeRuntimeObserverLifecycle("writeObservationReport");
        System.out.println("RS_FABRIC_PHASE8_POST_SESSION_LAUNCHER_EXITED_NO_RESTART");
    }

    private static void invokeRuntimeObserverLifecycle(String methodName) {
        if (!RUNTIME_GUARD_ENABLED) {
            return;
        }
        try {
            RuntimeObserverLifecycle prepared = runtimeObserverLifecycle;
            MethodHandle lifecycle = prepared == null ? null : prepared.method(methodName);
            if (lifecycle == null) {
                throw new IllegalStateException("runtime observer lifecycle method was not prelinked: " + methodName);
            }
            lifecycle.invokeExact();
        } catch (Throwable error) {
            throw new IllegalStateException(
                    "runtime observer lifecycle is unavailable: " + methodName + " ("
                            + error.getClass().getName() + ": " + error.getMessage() + ")",
                    error);
        }
    }

    private static void prepareRuntimeObserverLifecycle() {
        if (!RUNTIME_GUARD_ENABLED || runtimeObserverLifecycle != null) {
            return;
        }
        try {
            Class<?> observer = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                    true,
                    ClassLoader.getSystemClassLoader());
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            MethodType lifecycleType = MethodType.methodType(void.class);
            runtimeObserverLifecycle = new RuntimeObserverLifecycle(
                    lookup.findStatic(observer, "invalidateRuntimeAssumptionForStartupProbe", lifecycleType),
                    lookup.findStatic(observer, "armRuntimeGuard", lifecycleType),
                    lookup.findStatic(observer, "disarmRuntimeGuard", lifecycleType),
                    lookup.findStatic(observer, "writeObservationReport", lifecycleType));
            System.out.println("RS_FABRIC_RUNTIME_OBSERVER_LIFECYCLE_PRELINKED");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("runtime observer lifecycle could not be prelinked", error);
        }
    }

    public static synchronized void startFabricServer(String mainClass, String[] arguments) {
        if (launcherThread != null || !FABRIC_LAUNCH_STARTED.compareAndSet(false, true)) {
            throw new IllegalStateException("embedded Fabric server was already started");
        }
        prepareRuntimeObserverLifecycle();
        if (Phase4NativeEventBridge.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("JNI bridge is not defined by the JVM system class loader");
        }
        serverStarted = false;
        serverStopped = false;
        serverStopFanoutCompleted = false;
        PHASE8_STARTED_SUBSCRIBER_IDENTITY_VERIFIED.set(false);
        PHASE8_STOPPED_SUBSCRIBER_IDENTITY_VERIFIED.set(false);
        serverRunLoopEntered = false;
        SERVER_RUN_LOOP_PERMIT.set(null);
        worldSessionOpening = false;
        worldSessionOpened = false;
        launchFailure = null;
        consoleInputReleasePending = false;
        FABRIC_LIFECYCLE_FANOUT_PERMIT.remove();
        System.out.println("RS_FABRIC_PHASE4_BRIDGE_LOADER system");
        if (EMBEDDED_HOST_ENABLED) {
            hostStandardInput = System.in;
            embeddedConsoleInput = new EmbeddedConsoleInputStream();
            System.setIn(embeddedConsoleInput);
            System.out.println("RS_FABRIC_EMBEDDED_CONSOLE_INPUT_ISOLATED");
        }
        launcherThread = new Thread(() -> {
            try {
                Class<?> launcher = Class.forName(mainClass, true, ClassLoader.getSystemClassLoader());
                Method main = launcher.getMethod("main", String[].class);
                main.invoke(null, (Object) arguments.clone());
            } catch (InvocationTargetException error) {
                reportLauncherFailure(error.getCause());
            } catch (ReflectiveOperationException | LinkageError error) {
                reportLauncherFailure(error);
            } finally {
                reportLauncherReturnIfServerStartupNeverEntered();
                FABRIC_LIFECYCLE_FANOUT_PERMIT.remove();
                boolean startupFailedBeforeRunLoop = launchFailure != null
                        && !serverRunLoopEntered
                        && SERVER.get() == null;
                if (embeddedConsoleInput != null && startupFailedBeforeRunLoop) {
                    releaseEmbeddedConsoleInput();
                }
            }
        }, "rs-fabric-embedded-server");
        launcherThread.setContextClassLoader(ClassLoader.getSystemClassLoader());
        launcherThread.setDaemon(false);
        launcherThread.start();
    }

    private static synchronized void releaseEmbeddedConsoleInput() {
        EmbeddedConsoleInputStream isolated = embeddedConsoleInput;
        InputStream original = hostStandardInput;
        if (isolated == null) {
            return;
        }
        if (PHASE8_PROBE != null) {
            StackTraceElement caller = Thread.currentThread().getStackTrace()[2];
            System.err.printf("RS_FABRIC_PHASE8_CONSOLE_INPUT_RELEASE_CALLER method=%s.%s%n",
                    caller.getClassName(), caller.getMethodName());
        }
        isolated.close();
        if (original == null) {
            throw new IllegalStateException("embedded console input lost the host stdin reference");
        }
        System.setIn(original);
        embeddedConsoleInput = null;
        hostStandardInput = null;
        System.out.println("RS_FABRIC_EMBEDDED_CONSOLE_INPUT_RELEASED");
    }

    private static void reportLauncherReturnIfServerStartupNeverEntered() {
        if (!EMBEDDED_HOST_ENABLED) {
            return;
        }
        long remainingNanos = java.util.concurrent.TimeUnit.MILLISECONDS
                .toNanos(LAUNCHER_RETURN_STARTUP_GRACE_MILLIS);
        long deadline = System.nanoTime() + remainingNanos;
        synchronized (LAUNCHER_LIFECYCLE_MONITOR) {
            while (launchFailure == null && !serverStarted && !serverStopped && !serverRunLoopEntered
                    && SERVER.get() == null && remainingNanos > 0) {
                try {
                    java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(
                            LAUNCHER_LIFECYCLE_MONITOR, remainingNanos);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    reportLauncherFailure(new IllegalStateException(
                            "interrupted while waiting for Minecraft server startup", interrupted));
                    return;
                }
                remainingNanos = deadline - System.nanoTime();
            }
            if (launchFailure == null && !serverStarted && !serverStopped && !serverRunLoopEntered
                    && SERVER.get() == null) {
                reportLauncherFailure(new IllegalStateException(
                        "Fabric launcher returned without entering the Minecraft server run loop"));
            }
        }
    }

    private static void reportLauncherFailure(Throwable error) {
        if (error == null || Thread.currentThread() != launcherThread || LAUNCH_FAILURE_PERMIT.get() != null) {
            throw new IllegalStateException("Fabric launcher failure permit could not be issued");
        }
        LAUNCH_FAILURE_PERMIT.set(new LaunchFailurePermit(Thread.currentThread(), error));
        try {
            reportLaunchFailure(error);
        } finally {
            LAUNCH_FAILURE_PERMIT.remove();
        }
    }

    private static void reportLaunchFailure(Throwable error) {
        LaunchFailurePermit permit = LAUNCH_FAILURE_PERMIT.get();
        if (permit == null
                || permit.thread() != Thread.currentThread()
                || permit.failure() != error
                || Thread.currentThread() != launcherThread
                || serverRunLoopEntered
                || serverStarted) {
            throw new IllegalStateException("Fabric startup failure was reported outside its launcher lifecycle");
        }
        SERVER_START_PERMIT.set(null);
        launchFailure = describeLaunchFailure(error);
        nativeOnLaunchFailure(launchFailure);
    }

    private static String describeLaunchFailure(Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        String details = trace.toString();
        int maximumLength = 32_768;
        if (details.length() > maximumLength) {
            details = details.substring(0, maximumLength) + "\n... launch failure stack trace truncated";
        }
        return details;
    }

    public static synchronized void requestStop() {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot stop Fabric server outside its running lifecycle");
        }
        MethodHandle execute = SERVER_EXECUTOR.get();
        MethodHandle stop = SERVER_STOPPER.get();
        if (execute == null || stop == null) {
            throw new IllegalStateException("Minecraft server stop handles are unavailable");
        }
        try {
            executeOnServerThread(execute, () -> {
                try {
                    stop.invokeExact(false);
                } catch (Throwable failure) {
                    throw new IllegalStateException("could not stop embedded Fabric server", failure);
                }
            });
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not schedule embedded Fabric server stop", error);
        }
    }

    private static String describeServer(Object server) {
        return server == null
                ? "unset"
                : server.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(server));
    }

    private static final class CallerFrameArrayCollector implements Function<Stream<StackFrame>, StackFrame[]> {
        @Override
        public StackFrame[] apply(Stream<StackFrame> frames) {
            List<StackFrame> collected = new ArrayList<>();
            Iterator<StackFrame> iterator = frames.iterator();
            while (iterator.hasNext()) {
                collected.add(iterator.next());
            }
            return collected.toArray(new StackFrame[collected.size()]);
        }
    }
}
