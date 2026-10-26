package dev.rsfabric.frontend.mixin;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Properties;

/** Accesses the parent-loaded runtime bridge without adding it to the frontend compile classpath. */
public final class M3ServerPropertiesBridge {
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String M3_TICK_GATE_PROPERTY = "rsfabric.m3.tickGate";

    private M3ServerPropertiesBridge() {}

    public static boolean isInstalledM3PlayerSessionRuntime() {
        return isInstalledM3PlayerSessionRuntime(ClassLoader.getSystemClassLoader());
    }

    static boolean isInstalledM3PlayerSessionRuntime(ClassLoader loader) {
        try {
            Class<?> bridge = bridgeClass(loader);
            if (bridge == null) {
                return false;
            }
            Method method = bridge.getMethod("isInstalledM3PlayerSessionRuntime");
            return (Boolean) method.invoke(null);
        } catch (InvocationTargetException error) {
            throw propagate("cannot inspect installed M3 authorization", error.getCause());
        } catch (ReflectiveOperationException | LinkageError error) {
            throw propagate("cannot access installed M3 authorization", error);
        }
    }

    public static Properties loadAuthorizedServerPropertiesSnapshot(Path path) throws IOException {
        try {
            Class<?> bridge = bridgeClass(ClassLoader.getSystemClassLoader());
            if (bridge == null) {
                throw new IllegalStateException("M3 server properties Mixin has no runtime bridge");
            }
            Method method = bridge.getMethod("loadM3ServerPropertiesSnapshot", Path.class);
            return (Properties) method.invoke(null, path);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof IOException ioError) {
                throw ioError;
            }
            throw propagate("cannot load installed M3 server.properties snapshot", cause);
        } catch (ReflectiveOperationException | LinkageError error) {
            throw propagate("cannot access installed M3 server.properties snapshot", error);
        }
    }

    private static Class<?> bridgeClass(ClassLoader loader) throws ClassNotFoundException {
        try {
            return Class.forName(BRIDGE_CLASS, true, loader);
        } catch (ClassNotFoundException error) {
            if (Boolean.getBoolean(M3_TICK_GATE_PROPERTY)) {
                throw new IllegalStateException("M3 server properties authorization bridge is unavailable", error);
            }
            return null;
        }
    }

    private static IllegalStateException propagate(String message, Throwable error) {
        if (error instanceof RuntimeException runtimeError) {
            throw runtimeError;
        }
        if (error instanceof Error fatalError) {
            throw fatalError;
        }
        return new IllegalStateException(message, error);
    }
}
