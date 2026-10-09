package dev.rsfabric.frontend.lifecycle;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Exercises Bridge entrypoints from hostile code running inside live Minecraft methods. */
public final class Phase8BridgeForgeryProbe {
    private Phase8BridgeForgeryProbe() {}

    public static void probeRunServer(Object server) {
        if (!"hidden".equals(System.getProperty("rsfabric.phase8.probe"))) {
            return;
        }
        reject("serverRunLoopEntered", new Class<?>[] {Object.class}, "direct trusted Mixin call", server);
        reject("authorizeServerStartAtSetupBoundary", new Class<?>[] {Object.class}, "direct trusted Mixin call", server);
        reject("serverStarted", new Class<?>[] {Object.class},
                "active Fabric frontend adapter", server);
        System.out.println("RS_FABRIC_PHASE8_HOSTILE_RUNSERVER_LIFECYCLE_REJECTED");
    }

    public static void probeShutdown(Object server) {
        if (!"hidden".equals(System.getProperty("rsfabric.phase8.probe"))) {
            return;
        }
        reject("authorizeServerStopAtShutdownBoundary", new Class<?>[] {Object.class}, "direct trusted Mixin call", server);
        reject("serverStopped", new Class<?>[] {Object.class},
                "active Fabric frontend adapter", server);
        System.out.println("RS_FABRIC_PHASE8_HOSTILE_EARLY_SHUTDOWN_REJECTED");
    }

    public static void probeWorldSession(Object levelStorage) {
        if (!"hidden".equals(System.getProperty("rsfabric.phase8.probe"))) {
            return;
        }
        reject("worldSessionOpening", new Class<?>[] {Object.class}, "direct trusted Mixin call", levelStorage);
        reject("worldSessionOpened", new Class<?>[] {Object.class}, "direct trusted Mixin call", levelStorage);
        System.out.println("RS_FABRIC_PHASE8_HOSTILE_WORLD_SESSION_REJECTED");
    }

    private static void reject(
            String methodName, Class<?>[] parameterTypes, String expected, Object... arguments) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            Method method = bridge.getMethod(methodName, parameterTypes);
            try {
                method.invoke(null, arguments);
            } catch (InvocationTargetException rejected) {
                Throwable cause = rejected.getCause();
                if (cause instanceof IllegalStateException stateFailure
                        && stateFailure.getMessage() != null
                        && stateFailure.getMessage().contains(expected)) {
                    return;
                }
                throw new IllegalStateException(
                        "forged Minecraft lifecycle call " + methodName + " failed at the wrong boundary", cause);
            }
            throw new IllegalStateException("forged Minecraft lifecycle call was admitted: " + methodName);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not exercise forged Bridge lifecycle call " + methodName, error);
        }
    }
}
