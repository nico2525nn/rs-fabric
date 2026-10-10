package dev.rsfabric.frontend;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

/** Internal listener used to verify Rust-originated guarded Fabric event dispatch. */
public final class Phase4EventProbeMod implements ModInitializer {
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String EVENT_PROPERTY = "rsfabric.phase4.tickProbe";
    private static final ThreadLocal<Long> RUST_DISPATCH_TICK = new ThreadLocal<>();
    private static final AtomicLong DELIVERED_RUST_EVENTS = new AtomicLong();
    private static volatile MethodHandle registerRustDispatcher;
    private static volatile MethodHandle notifyServerStarted;
    private static volatile MethodHandle notifyServerStopped;
    private static volatile MethodHandle runtimeDispatchInvalidated;
    private static volatile MethodHandle writeAndReadTickState;

    @Override
    public void onInitialize() {
        Class<?> bridge;
        try {
            bridge = ClassLoader.getSystemClassLoader().loadClass(BRIDGE_CLASS);
            MethodHandle verifyEntrypoint = bridgeHandle(
                    bridge, "verifyFabricFrontendEntrypoint", MethodType.methodType(void.class));
            verifyEntrypoint.invokeExact();
            MethodHandle embeddedHost = bridgeHandle(
                    bridge, "isEmbeddedHostEnabled", MethodType.methodType(boolean.class));
            if (!(boolean) embeddedHost.invokeExact()) {
                System.out.println("RS_FABRIC_PHASE4_PROBE_DISABLED reason=no-embedded-host");
                return;
            }
            runtimeDispatchInvalidated = bridgeHandle(
                    bridge, "isRuntimeDispatchInvalidated", MethodType.methodType(boolean.class));
            notifyServerStarted = bridgeHandle(
                    bridge, "serverStarted", MethodType.methodType(void.class, Object.class));
            notifyServerStopped = bridgeHandle(
                    bridge, "serverStopped", MethodType.methodType(void.class, Object.class));
        } catch (Throwable error) {
            throw new IllegalStateException("parent-loaded Fabric runtime bridge is unavailable", error);
        }

        ServerLifecycleEvents.SERVER_STARTED.register(Phase4EventProbeMod::captureServer);
        ServerLifecycleEvents.SERVER_STOPPED.register(Phase4EventProbeMod::releaseServer);

        if (!Boolean.getBoolean(EVENT_PROPERTY)) {
            System.out.printf("RS_FABRIC_PHASE4_EVENT_INTEREST_ZERO mod=%s%n", EVENT_PROPERTY);
            return;
        }

        ServerTickEvents.END_SERVER_TICK.register(Phase4EventProbeMod::observeRustDispatch);
        try {
            registerRustDispatcher = bridgeHandle(
                    bridge, "registerRustServerTickDispatcher", MethodType.methodType(void.class, Method.class));
            writeAndReadTickState = bridgeHandle(
                    bridge, "writeAndReadRustTickState", MethodType.methodType(long.class, Object.class, long.class));
            Method dispatcher = Phase4EventProbeMod.class.getMethod(
                    "dispatchRustTick", Object.class, long.class);
            registerRustDispatcher.invokeExact(dispatcher);
        } catch (Throwable error) {
            throw new IllegalStateException("Rust Fabric event dispatcher method is unavailable", error);
        }
        System.out.println("RS_FABRIC_PHASE4_TICK_LISTENER_REGISTERED");
    }

    private static void captureServer(MinecraftServer server) {
        invokeServerLifecycle(notifyServerStarted, server, "start");
    }

    private static void releaseServer(MinecraftServer server) {
        invokeServerLifecycle(notifyServerStopped, server, "stop");
    }

    private static void observeRustDispatch(MinecraftServer server) {
        Long rustTick = RUST_DISPATCH_TICK.get();
        if (rustTick == null) {
            return;
        }
        long delivered = DELIVERED_RUST_EVENTS.incrementAndGet();
        if (delivered != rustTick) {
            throw new IllegalStateException(
                    "Fabric END_SERVER_TICK delivered Rust event " + delivered
                            + ", expected " + rustTick);
        }
        if (rustTick == 1 || rustTick == 40) {
            System.out.printf(
                    "RS_FABRIC_PHASE4_EVENT_DELIVERED rust_tick=%d runtime_class=%s base_class=%s identity=%d%n",
                    rustTick,
                    server.getClass().getName(),
                    MinecraftServer.class.getName(),
                    System.identityHashCode(server));
        }
    }

    /** Invoked reflectively by the parent-loaded bridge on the Minecraft server thread. */
    public static long dispatchRustTick(Object value, long rustTick) {
        if (!(value instanceof MinecraftServer server)) {
            throw new IllegalArgumentException("Rust event dispatch object is not a MinecraftServer");
        }
        if (RUST_DISPATCH_TICK.get() != null) {
            throw new IllegalStateException("nested Rust Fabric tick dispatch is unsupported");
        }

        RUST_DISPATCH_TICK.set(rustTick);
        try {
            ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(server);
            if (runtimeDispatchInvalidated()) {
                return rustTick;
            }
            long delivered = DELIVERED_RUST_EVENTS.get();
            if (delivered != rustTick) {
                throw new IllegalStateException(
                        "Rust-originated Fabric event was not observed: delivered=" + delivered
                                + ", expected=" + rustTick);
            }
            final long observed;
            try {
                observed = (long) writeAndReadTickState.invokeExact((Object) server, rustTick);
            } catch (RuntimeException | Error failure) {
                throw failure;
            } catch (Throwable failure) {
                throw new IllegalStateException("Rust-to-Java Mixin tick state bridge failed", failure);
            }
            if (observed != rustTick) {
                throw new IllegalStateException(
                        "Rust-to-Java Mixin state round trip mismatch: returned " + rustTick
                                + ", observed " + observed);
            }
            if (rustTick == 40) {
                System.out.printf(
                        "RS_FABRIC_PHASE4_STATE_ROUNDTRIP value=%d runtime_class=%s base_class=%s identity=%d%n",
                        observed,
                        server.getClass().getName(),
                        MinecraftServer.class.getName(),
                        System.identityHashCode(server));
            }
            return observed;
        } finally {
            RUST_DISPATCH_TICK.remove();
        }
    }

    private static boolean runtimeDispatchInvalidated() {
        MethodHandle checker = runtimeDispatchInvalidated;
        if (checker == null) {
            throw new IllegalStateException("runtime dispatch invalidation latch is unavailable");
        }
        try {
            return (boolean) checker.invokeExact();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("could not read the runtime dispatch invalidation latch", failure);
        }
    }

    private static MethodHandle bridgeHandle(Class<?> bridge, String methodName, MethodType type)
            throws NoSuchMethodException, IllegalAccessException {
        return MethodHandles.publicLookup().findStatic(bridge, methodName, type);
    }

    private static void invokeServerLifecycle(MethodHandle callback, Object server, String action) {
        if (callback == null) {
            throw new IllegalStateException("Phase 4 server " + action + " callback was not captured");
        }
        try {
            callback.invokeExact(server);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Phase 4 server " + action + " callback failed", failure);
        }
    }
}
