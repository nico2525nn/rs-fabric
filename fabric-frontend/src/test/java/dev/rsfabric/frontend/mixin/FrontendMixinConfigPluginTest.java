package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class FrontendMixinConfigPluginTest {
    @Test
    void m3TickGateInjectionIsAbsentFromOrdinaryFabricLaunches() {
        String property = "rsfabric.m3.tickGate";
        String previousValue = System.getProperty(property);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String server = "net.minecraft.server.MinecraftServer";
        String gateMixin = "dev.rsfabric.frontend.mixin.MinecraftServerTickGateMixin";
        String observerMixin = "dev.rsfabric.frontend.mixin.MinecraftServerProbeMixin";

        try {
            System.clearProperty(property);
            assertFalse(plugin.shouldApplyMixin(server, gateMixin));
            assertTrue(plugin.shouldApplyMixin(server, observerMixin));

            System.setProperty(property, "true");
            assertTrue(plugin.shouldApplyMixin(server, gateMixin));
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
        }
    }
}
