package dev.rsfabric.phase8;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class Phase8DeoptimizationProbeModTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void ordinaryModInitializationDoesNotReadOrCreateServerProperties() throws Exception {
        String priorUserDirectory = System.getProperty("user.dir");
        String priorProbe = System.getProperty("rsfabric.phase8.probe");
        String priorRestartVerification = System.getProperty("rsfabric.phase8.verifyRestart");
        try {
            System.setProperty("user.dir", temporaryDirectory.toString());
            System.clearProperty("rsfabric.phase8.probe");
            System.clearProperty("rsfabric.phase8.verifyRestart");

            new Phase8DeoptimizationProbeMod().onInitialize();

            assertFalse(Files.exists(temporaryDirectory.resolve("server.properties")));
        } finally {
            restoreProperty("user.dir", priorUserDirectory);
            restoreProperty("rsfabric.phase8.probe", priorProbe);
            restoreProperty("rsfabric.phase8.verifyRestart", priorRestartVerification);
        }
    }

    private static void restoreProperty(String name, String priorValue) {
        if (priorValue == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, priorValue);
        }
    }
}
