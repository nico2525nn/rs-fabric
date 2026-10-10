package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class PostMixinObserverAgentTest {
    @Test
    void hiddenClassIdentityProbeAllowsOnlyItsExactFixtureCallers() {
        Class<?> fixture = dev.rsfabric.phase8.Phase8DeoptimizationProbeMod.class;

        assertTrue(PostMixinObserverAgent.isHiddenProbeCaller(fixture, "probeNativeCallbackBypasses"));
        assertTrue(PostMixinObserverAgent.isHiddenProbeCaller(
                fixture, "rejectUnplannedClassDefinerFactoryInput"));
        assertFalse(PostMixinObserverAgent.isHiddenProbeCaller(fixture, "onEndTick"));
        assertFalse(PostMixinObserverAgent.isHiddenProbeCaller(PostMixinObserverAgentTest.class, "probeNativeCallbackBypasses"));
    }
}
