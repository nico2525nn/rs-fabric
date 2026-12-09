package dev.rsfabric.frontend;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Fault and probe inputs of one M3 fixture run, read once.
 *
 * <p>An installed scenario run names a Rust-written {@code java.util.Properties} file with
 * {@value #PROPERTY}. Phase 4 and the persistent Hybrid entry still pass the same inputs as
 * process environment variables. Without either source every input is absent, so production
 * behaviour does not depend on this class.
 */
public record M3FixtureScenario(
        String durabilityForceFailure,
        String participantDurabilityForceFailure,
        String playerDataForceDelayMillis,
        String regionDurabilityDelayMillis,
        String participantDurabilityDelayMillis,
        RegionWriteFault regionWriteFault,
        Set<Switch> switches) {
    public static final String PROPERTY = "rsfabric.m3.scenario";

    /** The region-write fault shim's mode, delay and arm/active file paths. */
    public record RegionWriteFault(String mode, String delayMillis, String armFile, String activeFile) {}

    /** Boolean fixture probes. */
    public enum Switch {
        CONCURRENT_ACTION_START_OVERLAP("RS_FABRIC_M3_TEST_CONCURRENT_ACTION_START_OVERLAP"),
        DURABLE_RECEIPT_REPLAY("RS_FABRIC_M3_TEST_DURABLE_RECEIPT_REPLAY"),
        HOLD_STOPPED_SERVER_THREAD("RS_FABRIC_M3_TEST_HOLD_STOPPED_SERVER_THREAD"),
        FULL_JAVA_HANDOFF("RS_FABRIC_M3_TEST_FULL_JAVA_HANDOFF"),
        WORLD_SNAPSHOT_SEQUENCE_MISMATCH("RS_FABRIC_M3_INJECT_WORLD_SNAPSHOT_SEQUENCE_MISMATCH");

        private final String input;

        Switch(String input) {
            this.input = input;
        }
    }

    private static final String DURABILITY_FORCE_FAILURE = "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE";
    private static final String PARTICIPANT_FORCE_FAILURE =
            "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE";
    private static final String PLAYERDATA_FORCE_DELAY = "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS";
    private static final String REGION_DURABILITY_DELAY = "RS_FABRIC_M3_TEST_REGION_DURABILITY_DELAY_MS";
    private static final String PARTICIPANT_DURABILITY_DELAY = "RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS";
    private static final String REGION_WRITE_FAULT = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT";
    private static final String REGION_WRITE_DELAY = "RS_FABRIC_M3_TEST_REGION_WRITE_DELAY_MS";
    private static final String REGION_WRITE_ARM_FILE = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ARM_FILE";
    private static final String REGION_WRITE_ACTIVE_FILE = "RS_FABRIC_M3_TEST_REGION_WRITE_FAULT_ACTIVE_FILE";
    private static final long MAX_FILE_BYTES = 64 * 1024;

    private static volatile M3FixtureScenario current;

    public M3FixtureScenario {
        switches = Set.copyOf(switches);
    }

    /** The inputs of this JVM, loaded on first use. */
    public static M3FixtureScenario current() {
        M3FixtureScenario loaded = current;
        if (loaded == null) {
            synchronized (M3FixtureScenario.class) {
                loaded = current;
                if (loaded == null) {
                    String path = System.getProperty(PROPERTY);
                    loaded = path == null ? from(System::getenv) : fromFile(Path.of(path));
                    current = loaded;
                }
            }
        }
        return loaded;
    }

    public boolean has(Switch value) {
        return switches.contains(value);
    }

    static M3FixtureScenario fromFile(Path path) {
        try {
            if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path) > MAX_FILE_BYTES) {
                throw new IllegalStateException("M3 fixture scenario must be a small absolute regular file: " + path);
            }
            Properties properties = new Properties();
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            Map<String, String> values = new java.util.HashMap<>();
            for (String name : properties.stringPropertyNames()) {
                values.put(name, properties.getProperty(name));
            }
            M3FixtureScenario scenario = from(values::remove);
            if (!values.isEmpty()) {
                throw new IllegalStateException("M3 fixture scenario has unknown inputs " + values.keySet());
            }
            return scenario;
        } catch (IOException error) {
            throw new IllegalStateException("cannot read M3 fixture scenario " + path, error);
        }
    }

    static M3FixtureScenario from(UnaryOperator<String> input) {
        String regionWriteMode = input.apply(REGION_WRITE_FAULT);
        String regionWriteDelay = input.apply(REGION_WRITE_DELAY);
        String armFile = input.apply(REGION_WRITE_ARM_FILE);
        String activeFile = input.apply(REGION_WRITE_ACTIVE_FILE);
        RegionWriteFault regionWriteFault =
                regionWriteMode == null && regionWriteDelay == null && armFile == null && activeFile == null
                        ? null
                        : new RegionWriteFault(regionWriteMode, regionWriteDelay, armFile, activeFile);
        java.util.EnumSet<Switch> switches = java.util.EnumSet.noneOf(Switch.class);
        for (Switch value : Switch.values()) {
            if ("1".equals(input.apply(value.input))) {
                switches.add(value);
            }
        }
        return new M3FixtureScenario(
                input.apply(DURABILITY_FORCE_FAILURE),
                input.apply(PARTICIPANT_FORCE_FAILURE),
                input.apply(PLAYERDATA_FORCE_DELAY),
                input.apply(REGION_DURABILITY_DELAY),
                input.apply(PARTICIPANT_DURABILITY_DELAY),
                regionWriteFault,
                switches);
    }
}
