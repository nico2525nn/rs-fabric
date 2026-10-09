package dev.rsfabric.frontend.lifecycle;

import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class Phase8SaveFailureReporter {
    private static final AtomicBoolean POI_SERIALIZATION_FAILURE_INJECTED = new AtomicBoolean();
    private static final AtomicBoolean WORLD_CLOSE_FAILURE_INJECTED = new AtomicBoolean();

    private Phase8SaveFailureReporter() {}

    public static boolean shouldInjectPoiSerializationFailure(boolean pointOfInterestStorage) {
        return pointOfInterestStorage
                && Boolean.getBoolean("rsfabric.phase8.injectPoiSaveFailure")
                && POI_SERIALIZATION_FAILURE_INJECTED.compareAndSet(false, true);
    }

    public static boolean shouldInjectWorldCloseFailure() {
        return Boolean.getBoolean("rsfabric.phase8.injectWorldCloseFailure")
                && WORLD_CLOSE_FAILURE_INJECTED.compareAndSet(false, true);
    }

    public static void report(String message) {
        try {
            System.err.println("RS_FABRIC_PHASE8_SAVE_FAILURE_OBSERVED source=" + message);
            Class<?> bridge = ClassLoader.getSystemClassLoader()
                    .loadClass("dev.rsfabric.bridge.Phase4NativeEventBridge");
            bridge.getMethod("reportWorldSaveFailure", String.class).invoke(null, message);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not report Minecraft world-save failure", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system-loaded world-save bridge is unavailable", error);
        }
    }
}
