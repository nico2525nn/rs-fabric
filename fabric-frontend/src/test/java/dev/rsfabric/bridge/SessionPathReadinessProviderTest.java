package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class SessionPathReadinessProviderTest {
    @Test
    void providerRejectsCallsThatDidNotComeFromTheObserverAgent() {
        var provider = new SessionPathReadinessProvider();
        var events = new ArrayList<String>();
        EvidenceSink sink = new EvidenceSink() {
            @Override
            public void sessionHookInstalled() {
                events.add("H");
            }

            @Override
            public void sessionPathRedirected() {
                events.add("R");
            }

            @Override
            public void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
                events.add("C-staged");
            }
        };

        provider.attach(sink);
        assertThrows(SecurityException.class, provider::reportVerifiedHookInstallation);
        assertThrows(SecurityException.class, provider::reportVerifiedSessionPath);
        assertEquals(List.of(), events);
    }

    @Test
    void providerCannotBeReattachedAfterItsRuntimeSinkIsSet() {
        var provider = new SessionPathReadinessProvider();
        EvidenceSink sink = new EvidenceSink() {
            @Override
            public void sessionHookInstalled() {}

            @Override
            public void sessionPathRedirected() {}

            @Override
            public void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {}
        };
        provider.attach(sink);

        assertThrows(IllegalStateException.class, () -> provider.attach(sink));
    }
}
