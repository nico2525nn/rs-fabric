package dev.rsfabric.frontend.mixin;

import java.util.List;
import java.util.Set;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Applies each lifecycle and world-write hook only for its owning runtime mode. */
public final class FrontendMixinConfigPlugin implements IMixinConfigPlugin {
    private static final String PHASE10_PROPERTY = "rsfabric.phase10.contamination";
    private static final String PHASE10_MIXIN = "WorldChunkContaminationMixin";
    private static final String M3_TICK_GATE_PROPERTY = "rsfabric.m3.tickGate";
    private static final String M3_STARTUP_AUTHORITY_PROPERTY = "rsfabric.m3.startupAuthority";
    private static final String M3_TICK_GATE_MIXIN = "MinecraftServerTickGateMixin";
    private static final String M3_KEEP_ALIVE_ACCESSOR_MIXIN = "M3ServerPlayNetworkHandlerKeepAliveAccessor";
    private static final String M3_STARTUP_AUTHORITY_MIXIN = "MinecraftServerStartupAuthorityMixin";
    private static final String M3_QUARANTINED_SHUTDOWN_MIXIN = "MinecraftServerQuarantinedShutdownMixin";
    private static final String M3_PLAYER_SAVE_GUARD_MIXIN = "PlayerManagerSaveGuardMixin";
    private static final String M3_WORLD_TICK_GATE_MIXIN = "ServerWorldTickGateMixin";
    private static final String M3_CHUNK_SAVE_GUARD_MIXIN = "ThreadedAnvilChunkStorageSaveGuardMixin";
    private static final String M3_ENTITY_CHUNK_SAVE_FENCE_MIXIN = "EntityChunkDataAccessSaveFenceMixin";
    private static final String M3_ENTITY_MANAGER_SAVE_FENCE_MIXIN = "ServerEntityManagerSaveFenceMixin";
    private static final String M3_WORLD_DOMAIN_TRACE_MIXIN = "ServerWorldTickDomainTraceMixin";
    private static final String M3_WORLD_TIME_AUTHORITY_MIXIN = "ServerWorldTimeAuthorityMixin";
    private static final String M3_WORLD_TIME_WRITE_GUARD_MIXIN = "M3WorldTimeWriteGuardMixin";
    private static final String M3_SERVER_PROPERTIES_SNAPSHOT_MIXIN = "M3ServerPropertiesSnapshotMixin";
    private static final String M3_SCHEDULED_EVENT_CALLBACK_SCOPE_MIXIN =
            "M3ScheduledEventCallbackScopeMixin";
    private static final String M3_WORLD_PROPERTIES_ACCESSOR_MIXIN = "M3ServerWorldPropertiesAccessor";
    private static final String M3_SERVER_WORLD_DISPATCH_TRACE_MIXIN = "MinecraftServerWorldDispatchTraceMixin";
    private static final String M3_PLAYER_ACTION_PROPERTY = "rsfabric.m3.playerInteractionProbe";
    private static final String M3_PLAYER_PLACEMENT_PROPERTY = "rsfabric.m3.playerPlacementProbe";
    private static final String M3_PLAYER_ACTION_MIXIN = "M3PlayerActionProbeMixin";
    private static final String M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY = "rsfabric.m3.playerActionDurableCommit";
    private static final String M3_PLAYER_ACTION_REPEAT_PROPERTY = "rsfabric.m3.playerActionRepeat";
    private static final String M3_PLAYER_FABRIC_MOD_MUTATION_PROPERTY =
            "rsfabric.m3.playerFabricModMutationProbe";
    private static final String M3_PLAYER_ACTION_WORLD_WRITE_MIXIN = "M3PlayerActionWorldWriteIntentMixin";
    private static final String M3_PLAYER_BREAK_CALLBACK_INTEREST_MIXIN =
            "M3PlayerBreakCallbackInterestMixin";
    private static final String M3_PLAYER_BLOCK_BREAK_SCOPE_MIXIN = "M3PlayerBlockBreakScopeMixin";
    private static final String M3_REGION_WRITE_FAULT_PROPERTY = "rsfabric.m3.regionWriteFaultProbe";
    private static final String M3_REGION_WRITE_FAULT_MIXIN = "M3RegionFileWriteFailureMixin";
    private static final String M3_SHUTDOWN_REGION_WRITE_DELAY_PROPERTY =
            "rsfabric.m3.shutdownRegionWriteDelayProbe";
    private static final String M3_SHUTDOWN_REGION_WRITE_DELAY_MIXIN =
            "M3ShutdownRegionWriteDelayProbeMixin";
    private static volatile boolean m3PlayerActionWorldWriteGuardInstalled;
    private static volatile boolean m3RepeatAirProfileLatched;
    private static volatile boolean m3RepeatAirCallbackRegistrationRefused;
    private static volatile boolean m3RepeatAirStartupWindowOpen;
    private static volatile boolean m3RepeatAirStartupWindowSealed;
    private static int m3RepeatAirCanceledRegistrations;

    @Override
    public void onLoad(String mixinPackage) {
        m3PlayerActionWorldWriteGuardInstalled = Boolean.getBoolean(M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                || Boolean.getBoolean(M3_TICK_GATE_PROPERTY);
        boolean repeatAir = Boolean.getBoolean(M3_PLAYER_ACTION_REPEAT_PROPERTY)
                && !Boolean.getBoolean(M3_PLAYER_FABRIC_MOD_MUTATION_PROPERTY);
        m3RepeatAirProfileLatched = repeatAir;
        m3RepeatAirCallbackRegistrationRefused = false;
        m3RepeatAirStartupWindowOpen = repeatAir;
        m3RepeatAirStartupWindowSealed = false;
        m3RepeatAirCanceledRegistrations = 0;
    }

    /**
     * Seals the startup window after Fabric Loader has completed every main entrypoint and
     * Minecraft is about to start (SERVER_STARTING, before player manager/world/network use).
     */
    public static synchronized void sealRepeatAirStartupWindow() {
        m3RepeatAirStartupWindowOpen = false;
        m3RepeatAirStartupWindowSealed = true;
        if (m3RepeatAirProfileLatched && m3RepeatAirCanceledRegistrations != 1) {
            m3RepeatAirCallbackRegistrationRefused = true;
        }
        System.out.printf(
                "RS_FABRIC_M3_REPEAT_PLAYER_BREAK_CANCELED_REGISTRATION_SEALED "
                        + "scope=repeat-air-server-starting canceled_registrations=%d "
                        + "admission=%s%n",
                m3RepeatAirCanceledRegistrations,
                !m3RepeatAirCallbackRegistrationRefused && m3RepeatAirStartupWindowSealed
                                && m3RepeatAirCanceledRegistrations == 1
                        ? "ready"
                        : "refused");
    }

    /** Primitive startup latch; this class must not reference game or bridge types from onLoad. */
    public static boolean m3RepeatAirProfileLatched() {
        return m3RepeatAirProfileLatched;
    }

    public static boolean m3RepeatAirCallbackRegistrationRefused() {
        return m3RepeatAirCallbackRegistrationRefused;
    }

    public static boolean m3RepeatAirStartupWindowSealed() {
        return m3RepeatAirStartupWindowSealed;
    }

    public static int m3RepeatAirCanceledRegistrations() {
        return m3RepeatAirCanceledRegistrations;
    }

    public static void markRepeatAirCallbackRegistrationRefused() {
        m3RepeatAirCallbackRegistrationRefused = true;
    }

    /**
     * The pinned Fabric API startup registers exactly one CANCELED listener that only sends
     * corrective block updates. Permit that first registration; any additional CANCELED
     * registration invalidates future repeat admission rather than crashing boot.
     */
    public static synchronized boolean claimRepeatAirCanceledRegistration() {
        if (!m3RepeatAirProfileLatched) {
            return true;
        }
        if (m3RepeatAirStartupWindowOpen && m3RepeatAirCanceledRegistrations == 0) {
            m3RepeatAirCanceledRegistrations = 1;
            return true;
        }
        m3RepeatAirCallbackRegistrationRefused = true;
        return false;
    }

    /** Reports the startup-latched physical write guard state to the M3 bridge. */
    public static boolean m3PlayerActionWorldWriteGuardInstalled() {
        return m3PlayerActionWorldWriteGuardInstalled;
    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith(M3_STARTUP_AUTHORITY_MIXIN)) {
            return Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_QUARANTINED_SHUTDOWN_MIXIN)) {
            return Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                    || Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_SERVER_PROPERTIES_SNAPSHOT_MIXIN)) {
            return M3ServerPropertiesBridge.isInstalledM3PlayerSessionRuntime();
        }
        if (mixinClassName.endsWith(M3_CHUNK_SAVE_GUARD_MIXIN)
                || mixinClassName.endsWith(M3_ENTITY_CHUNK_SAVE_FENCE_MIXIN)) {
            return Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                    || Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY);
        }
        if (mixinClassName.endsWith(PHASE10_MIXIN)) {
            return Boolean.getBoolean(PHASE10_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_KEEP_ALIVE_ACCESSOR_MIXIN)) {
            return Boolean.getBoolean(M3_TICK_GATE_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_TICK_GATE_MIXIN)
                || mixinClassName.endsWith(M3_PLAYER_SAVE_GUARD_MIXIN)
                || mixinClassName.endsWith(M3_WORLD_TICK_GATE_MIXIN)
                || mixinClassName.endsWith(M3_ENTITY_MANAGER_SAVE_FENCE_MIXIN)
                || mixinClassName.endsWith(M3_WORLD_DOMAIN_TRACE_MIXIN)
                || mixinClassName.endsWith(M3_WORLD_TIME_AUTHORITY_MIXIN)
                || mixinClassName.endsWith(M3_WORLD_TIME_WRITE_GUARD_MIXIN)
                || mixinClassName.endsWith(M3_SCHEDULED_EVENT_CALLBACK_SCOPE_MIXIN)
                || mixinClassName.endsWith(M3_WORLD_PROPERTIES_ACCESSOR_MIXIN)
                || mixinClassName.endsWith(M3_SERVER_WORLD_DISPATCH_TRACE_MIXIN)) {
            return Boolean.getBoolean(M3_TICK_GATE_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_PLAYER_ACTION_MIXIN)) {
            return Boolean.getBoolean(M3_PLAYER_ACTION_PROPERTY)
                    || Boolean.getBoolean(M3_PLAYER_PLACEMENT_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_PLAYER_ACTION_WORLD_WRITE_MIXIN)) {
            return m3PlayerActionWorldWriteGuardInstalled;
        }
        if (mixinClassName.endsWith(M3_PLAYER_BREAK_CALLBACK_INTEREST_MIXIN)) {
            return m3PlayerActionWorldWriteGuardInstalled;
        }
        if (mixinClassName.endsWith(M3_PLAYER_BLOCK_BREAK_SCOPE_MIXIN)) {
            return m3PlayerActionWorldWriteGuardInstalled;
        }
        if (mixinClassName.endsWith(M3_REGION_WRITE_FAULT_MIXIN)) {
            return Boolean.getBoolean(M3_REGION_WRITE_FAULT_PROPERTY);
        }
        if (mixinClassName.endsWith(M3_SHUTDOWN_REGION_WRITE_DELAY_MIXIN)) {
            return Boolean.getBoolean(M3_SHUTDOWN_REGION_WRITE_DELAY_PROPERTY);
        }
        return true;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(
            String targetClassName,
            ClassNode targetClass,
            String mixinClassName,
            IMixinInfo mixinInfo) {}

    @Override
    public void postApply(
            String targetClassName,
            ClassNode targetClass,
            String mixinClassName,
            IMixinInfo mixinInfo) {}
}
