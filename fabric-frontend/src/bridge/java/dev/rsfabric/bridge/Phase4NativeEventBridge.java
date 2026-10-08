package dev.rsfabric.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Parent-loaded JNI target and lifecycle handle for the embedded Fabric test server. */
public final class Phase4NativeEventBridge {
    private static final String RUST_TICK_FIELD = "rsfabric$phase4RustTick";
    private static final AtomicReference<Object> SERVER = new AtomicReference<>();
    private static final AtomicReference<Method> RUST_EVENT_DISPATCHER = new AtomicReference<>();
    private static volatile Thread launcherThread;
    private static volatile boolean serverStarted;
    private static volatile boolean serverStopped;
    private static volatile String launchFailure;

    private Phase4NativeEventBridge() {}

    public static native void onServerStarted(Object server);

    public static native void onServerStopped(Object server);

    public static native void onTickListenerRegistered();

    public static native void onLaunchFailure(String message);

    public static native void onJavaOwnedTypeRegistered(
            String registryKey, String typeId, String runtimeClass);

    /** Returns 1 for Java-owned and 0 for unclassified. */
    public static native int classifyType(String registryKey, String typeId);

    /** Observes a live Java object for one exact registered type without retaining it. */
    public static native int onJavaOwnedTypeInstance(
            String registryKey, String typeId, Object instance);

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
            execute.invoke(server, invoke);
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
        onServerStopped(server);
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
