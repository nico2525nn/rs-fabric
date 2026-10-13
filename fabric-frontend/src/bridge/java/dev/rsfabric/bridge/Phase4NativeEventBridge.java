package dev.rsfabric.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.concurrent.atomic.AtomicReference;

/** Parent-loaded JNI target and lifecycle handle for the embedded Fabric test server. */
public final class Phase4NativeEventBridge {
    private static final int MAX_RUNTIME_REQUIREMENT_KIND_CHARS = 64;
    private static final int MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS = 1024;

    private static final String RUST_TICK_FIELD = "rsfabric$phase4RustTick";
    private static final AtomicReference<Object> SERVER = new AtomicReference<>();
    private static final AtomicReference<Method> RUST_EVENT_DISPATCHER = new AtomicReference<>();
    private static final AtomicReference<JavaObjectMaterializer> JAVA_OBJECT_MATERIALIZER =
            new AtomicReference<>();
    private static final RuntimeDispatchAdmission RUNTIME_DISPATCH_ADMISSION =
            new RuntimeDispatchAdmission();
    private static volatile Thread launcherThread;
    private static volatile boolean serverStarted;
    private static volatile boolean serverStopped;
    private static volatile String launchFailure;

    private Phase4NativeEventBridge() {}

    public static native void onServerStarted(Object server);

    public static native void onServerStopped(Object server);

    public static native void onTickListenerRegistered();

    public static native void onLaunchFailure(String message);

    private static native void onRuntimeRequirement(String kind, String subject);

    private static native void onPhase8PromotionSavedState(
            long sequence, String modState, String playerUuid, int diamondCount);

    private static native void onPhase8PromotionSaveFailed(String message);

    private static native void onPhase8PromotionWorldStateRestored();

    private static native void onPhase8PromotionPlayerRestored();

    /** Closes Rust event dispatch after a runtime policy invalidation. */
    static void reportRuntimeRequirement(String kind, String subject) {
        reportRuntimeRequirement(
                RUNTIME_DISPATCH_ADMISSION, kind, subject, Phase4NativeEventBridge::onRuntimeRequirement);
    }

    static void reportRuntimeRequirement(
            RuntimeDispatchAdmission admission,
            String kind,
            String subject,
            BiConsumer<String, String> publish) {
        if (kind == null
                || kind.isEmpty()
                || subject == null
                || subject.isEmpty()
                || kind.length() > MAX_RUNTIME_REQUIREMENT_KIND_CHARS
                || subject.length() > MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS) {
            kind = "observer-failure";
            subject = "invalid runtime requirement report input";
        }
        String reportedKind = kind;
        String reportedSubject = subject;
        admission.invalidate(() -> publish.accept(reportedKind, reportedSubject));
    }

    /** Resolves the effective level name with the JDK properties parser Minecraft uses. */
    public static String resolveWorldName(String gameDirectory) {
        try {
            Properties properties = new Properties();
            Path serverProperties = Path.of(gameDirectory).resolve("server.properties");
            try (InputStream input = Files.newInputStream(serverProperties)) {
                properties.load(input);
            }
            return properties.getProperty("level-name", "world");
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalStateException("could not resolve the Minecraft world name", error);
        }
    }

    public static native void onJavaOwnedTypeRegistered(
            String registryKey, String typeId, String runtimeClass);

    /** Returns 1 for Java-owned and 0 for unclassified. */
    public static native int classifyType(String registryKey, String typeId);

    /** Observes a live Java object for one exact registered type without retaining it. */
    public static native int onJavaOwnedTypeInstance(
            String registryKey, String typeId, Object instance);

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
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("Java object access requires a live Fabric server");
        }
        try {
            Method isOnThread = server.getClass().getMethod("isOnThread");
            if (!Boolean.TRUE.equals(isOnThread.invoke(server))) {
                throw new IllegalStateException(
                        "Java object access must run synchronously on the Minecraft server thread");
            }
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not verify the Minecraft server thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Minecraft server thread check is unavailable", error);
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

    public static void registerRustServerTickDispatcher(Method dispatcher) {
        if (dispatcher == null
                || !Modifier.isStatic(dispatcher.getModifiers())
                || dispatcher.getParameterCount() != 2
                || dispatcher.getParameterTypes()[0] != Object.class
                || dispatcher.getParameterTypes()[1] != long.class
                || dispatcher.getReturnType() != long.class) {
            throw new IllegalArgumentException("Rust Fabric dispatcher must have signature (Object,long)long");
        }
        if (!RUST_EVENT_DISPATCHER.compareAndSet(null, dispatcher)) {
            throw new IllegalStateException("Rust Fabric event dispatcher was registered more than once");
        }
        onTickListenerRegistered();
    }

    /** Called by Rust once per fixed tick only when the listener-interest bit is set. */
    public static long dispatchRustServerTick(long sequence) {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot dispatch a Rust tick before the Fabric server is running");
        }
        Method dispatcher = RUST_EVENT_DISPATCHER.get();
        if (dispatcher == null) {
            throw new IllegalStateException("Rust tick dispatch has no registered Fabric listener");
        }

        CompletableFuture<Long> dispatched = new CompletableFuture<>();
        Runnable invoke = () -> {
            try {
                Object result = dispatcher.invoke(null, server, sequence);
                if (!(result instanceof Long observed) || observed.longValue() != sequence) {
                    throw new IllegalStateException(
                            "Fabric event returned " + result + " for Rust tick " + sequence);
                }
                dispatched.complete(observed);
            } catch (InvocationTargetException error) {
                dispatched.completeExceptionally(error.getCause());
            } catch (Throwable error) {
                dispatched.completeExceptionally(error);
            }
        };

        try {
            // The Fabric test server is launched on its own Java thread, while Rust
            // invokes this method from the Valence runtime thread.
            Method execute = server.getClass().getMethod("execute", Runnable.class);
            Runnable queuedDispatch = () -> {
                if (!RUNTIME_DISPATCH_ADMISSION.runIfOpen(invoke)) {
                    dispatched.complete(0L);
                }
            };
            boolean submitted = RUNTIME_DISPATCH_ADMISSION.submitIfOpen(
                    () -> execute.invoke(server, queuedDispatch));
            if (!submitted) {
                return 0L;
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
        minecraftServerRuntimeClass(server);
        if (!SERVER.compareAndSet(null, server)) {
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
        onServerStarted(server);
    }

    public static void serverStopped(Object server) {
        if (SERVER.get() != server || !serverStarted || serverStopped) {
            throw new IllegalStateException("Fabric server stop lifecycle did not match the captured server");
        }
        serverStarted = false;
        serverStopped = true;
        try {
            onServerStopped(server);
        } finally {
            boolean materializerReleased = JAVA_OBJECT_MATERIALIZER.getAndSet(null) != null;
            boolean dispatcherReleased = RUST_EVENT_DISPATCHER.getAndSet(null) != null;
            boolean serverReleased = SERVER.compareAndSet(server, null);
            if (materializerReleased) {
                System.out.println("RS_FABRIC_PHASE6_MATERIALIZER_RELEASED");
            }
            System.out.printf(
                    "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=%s rust_dispatcher=%s java_materializer=%s%n",
                    serverReleased, dispatcherReleased, materializerReleased);
        }
    }

    public static void phase8PromotionSavedStateVerified(
            Object server, long sequence, String modState, String playerUuid, int diamondCount) {
        requirePhase8PromotionProbeCallback(server);
        if (sequence < 1 || modState == null || playerUuid == null || diamondCount < 0) {
            throw new IllegalArgumentException("Phase 8 promotion save proof is incomplete");
        }
        onPhase8PromotionSavedState(sequence, modState, playerUuid, diamondCount);
    }

    public static void phase8PromotionSaveFailed(Object server, String message) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionSaveFailed(message == null ? "unknown save verification failure" : message);
    }

    public static void phase8PromotionWorldStateRestored(Object server) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionWorldStateRestored();
    }

    public static void phase8PromotionPlayerRestored(Object server) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionPlayerRestored();
    }

    private static void requirePhase8PromotionProbeCallback(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Phase 8 promotion callback requires its live server");
        }
        ClassLoader serverLoader = server.getClass().getClassLoader();
        if (serverLoader == null
                || !"net.fabricmc.loader.impl.launch.knot.KnotClassLoader"
                        .equals(serverLoader.getClass().getName())) {
            throw new IllegalStateException("Phase 8 promotion callback did not originate in the active Knot server");
        }
        try {
            Class<?> trustedProbe = Class.forName(
                    "dev.rsfabric.frontend.Phase4EventProbeMod", false, serverLoader);
            Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(frames -> frames
                            .map(StackWalker.StackFrame::getDeclaringClass)
                            .filter(type -> type.getClassLoader() == serverLoader)
                            .findFirst()
                            .orElse(null));
            if (caller != trustedProbe) {
                throw new IllegalStateException("Phase 8 promotion callback was not made by its registered probe Mod");
            }
            Method isOnThread = server.getClass().getMethod("isOnThread");
            if (!Boolean.TRUE.equals(isOnThread.invoke(server))) {
                throw new IllegalStateException("Phase 8 promotion callback must run on the Minecraft server thread");
            }
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not validate the Phase 8 server thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not validate the Phase 8 promotion callback", error);
        }
    }

    public static synchronized void startFabricServer(String mainClass, String[] arguments) {
        if (launcherThread != null) {
            throw new IllegalStateException("embedded Fabric server was already started");
        }
        if (Phase4NativeEventBridge.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("JNI bridge is not defined by the JVM system class loader");
        }
        System.out.println("RS_FABRIC_PHASE4_BRIDGE_LOADER system");
        launcherThread = new Thread(() -> {
            try {
                Class<?> launcher = Class.forName(mainClass, true, ClassLoader.getSystemClassLoader());
                Method main = launcher.getMethod("main", String[].class);
                main.invoke(null, (Object) arguments.clone());
            } catch (InvocationTargetException error) {
                reportLaunchFailure(error.getCause());
            } catch (ReflectiveOperationException | LinkageError error) {
                reportLaunchFailure(error);
            }
        }, "rs-fabric-embedded-server");
        launcherThread.setContextClassLoader(ClassLoader.getSystemClassLoader());
        launcherThread.setDaemon(false);
        launcherThread.start();
    }

    private static void reportLaunchFailure(Throwable error) {
        launchFailure = error.toString();
        onLaunchFailure(launchFailure);
    }

    public static synchronized void requestStop() {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot stop Fabric server outside its running lifecycle");
        }
        try {
            Method execute = server.getClass().getMethod("execute", Runnable.class);
            Method stop = server.getClass().getMethod("stop", boolean.class);
            execute.invoke(server, (Runnable) () -> {
                try {
                    stop.invoke(server, false);
                } catch (ReflectiveOperationException error) {
                    throw new IllegalStateException("could not stop embedded Fabric server", error);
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
}
