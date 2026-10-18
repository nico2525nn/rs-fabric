package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class EffectivePropertiesReadinessProviderTest {
    @Test
    void acceptedReceiptForwardsCopiesToItsTypedSinkOnce() {
        var callCount = new AtomicInteger();
        byte[][] loaded = {null};
        byte[][] raw = {null};
        EvidenceSink sink = new EvidenceSink() {
            @Override
            public void sessionHookInstalled() {}

            @Override
            public void sessionPathRedirected() {}

            @Override
            public void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
                callCount.incrementAndGet();
                loaded[0] = loadedPropertiesDigest.clone();
                raw[0] = rawServerPropertiesDigest.clone();
            }

            @Override
            public void authenticatedBind(Object channel, InetAddress requestedAddress, int requestedPort) {}

            @Override
            public void serverSetup(boolean started) {}
        };
        var provider = new EffectivePropertiesReadinessProvider();
        provider.attach(sink);
        byte[] loadedDigest = digest(0x31);
        byte[] rawDigest = digest(0x72);

        accept(provider, loadedDigest, rawDigest);
        loadedDigest[0] = 0;
        rawDigest[0] = 0;

        assertEquals(1, callCount.get());
        assertArrayEquals(digest(0x31), loaded[0]);
        assertArrayEquals(digest(0x72), raw[0]);
        assertThrows(IllegalStateException.class, () -> accept(provider, digest(1), digest(2)));
        assertEquals(1, callCount.get());
    }

    @Test
    void rejectsMalformedDigestsAndDirectUnauthenticatedProviderCalls() {
        var callCount = new AtomicInteger();
        var provider = new EffectivePropertiesReadinessProvider();
        provider.attach(new EvidenceSink() {
            @Override
            public void sessionHookInstalled() {}

            @Override
            public void sessionPathRedirected() {}

            @Override
            public void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
                callCount.incrementAndGet();
            }

            @Override
            public void authenticatedBind(Object channel, InetAddress requestedAddress, int requestedPort) {}

            @Override
            public void serverSetup(boolean started) {}
        });

        assertThrows(IllegalStateException.class, () -> accept(provider, new byte[31], new byte[32]));
        assertThrows(SecurityException.class,
                () -> provider.reportVerifiedEffectiveProperties(new byte[32], new byte[32]));
        assertEquals(0, callCount.get());
    }

    private static void accept(EffectivePropertiesReadinessProvider provider, byte[] loaded, byte[] raw) {
        try {
            Method method = EffectivePropertiesReadinessProvider.class.getDeclaredMethod(
                    "acceptVerifiedEffectiveProperties", byte[].class, byte[].class);
            method.setAccessible(true);
            method.invoke(provider, loaded, raw);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof RuntimeException runtimeException) throw runtimeException;
            if (cause instanceof Error error) throw error;
            throw new AssertionError(cause);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static byte[] digest(int value) {
        byte[] digest = new byte[32];
        Arrays.fill(digest, (byte) value);
        return digest;
    }
}
