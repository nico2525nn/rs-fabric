package dev.rsfabric.frontend;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;

/** Internal listener used to verify Rust-originated guarded Fabric event dispatch. */
public final class Phase4EventProbeMod implements ModInitializer {
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String EMBEDDED_HOST_PROPERTY = "rsfabric.phase4.embeddedHost";
    private static final String EVENT_PROPERTY = "rsfabric.phase4.tickProbe";
    private static final String WORLD_STATE_PROBE_PROPERTY = "rsfabric.phase8.worldStateProbe";
    private static final String SOURCE_REQUIREMENT_PROPERTY = "rsfabric.phase8.sourceRequirementProbe";
    private static final long SOURCE_REQUIREMENT_SEQUENCE = 41;
    private static final String GENERATED_CLASS_BRIDGE =
            "dev.rsfabric.bridge.Phase8GeneratedClassRequirementBridge";
    private static final ThreadLocal<Long> RUST_DISPATCH_TICK = new ThreadLocal<>();
    private static final AtomicLong DELIVERED_RUST_EVENTS = new AtomicLong();
    private static volatile boolean serverCaptured;

    @Override
    public void onInitialize() {
        if (!Boolean.getBoolean(EMBEDDED_HOST_PROPERTY)) {
            System.out.println("RS_FABRIC_PHASE4_PROBE_DISABLED reason=no-embedded-host");
            return;
        }

        ServerLifecycleEvents.SERVER_STARTED.register(Phase4EventProbeMod::captureServer);
        ServerLifecycleEvents.SERVER_STOPPED.register(Phase4EventProbeMod::releaseServer);

        if (!Boolean.getBoolean(EVENT_PROPERTY)) {
            System.out.printf("RS_FABRIC_PHASE4_EVENT_INTEREST_ZERO mod=%s%n", EVENT_PROPERTY);
            return;
        }

        ServerTickEvents.END_SERVER_TICK.register(Phase4EventProbeMod::observeRustDispatch);
        try {
            Method dispatcher = Phase4EventProbeMod.class.getMethod(
                    "dispatchRustTick", Object.class, long.class);
            invokeBridge(
                    "registerRustServerTickDispatcher",
                    new Class<?>[] {Method.class},
                    dispatcher);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException("Rust Fabric event dispatcher method is unavailable", error);
        }
        System.out.println("RS_FABRIC_PHASE4_TICK_LISTENER_REGISTERED");
    }

    private static void captureServer(MinecraftServer server) {
        invokeBridge("serverStarted", new Class<?>[] {Object.class}, server);
        serverCaptured = true;
    }

    private static void releaseServer(MinecraftServer server) {
        Phase10ContaminationTracker.clearAtServerStop(server);
        try {
            invokeBridge("serverStopped", new Class<?>[] {Object.class}, server);
        } finally {
            serverCaptured = false;
        }
    }

    /** Indicates that the Rust bridge has captured the current server lifecycle. */
    public static boolean hasCapturedServer() {
        return serverCaptured;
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
            boolean worldStateProbe = Boolean.getBoolean(WORLD_STATE_PROBE_PROPERTY);
            ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(server);
            if (rustTick == SOURCE_REQUIREMENT_SEQUENCE
                    && Boolean.getBoolean(SOURCE_REQUIREMENT_PROPERTY)) {
                Object scope = invokeGeneratedClassBridge(
                        "beginPhase8GeneratedClassRequirementScope", new Class<?>[] {long.class}, rustTick);
                try {
                    if (runPhase8LateLocalRefFixture()) {
                        throw new IllegalStateException(
                                "generated LocalBooleanRef Mixin did not change the fixture result");
                    }
                } finally {
                    invokeGeneratedClassBridge(
                            "endPhase8GeneratedClassRequirementScope", new Class<?>[] {Object.class}, scope);
                }
                System.err.printf(
                        "RS_FABRIC_PHASE8_MIXINEXTRAS_LATE_LOCAL_REF_FIXTURE_PASSED rust_sequence=%d%n",
                        rustTick);
            }
            long delivered = DELIVERED_RUST_EVENTS.get();
            if (delivered != rustTick) {
                throw new IllegalStateException(
                        "Rust-originated Fabric event was not observed: delivered=" + delivered
                                + ", expected=" + rustTick);
            }
            long observed = (long) invokeBridge(
                    "writeAndReadRustTickState",
                    new Class<?>[] {Object.class, long.class},
                    server,
                    rustTick);
            if (observed != rustTick) {
                throw new IllegalStateException(
                        "Rust-to-Java Mixin state round trip mismatch: returned " + rustTick
                                + ", observed " + observed);
            }
            long observedWorldState = -1;
            String observedModState = "disabled";
            if (worldStateProbe) {
                observedWorldState = Phase4WorldState.writeRustEventSequence(server, rustTick);
                observedModState = Phase4WorldState.readModState(server);
                if (observedWorldState != rustTick
                        || Phase4WorldState.readRustEventSequence(server) != rustTick
                        || !Phase4WorldState.MOD_STATE.equals(observedModState)) {
                    throw new IllegalStateException(
                            "Rust event did not round-trip through the actual overworld PersistentState");
                }
            }
            if (rustTick == 40) {
                System.out.printf(
                        "RS_FABRIC_PHASE4_STATE_ROUNDTRIP value=%d runtime_class=%s base_class=%s identity=%d%n",
                        observed,
                        server.getClass().getName(),
                        MinecraftServer.class.getName(),
                        System.identityHashCode(server));
                if (worldStateProbe) {
                    System.out.printf(
                            "RS_FABRIC_PHASE8_WORLD_STATE_ROUNDTRIP value=%d source=overworld-persistent-state mod_state=%s runtime_class=%s identity=%d%n",
                            observedWorldState,
                            observedModState,
                            server.getClass().getName(),
                            System.identityHashCode(server));
                }
            }
            return worldStateProbe ? observedWorldState : observed;
        } finally {
            RUST_DISPATCH_TICK.remove();
        }
    }

    private static Object invokeBridge(String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(BRIDGE_CLASS);
            Method method = bridge.getMethod(methodName, parameterTypes);
            return method.invoke(null, args);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 4 Rust bridge invocation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 4 Rust bridge is unavailable", error);
        }
    }

    private static boolean runPhase8LateLocalRefFixture() {
        try {
            Class<?> target = Class.forName(
                    "dev.rsfabric.frontend.Phase8RuntimeRequirementLocalRefTarget",
                    true,
                    Phase4EventProbeMod.class.getClassLoader());
            return (boolean) target.getMethod("compute").invoke(null);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 8 generated LocalBooleanRef fixture failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 generated LocalBooleanRef fixture is unavailable", error);
        }
    }

    private static Object invokeGeneratedClassBridge(
            String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(GENERATED_CLASS_BRIDGE);
            return bridge.getMethod(methodName, parameterTypes).invoke(null, args);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException(
                    "Phase 8 generated-class requirement bridge invocation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 8 generated-class requirement bridge is unavailable", error);
        }
    }
}
