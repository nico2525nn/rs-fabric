package dev.rsfabric.bridge;

import java.nio.file.Path;
import java.util.Properties;

/** No-op same-name class used to guard the installed JVM classpath order. */
public final class Phase4NativeEventBridge {
    static {
        System.err.println("RS_FABRIC_M3_BRIDGE_SHADOW_CLASS_LOADED");
    }

    private Phase4NativeEventBridge() {}

    public static boolean isInstalledM3PlayerSessionRuntime() {
        return false;
    }

    public static Properties loadM3ServerPropertiesSnapshot(Path ignored) {
        return new Properties();
    }
}
