package dev.rsfabric.noop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Pauses before Minecraft reads server.properties for a live preflight race check. */
public final class Phase8PropertiesStartupRaceProbe implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        if (!Boolean.getBoolean("rsfabric.test.propertiesStartupRaceProbe")) return;
        String gate = System.getenv("RS_FABRIC_SMOKE_PROPERTIES_RACE_GATE");
        if (gate == null || gate.isBlank()) {
            throw new IllegalStateException("the properties startup-race gate path is missing");
        }
        Path gatePath = Path.of(gate);
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        System.err.println("RS_FABRIC_PHASE8_PROPERTIES_RACE_GATE waiting");
        while (!Files.exists(gatePath)) {
            if (Instant.now().isAfter(deadline)) {
                throw new IllegalStateException("the properties startup-race gate timed out");
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("the properties startup-race gate was interrupted", error);
            }
        }
        System.err.println("RS_FABRIC_PHASE8_PROPERTIES_RACE_GATE released");
    }
}
