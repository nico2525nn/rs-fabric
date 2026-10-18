package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.rsfabric.bridge.FullJavaReadinessProtocol;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Version;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;

final class NativeReadinessEvidenceSinkTest {
    @Test
    void legacyV1CannotStageAnEffectivePropertiesCRecord() {
        var sink = new NativeReadinessEvidenceSink(Version.LEGACY_V1);

        assertThrows(
                IllegalStateException.class,
                () -> sink.effectiveProperties(new byte[32], new byte[32]));
    }

    @Test
    void authenticatedV2EmitsBindOnlyAfterThePropertiesReceipt() throws Exception {
        var events = new ArrayList<String>();
        byte[][] cPayload = {null};
        Object channel = new Object();
        InetAddress address = InetAddress.getByName("127.0.0.1");
        var sink = new NativeReadinessEvidenceSink(Version.AUTHENTICATED_V2, new TestCallbacks(events, cPayload));

        assertThrows(
                IllegalStateException.class,
                () -> sink.authenticatedBind(channel, address, 25565));
        sink.effectiveProperties(digest(1), digest(2));
        sink.sessionPathRedirected();
        sink.authenticatedBind(channel, address, 25565);
        sink.serverSetup(true);

        assertEquals(List.of("R", "C", "B", "D"), events);
        assertThrows(
                IllegalStateException.class,
                () -> sink.authenticatedBind(channel, address, 25565));
        assertThrows(IllegalStateException.class, () -> sink.serverSetup(true));
        assertThrows(
                IllegalStateException.class,
                () -> new NativeReadinessEvidenceSink(Version.LEGACY_V1)
                        .authenticatedBind(channel, address, 25565));
        assertThrows(
                IllegalStateException.class,
                () -> new NativeReadinessEvidenceSink(Version.LEGACY_V1).serverSetup(true));
        assertEquals(List.of("R", "C", "B", "D"), events);
    }

    @Test
    void authenticatedV2StartupStopIsTerminalAndRequiresAPrecedingBind() throws Exception {
        var events = new ArrayList<String>();
        byte[][] cPayload = {null};
        Object channel = new Object();
        InetAddress address = InetAddress.getByName("127.0.0.1");
        var sink = new NativeReadinessEvidenceSink(Version.AUTHENTICATED_V2, new TestCallbacks(events, cPayload));

        assertThrows(IllegalStateException.class, () -> sink.serverSetup(false));
        sink.effectiveProperties(digest(1), digest(2));
        sink.sessionPathRedirected();
        assertThrows(IllegalStateException.class, () -> sink.serverSetup(false));
        sink.authenticatedBind(channel, address, 25565);
        sink.serverSetup(false);

        assertEquals(List.of("R", "C", "B", "S"), events);
    }

    @Test
    void authenticatedV2StagesCAndFlushesItOnlyAfterR() {
        var events = new ArrayList<String>();
        byte[][] cPayload = {null};
        var sink = new NativeReadinessEvidenceSink(Version.AUTHENTICATED_V2, new TestCallbacks(events, cPayload));
        byte[] loadedDigest = digest(0x12);
        byte[] rawDigest = digest(0x9a);
        byte[] expectedPayload = FullJavaReadinessProtocol.encodeAuthenticatedV2PropertiesPayload(
                loadedDigest.clone(), rawDigest.clone());

        sink.effectiveProperties(loadedDigest, rawDigest);
        loadedDigest[0] = 0;
        rawDigest[0] = 0;

        assertEquals(List.of(), events);
        sink.sessionPathRedirected();

        assertEquals(List.of("R", "C"), events);
        assertArrayEquals(expectedPayload, cPayload[0]);
        assertThrows(IllegalStateException.class, sink::sessionPathRedirected);
        assertEquals(List.of("R", "C"), events);
    }

    @Test
    void authenticatedV2RejectsOutOfOrderOrDuplicatedPropertiesEvidenceBeforeNativeWrites() {
        var events = new ArrayList<String>();
        byte[][] cPayload = {null};
        var sink = new NativeReadinessEvidenceSink(Version.AUTHENTICATED_V2, new TestCallbacks(events, cPayload));

        assertThrows(IllegalStateException.class, sink::sessionPathRedirected);
        assertEquals(List.of(), events);

        sink.effectiveProperties(digest(1), digest(2));
        assertThrows(
                IllegalStateException.class,
                () -> sink.effectiveProperties(digest(3), digest(4)));
        assertEquals(List.of(), events);
    }

    @Test
    void legacyV1StillEmitsOnlyItsExistingSessionPathRecord() {
        var events = new ArrayList<String>();
        byte[][] cPayload = {null};
        var sink = new NativeReadinessEvidenceSink(Version.LEGACY_V1, new TestCallbacks(events, cPayload));

        sink.sessionPathRedirected();

        assertEquals(List.of("R"), events);
        assertEquals(null, cPayload[0]);
    }

    private static byte[] digest(int value) {
        byte[] digest = new byte[32];
        Arrays.fill(digest, (byte) value);
        return digest;
    }

    private record TestCallbacks(List<String> events, byte[][] cPayload)
            implements NativeReadinessEvidenceSink.Callbacks {
        @Override
        public void sessionHookInstalled() {
            events.add("H");
        }

        @Override
        public void sessionPathRedirected() {
            events.add("R");
        }

        @Override
        public void effectivePropertiesV2(byte[] payload) {
            events.add("C");
            cPayload[0] = payload.clone();
        }

        @Override
        public void authenticatedBindV2(Object channel, InetAddress requestedAddress, int requestedPort) {
            events.add("B");
        }

        @Override
        public void serverSetupV2(boolean started) {
            events.add(started ? "D" : "S");
        }
    }
}
