package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;

final class ServerSetupReadinessProviderTest {
    @Test
    void providerRejectsDirectCallsAndCannotBeReattached() {
        var provider = new ServerSetupReadinessProvider();
        var sink = new FullJavaReadinessProtocol.EvidenceSink() {
            @Override
            public void sessionHookInstalled() {}

            @Override
            public void sessionPathRedirected() {}

            @Override
            public void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {}

            @Override
            public void authenticatedBind(Object channel, InetAddress requestedAddress, int requestedPort) {}

            @Override
            public void serverSetup(boolean started) {}
        };
        provider.attach(sink);

        assertThrows(SecurityException.class, () -> provider.reportVerifiedServerSetup(true));
        assertThrows(IllegalStateException.class, () -> provider.attach(sink));
    }
}
