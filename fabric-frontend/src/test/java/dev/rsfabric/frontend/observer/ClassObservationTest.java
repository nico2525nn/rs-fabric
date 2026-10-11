package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

final class ClassObservationTest {
    private static final String PROBE_CLASS = "net/minecraft/server/MinecraftServer";
    private static final String MARKER = "rs-fabric-phase2-post-mixin-v1";

    @Test
    void detectsTheProbeMarkerOnlyOnTheConfiguredTarget() throws IOException {
        byte[] classBytes = classBytesWithString(MARKER);

        ClassObservation probe = ClassObservation.capture(
                PROBE_CLASS,
                getClass().getClassLoader(),
                classBytes,
                PROBE_CLASS,
                ClassObservation.utf8(MARKER),
                java.util.List.of());
        ClassObservation other = ClassObservation.capture(
                "net/minecraft/server/OtherClass",
                getClass().getClassLoader(),
                classBytes,
                PROBE_CLASS,
                ClassObservation.utf8(MARKER),
                java.util.List.of());

        assertTrue(probe.probeMarkerPresent());
        assertFalse(other.probeMarkerPresent());
        assertEquals(61, probe.classFileMajorVersion());
        assertEquals(classBytes.length, probe.byteLength());
    }

    @Test
    void hashesTheExactObservedBytes() {
        ClassObservation observation = ClassObservation.capture(
                PROBE_CLASS,
                null,
                "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                PROBE_CLASS,
                ClassObservation.utf8(MARKER),
                java.util.List.of());

        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                observation.sha256());
        assertEquals("bootstrap", observation.loaderClass());
    }

    @Test
    void jsonEscapesControlCharactersAndQuotes() {
        assertEquals("\"a\\\"b\\\\c\\nd\"", ClassObservation.jsonString("a\"b\\c\nd"));
    }

    @Test
    void serializedJsonByteBudgetMatchesTheUtf8Output() {
        ClassObservation observation = ClassObservation.capture(
                "sample/雪😀\u0001",
                getClass().getClassLoader(),
                "abc".getBytes(StandardCharsets.UTF_8),
                PROBE_CLASS,
                ClassObservation.utf8(MARKER),
                List.of(new MixinMergedMethodReader.ObservedMethod(
                        "run😀", "(Ljava/lang/String;)V", "dev.example.Mixin")));

        assertEquals(observation.toJson().getBytes(StandardCharsets.UTF_8).length,
                observation.serializedJsonUtf8ByteLength());
    }

    private static byte[] classBytesWithString(String value) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(new byte[] {
                (byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe,
                0, 0, 0, 61,
        });
        bytes.write(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return bytes.toByteArray();
    }
}
