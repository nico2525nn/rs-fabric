package dev.rsfabric.frontend.mixin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

final class FrontendMixinConfigPluginTest {
    @Test
    void standaloneFullJavaSkipsTheM3PropertiesMixinWhenTheRuntimeBridgeIsAbsent() {
        String property = "rsfabric.m3.tickGate";
        String previousValue = System.getProperty(property);
        ClassLoader withoutRuntimeBridge = new ClassLoader(null) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if ("dev.rsfabric.bridge.Phase4NativeEventBridge".equals(name)) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };

        try {
            System.clearProperty(property);
            assertFalse(M3ServerPropertiesBridge.isInstalledM3PlayerSessionRuntime(withoutRuntimeBridge));

            System.setProperty(property, "true");
            assertThrows(
                    IllegalStateException.class,
                    () -> M3ServerPropertiesBridge.isInstalledM3PlayerSessionRuntime(withoutRuntimeBridge));
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
        }
    }

    @Test
    void onLoadLatchesRepeatBreakProfileAndRejectsTheCallbackProbeVariant() {
        String repeatProperty = "rsfabric.m3.playerActionRepeat";
        String callbackProperty = "rsfabric.m3.playerFabricModMutationProbe";
        String priorRepeat = System.getProperty(repeatProperty);
        String priorCallback = System.getProperty(callbackProperty);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        try {
            System.setProperty(repeatProperty, "true");
            System.clearProperty(callbackProperty);
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertTrue(FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched());

            System.setProperty(callbackProperty, "true");
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertFalse(FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched());
        } finally {
            if (priorRepeat == null) System.clearProperty(repeatProperty);
            else System.setProperty(repeatProperty, priorRepeat);
            if (priorCallback == null) System.clearProperty(callbackProperty);
            else System.setProperty(callbackProperty, priorCallback);
            plugin.onLoad("dev.rsfabric.frontend.mixin");
        }
    }

    @Test
    void onLoadClassHasNoGameOrBridgeClassDependency() throws Exception {
        try (InputStream input = FrontendMixinConfigPlugin.class.getResourceAsStream(
                "FrontendMixinConfigPlugin.class")) {
            assertTrue(input != null, "plugin class bytes are available");
            String constants = new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertFalse(constants.contains("M3PlayerSessionBridge"));
            assertFalse(constants.contains("net/minecraft"));
        }
    }

    @Test
    void m3TickGateInjectionIsAbsentFromOrdinaryFabricLaunches() {
        String property = "rsfabric.m3.tickGate";
        String previousValue = System.getProperty(property);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String server = "net.minecraft.server.MinecraftServer";
        String gateMixin = "dev.rsfabric.frontend.mixin.MinecraftServerTickGateMixin";
        String playerSaveGuardMixin = "dev.rsfabric.frontend.mixin.PlayerManagerSaveGuardMixin";
        String worldGateMixin = "dev.rsfabric.frontend.mixin.ServerWorldTickGateMixin";
        String chunkSaveGuardMixin =
                "dev.rsfabric.frontend.mixin.ThreadedAnvilChunkStorageSaveGuardMixin";
        String entityChunkSaveFenceMixin =
                "dev.rsfabric.frontend.mixin.EntityChunkDataAccessSaveFenceMixin";
        String entityManagerSaveFenceMixin =
                "dev.rsfabric.frontend.mixin.ServerEntityManagerSaveFenceMixin";
        String worldDomainTraceMixin = "dev.rsfabric.frontend.mixin.ServerWorldTickDomainTraceMixin";
        String worldTimeWriteGuardMixin = "dev.rsfabric.frontend.mixin.M3WorldTimeWriteGuardMixin";
        String scheduledEventCallbackScopeMixin =
                "dev.rsfabric.frontend.mixin.M3ScheduledEventCallbackScopeMixin";
        String worldPropertiesAccessorMixin = "dev.rsfabric.frontend.mixin.M3ServerWorldPropertiesAccessor";
        String serverWorldDispatchTraceMixin =
                "dev.rsfabric.frontend.mixin.MinecraftServerWorldDispatchTraceMixin";
        String observerMixin = "dev.rsfabric.frontend.mixin.MinecraftServerProbeMixin";

        try {
            System.clearProperty(property);
            assertFalse(plugin.shouldApplyMixin(server, gateMixin));
            assertFalse(plugin.shouldApplyMixin("net.minecraft.server.PlayerManager", playerSaveGuardMixin));
            assertFalse(plugin.shouldApplyMixin("net.minecraft.server.world.ServerWorld", worldGateMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ThreadedAnvilChunkStorage", chunkSaveGuardMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.world.storage.EntityChunkDataAccess", entityChunkSaveFenceMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ServerEntityManager", entityManagerSaveFenceMixin));
            assertFalse(plugin.shouldApplyMixin("net.minecraft.server.world.ServerWorld", worldDomainTraceMixin));
            assertFalse(plugin.shouldApplyMixin("net.minecraft.world.level.LevelProperties", worldTimeWriteGuardMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.world.timer.Timer", scheduledEventCallbackScopeMixin));
            assertFalse(plugin.shouldApplyMixin("net.minecraft.server.world.ServerWorld", worldPropertiesAccessorMixin));
            assertFalse(plugin.shouldApplyMixin(server, serverWorldDispatchTraceMixin));
            assertTrue(plugin.shouldApplyMixin(server, observerMixin));

            System.setProperty(property, "true");
            assertTrue(plugin.shouldApplyMixin(server, gateMixin));
            assertTrue(plugin.shouldApplyMixin("net.minecraft.server.PlayerManager", playerSaveGuardMixin));
            assertTrue(plugin.shouldApplyMixin("net.minecraft.server.world.ServerWorld", worldGateMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ThreadedAnvilChunkStorage", chunkSaveGuardMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.world.storage.EntityChunkDataAccess", entityChunkSaveFenceMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ServerEntityManager", entityManagerSaveFenceMixin));
            assertTrue(plugin.shouldApplyMixin("net.minecraft.server.world.ServerWorld", worldDomainTraceMixin));
            assertTrue(plugin.shouldApplyMixin("net.minecraft.world.level.LevelProperties", worldTimeWriteGuardMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.world.timer.Timer", scheduledEventCallbackScopeMixin));
            assertTrue(plugin.shouldApplyMixin("net.minecraft.server.world.ServerWorld", worldPropertiesAccessorMixin));
            assertTrue(plugin.shouldApplyMixin(server, serverWorldDispatchTraceMixin));
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
        }
    }

    @Test
    void ungatedJavaStartupStillCapturesAndQuarantinesM3AuthorityPreflight() {
        String tickGateProperty = "rsfabric.m3.tickGate";
        String startupAuthorityProperty = "rsfabric.m3.startupAuthority";
        String previousTickGateValue = System.getProperty(tickGateProperty);
        String previousStartupAuthorityValue = System.getProperty(startupAuthorityProperty);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String server = "net.minecraft.server.MinecraftServer";
        String startupMixin = "dev.rsfabric.frontend.mixin.MinecraftServerStartupAuthorityMixin";
        String quarantineMixin = "dev.rsfabric.frontend.mixin.MinecraftServerQuarantinedShutdownMixin";
        String tickGateMixin = "dev.rsfabric.frontend.mixin.MinecraftServerTickGateMixin";
        String chunkSaveGuardMixin =
                "dev.rsfabric.frontend.mixin.ThreadedAnvilChunkStorageSaveGuardMixin";
        String entityChunkSaveFenceMixin =
                "dev.rsfabric.frontend.mixin.EntityChunkDataAccessSaveFenceMixin";
        String entityManagerSaveFenceMixin =
                "dev.rsfabric.frontend.mixin.ServerEntityManagerSaveFenceMixin";
        String worldTickGateMixin = "dev.rsfabric.frontend.mixin.ServerWorldTickGateMixin";

        try {
            System.clearProperty(tickGateProperty);
            System.clearProperty(startupAuthorityProperty);
            assertFalse(plugin.shouldApplyMixin(server, startupMixin));
            assertFalse(plugin.shouldApplyMixin(server, quarantineMixin));

            System.setProperty(startupAuthorityProperty, "true");
            assertTrue(plugin.shouldApplyMixin(server, startupMixin));
            assertTrue(plugin.shouldApplyMixin(server, quarantineMixin));
            assertFalse(plugin.shouldApplyMixin(server, tickGateMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ThreadedAnvilChunkStorage", chunkSaveGuardMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.world.storage.EntityChunkDataAccess", entityChunkSaveFenceMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ServerEntityManager", entityManagerSaveFenceMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.server.world.ServerWorld", worldTickGateMixin));
        } finally {
            if (previousTickGateValue == null) {
                System.clearProperty(tickGateProperty);
            } else {
                System.setProperty(tickGateProperty, previousTickGateValue);
            }
            if (previousStartupAuthorityValue == null) {
                System.clearProperty(startupAuthorityProperty);
            } else {
                System.setProperty(startupAuthorityProperty, previousStartupAuthorityValue);
            }
            plugin.onLoad("dev.rsfabric.frontend.mixin");
        }
    }

    @Test
    void m3PlayerActionProbeIsAbsentUnlessItsActionOrPlacementPropertyIsEnabled() {
        String property = "rsfabric.m3.playerInteractionProbe";
        String placementProperty = "rsfabric.m3.playerPlacementProbe";
        String previousValue = System.getProperty(property);
        String previousPlacementValue = System.getProperty(placementProperty);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String target = "net.minecraft.server.network.ServerPlayNetworkHandler";
        String probeMixin = "dev.rsfabric.frontend.mixin.M3PlayerActionProbeMixin";

        try {
            System.clearProperty(property);
            System.clearProperty(placementProperty);
            assertFalse(plugin.shouldApplyMixin(target, probeMixin));

            System.setProperty(placementProperty, "true");
            assertTrue(plugin.shouldApplyMixin(target, probeMixin));
            System.clearProperty(placementProperty);
            System.setProperty(property, "true");
            assertTrue(plugin.shouldApplyMixin(target, probeMixin));
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
            if (previousPlacementValue == null) {
                System.clearProperty(placementProperty);
            } else {
                System.setProperty(placementProperty, previousPlacementValue);
            }
        }
    }

    @Test
    void m3PlayerActionWorldWriteGuardIsAbsentOutsideM3WriteAuthorityModes() {
        String durableProperty = "rsfabric.m3.playerActionDurableCommit";
        String tickGateProperty = "rsfabric.m3.tickGate";
        String previousDurableValue = System.getProperty(durableProperty);
        String previousTickGateValue = System.getProperty(tickGateProperty);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String target = "net.minecraft.world.World";
        String guardMixin = "dev.rsfabric.frontend.mixin.M3PlayerActionWorldWriteIntentMixin";
        String callbackInterestMixin =
                "dev.rsfabric.frontend.mixin.M3PlayerBreakCallbackInterestMixin";
        String callbackScopeMixin = "dev.rsfabric.frontend.mixin.M3PlayerBlockBreakScopeMixin";

        try {
            System.clearProperty(durableProperty);
            System.clearProperty(tickGateProperty);
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertFalse(plugin.shouldApplyMixin(target, guardMixin));
            assertFalse(plugin.shouldApplyMixin(target, callbackInterestMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.server.network.ServerPlayerInteractionManager", callbackScopeMixin));
            assertFalse(FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());

            System.setProperty(durableProperty, "true");
            assertFalse(plugin.shouldApplyMixin(target, guardMixin));
            assertFalse(plugin.shouldApplyMixin(target, callbackInterestMixin));
            assertFalse(plugin.shouldApplyMixin(
                    "net.minecraft.server.network.ServerPlayerInteractionManager", callbackScopeMixin));
            assertFalse(FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());
        } finally {
            if (previousDurableValue == null) {
                System.clearProperty(durableProperty);
            } else {
                System.setProperty(durableProperty, previousDurableValue);
            }
            if (previousTickGateValue == null) {
                System.clearProperty(tickGateProperty);
            } else {
                System.setProperty(tickGateProperty, previousTickGateValue);
            }
            plugin.onLoad("dev.rsfabric.frontend.mixin");
        }
    }

    @Test
    void m3WorldChunkBlockWriteGuardFollowsTheWorldWriteGuard() {
        String durableProperty = "rsfabric.m3.playerActionDurableCommit";
        String tickGateProperty = "rsfabric.m3.tickGate";
        String previousDurableValue = System.getProperty(durableProperty);
        String previousTickGateValue = System.getProperty(tickGateProperty);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String target = "net.minecraft.world.chunk.WorldChunk";
        String chunkGuardMixin = "dev.rsfabric.frontend.mixin.M3WorldChunkBlockWriteGuardMixin";

        try {
            System.clearProperty(durableProperty);
            System.clearProperty(tickGateProperty);
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertFalse(plugin.shouldApplyMixin(target, chunkGuardMixin));

            System.setProperty(durableProperty, "true");
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertTrue(plugin.shouldApplyMixin(target, chunkGuardMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.world.ChunkRegion",
                    "dev.rsfabric.frontend.mixin.M3ChunkRegionBlockWriteGuardMixin"));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.MinecraftServer",
                    "dev.rsfabric.frontend.mixin.M3SpawnPreparationRegistrationMixin"));

            System.clearProperty(durableProperty);
            System.setProperty(tickGateProperty, "true");
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertTrue(plugin.shouldApplyMixin(target, chunkGuardMixin));
        } finally {
            if (previousDurableValue == null) {
                System.clearProperty(durableProperty);
            } else {
                System.setProperty(durableProperty, previousDurableValue);
            }
            if (previousTickGateValue == null) {
                System.clearProperty(tickGateProperty);
            } else {
                System.setProperty(tickGateProperty, previousTickGateValue);
            }
            plugin.onLoad("dev.rsfabric.frontend.mixin");
        }
    }

    @Test
    void m3WorldTickGateAlsoInstallsTheFailClosedPlayerActionWriteGuard() {
        String durableProperty = "rsfabric.m3.playerActionDurableCommit";
        String tickGateProperty = "rsfabric.m3.tickGate";
        String previousDurableValue = System.getProperty(durableProperty);
        String previousTickGateValue = System.getProperty(tickGateProperty);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String target = "net.minecraft.world.World";
        String guardMixin = "dev.rsfabric.frontend.mixin.M3PlayerActionWorldWriteIntentMixin";
        String callbackInterestMixin =
                "dev.rsfabric.frontend.mixin.M3PlayerBreakCallbackInterestMixin";
        String callbackScopeMixin = "dev.rsfabric.frontend.mixin.M3PlayerBlockBreakScopeMixin";

        try {
            System.clearProperty(durableProperty);
            System.setProperty(tickGateProperty, "true");
            plugin.onLoad("dev.rsfabric.frontend.mixin");

            assertTrue(plugin.shouldApplyMixin(target, guardMixin));
            assertTrue(plugin.shouldApplyMixin(target, callbackInterestMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.network.ServerPlayerInteractionManager", callbackScopeMixin));
            assertTrue(FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());
        } finally {
            if (previousDurableValue == null) {
                System.clearProperty(durableProperty);
            } else {
                System.setProperty(durableProperty, previousDurableValue);
            }
            if (previousTickGateValue == null) {
                System.clearProperty(tickGateProperty);
            } else {
                System.setProperty(tickGateProperty, previousTickGateValue);
            }
            plugin.onLoad("dev.rsfabric.frontend.mixin");
        }
    }

    @Test
    void m3DurablePlayerActionWorldWriteGuardRemainsInstalledAfterPropertyIsCleared() {
        String property = "rsfabric.m3.playerActionDurableCommit";
        String previousValue = System.getProperty(property);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String target = "net.minecraft.world.World";
        String guardMixin = "dev.rsfabric.frontend.mixin.M3PlayerActionWorldWriteIntentMixin";
        String callbackInterestMixin =
                "dev.rsfabric.frontend.mixin.M3PlayerBreakCallbackInterestMixin";
        String callbackScopeMixin = "dev.rsfabric.frontend.mixin.M3PlayerBlockBreakScopeMixin";

        try {
            System.setProperty(property, "true");
            plugin.onLoad("dev.rsfabric.frontend.mixin");
            assertTrue(plugin.shouldApplyMixin(target, guardMixin));
            assertTrue(plugin.shouldApplyMixin(target, callbackInterestMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.network.ServerPlayerInteractionManager", callbackScopeMixin));
            assertTrue(FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());

            System.clearProperty(property);
            assertTrue(plugin.shouldApplyMixin(target, guardMixin));
            assertTrue(plugin.shouldApplyMixin(target, callbackInterestMixin));
            assertTrue(plugin.shouldApplyMixin(
                    "net.minecraft.server.network.ServerPlayerInteractionManager", callbackScopeMixin));
            assertTrue(FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled());
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
            plugin.onLoad("dev.rsfabric.frontend.mixin");
        }
    }

    @Test
    void m3RegionWriteFaultProbeIsAbsentOutsideItsDedicatedIntegrationMode() {
        String property = "rsfabric.m3.regionWriteFaultProbe";
        String previousValue = System.getProperty(property);
        FrontendMixinConfigPlugin plugin = new FrontendMixinConfigPlugin();
        String target = "net.minecraft.world.storage.RegionFile";
        String failureMixin = "dev.rsfabric.frontend.mixin.M3RegionFileWriteFailureMixin";

        try {
            System.clearProperty(property);
            assertFalse(plugin.shouldApplyMixin(target, failureMixin));

            System.setProperty(property, "true");
            assertTrue(plugin.shouldApplyMixin(target, failureMixin));
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
        }
    }
}
