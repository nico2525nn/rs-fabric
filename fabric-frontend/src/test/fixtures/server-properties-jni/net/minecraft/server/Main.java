package net.minecraft.server;

import dev.rsfabric.bridge.ServerPropertiesEvidence;
import java.nio.file.Path;
import java.util.Properties;
import net.minecraft.server.dedicated.AbstractPropertiesHandler;
import net.minecraft.server.dedicated.ServerPropertiesHandler;
import net.minecraft.server.dedicated.ServerPropertiesLoader;

public final class Main {
    public static void main(String[] arguments) throws Exception {
        Properties loaded = AbstractPropertiesHandler.loadProperties(Path.of("server.properties"));
        ServerPropertiesHandler handler = new ServerPropertiesHandler(loaded);
        ServerPropertiesLoader loader = new ServerPropertiesLoader(handler);
        loader.store();
        String effectiveLevelName = handler.levelName;
        ServerPropertiesEvidence.requireServerPropertiesEvidenceBeforeWorldUse();
        if (!"jni-e2e-world".equals(effectiveLevelName)) {
            throw new AssertionError("unexpected effective level name: " + effectiveLevelName);
        }
    }
}
