package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class M3FixtureScenarioTest {
    @TempDir
    Path directory;

    @Test
    void absentInputsLeaveEveryProbeOff() {
        M3FixtureScenario scenario = M3FixtureScenario.from(name -> null);
        assertNull(scenario.durabilityForceFailure());
        assertNull(scenario.regionWriteFault());
        assertEquals(Set.of(), scenario.switches());
    }

    @Test
    void scenarioFileCarriesTheSameInputsAsTheEnvironment() throws Exception {
        Path file = directory.resolve("scenario.properties");
        Files.writeString(file, String.join("\n",
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE=participant-file",
                "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS=7000",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT=delay",
                "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS=52000",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE=/run/a\\\\b",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE=/run/active",
                "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF=1",
                "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP=1",
                ""), StandardCharsets.UTF_8);
        M3FixtureScenario fromFile = M3FixtureScenario.fromFile(file);
        Map<String, String> environment = Map.of(
                "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE", "participant-file",
                "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS", "7000",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT", "delay",
                "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS", "52000",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE", "/run/a\\b",
                "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE", "/run/active",
                "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF", "1",
                "RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP", "1");
        assertEquals(M3FixtureScenario.from(environment::get), fromFile);
        assertEquals("/run/a\\b", fromFile.regionWriteFault().armFile());
        assertTrue(fromFile.has(M3FixtureScenario.Switch.FULL_JAVA_HANDOFF));
    }

    @Test
    void scenarioFileRejectsUnknownInputsSwitchValuesSymlinksAndRelativePaths() throws Exception {
        Path file = directory.resolve("scenario.properties");
        Files.writeString(file, "RS_FABRIC_M3_TEST_UNKNOWN=1\n", StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> M3FixtureScenario.fromFile(file));
        Files.writeString(file, "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF=0\n", StandardCharsets.UTF_8);
        assertThrows(IllegalStateException.class, () -> M3FixtureScenario.fromFile(file));
        Files.writeString(file, "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF=1\n", StandardCharsets.UTF_8);
        Path link = Files.createSymbolicLink(directory.resolve("link.properties"), file);
        assertThrows(IllegalStateException.class, () -> M3FixtureScenario.fromFile(link));
        assertThrows(IllegalStateException.class, () -> M3FixtureScenario.fromFile(Path.of("scenario.properties")));
    }

    @Test
    void consumingTheScenarioFileDeletesIt() throws Exception {
        Path file = directory.resolve("scenario.properties");
        Files.writeString(file, "RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF=1\n", StandardCharsets.UTF_8);
        assertTrue(M3FixtureScenario.consume(file).has(M3FixtureScenario.Switch.FULL_JAVA_HANDOFF));
        assertFalse(Files.exists(file));
    }
}
