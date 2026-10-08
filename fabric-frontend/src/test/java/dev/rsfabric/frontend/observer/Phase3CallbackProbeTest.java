package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.rsfabric.bridge.Phase3CallbackProbe;
import org.junit.jupiter.api.Test;

final class Phase3CallbackProbeTest {
    @Test
    void returnsRuntimeVersionAndPayloadAsOneCallbackResult() {
        assertEquals(
                "17|jvm-callback:round-trip-雪🚀",
                Phase3CallbackProbe.onRustInvocation("round-trip-雪🚀"));
    }
}
