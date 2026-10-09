package dev.rsfabric.phase5;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import dev.rsfabric.frontend.access.Phase5BlockEntityAccess;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.server.MinecraftServer;

/** Live registered BlockEntity ownership probe for Phase 5. */
public final class Phase5OwnershipProbeMod implements ModInitializer {
    private static final String MOD_ID = "rsfabric";
    private static final String TYPE_PATH = "ownership_probe";
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String EMBEDDED_HOST_PROPERTY = "rsfabric.phase4.embeddedHost";
    private static final String PROBE_PROPERTY = "rsfabric.phase5.probe";
    private static final String PHASE6_PROBE_PROPERTY = "rsfabric.phase6.probe";
    private static final String PHASE7_PROBE_PROPERTY = "rsfabric.phase7.probe";
    private static final BlockPos PROBE_POS = new BlockPos(0, 100, 0);
    private static final int REQUIRED_LIVE_TICKS = 40;
    private static final long FIRST_RUST_OBJECT_ID = 1;
    private static final long SECOND_RUST_OBJECT_ID = 2;
    private static final BlockPos SECOND_PROBE_POS = new BlockPos(1, 100, 0);
    private static final BlockPos THIRD_PROBE_POS = new BlockPos(16, 100, 0);
    private static final BlockPos FURNACE_CONTROL_POS = new BlockPos(32, 100, 0);
    private static final Map<Long, net.minecraft.block.BlockState> PHASE6_PREVIOUS_BLOCK_STATES =
            new HashMap<>();
    private static final Map<Long, BlockEntity> PHASE6_CREATED_INSTANCES = new HashMap<>();

    static Block PROBE_BLOCK;
    static BlockEntityType<Phase5ProbeBlockEntity> PROBE_BLOCK_ENTITY_TYPE;

    private static BlockEntity retainedJavaReference;
    private static long observations;
    private static boolean ownershipReported;
    private static final AtomicLong REGISTERED_FACTORY_INVOCATIONS = new AtomicLong();
    private static long phase6Handle;
    private static BlockEntity phase6FirstReference;
    private static long phase6Observations;
    private static boolean phase6Complete;
    private static boolean phase6OffThreadVerified;
    private static boolean phase6FailurePathsVerified;
    private static boolean phase6IdentityMismatchInjected;
    private static boolean phase6FactoryFailureInjected;
    private static boolean phase6RuntimeClassMismatchInjected;
    private static net.minecraft.block.BlockState phase6InitialSecondBlockState;
    private static int phase7Stage;
    private static long phase7FirstHandle;
    private static long phase7SecondHandle;
    private static long phase7ThirdHandle;
    private static net.minecraft.block.BlockState phase7PreviousFurnaceState;

    private static final class Phase6WrongRuntimeClassProbeBlockEntity extends Phase5ProbeBlockEntity {
        private Phase6WrongRuntimeClassProbeBlockEntity(BlockPos pos, net.minecraft.block.BlockState state) {
            super(pos, state);
        }
    }

    @Override
    public void onInitialize() {
        if (!Boolean.getBoolean(EMBEDDED_HOST_PROPERTY)
                || !Boolean.getBoolean(PROBE_PROPERTY)) {
            System.out.println("RS_FABRIC_PHASE5_PROBE_DISABLED reason=not-requested");
            return;
        }

        PROBE_BLOCK = Registry.register(
                Registries.BLOCK,
                new Identifier(MOD_ID, TYPE_PATH),
                new Phase5ProbeBlock(AbstractBlock.Settings.copy(Blocks.STONE)));
        PROBE_BLOCK_ENTITY_TYPE = Registry.register(
                Registries.BLOCK_ENTITY_TYPE,
                new Identifier(MOD_ID, TYPE_PATH),
                BlockEntityType.Builder.create((pos, state) -> {
                    REGISTERED_FACTORY_INVOCATIONS.incrementAndGet();
                    if (Boolean.getBoolean(PHASE6_PROBE_PROPERTY)
                            && pos.equals(SECOND_PROBE_POS)
                            && !phase6FactoryFailureInjected) {
                        phase6FactoryFailureInjected = true;
                        throw new IllegalStateException("Phase 6 registered factory rollback probe");
                    }
                    if (Boolean.getBoolean(PHASE6_PROBE_PROPERTY)
                            && pos.equals(SECOND_PROBE_POS)
                            && phase6IdentityMismatchInjected
                            && !phase6RuntimeClassMismatchInjected) {
                        phase6RuntimeClassMismatchInjected = true;
                        return new Phase6WrongRuntimeClassProbeBlockEntity(pos, state);
                    }
                    return new Phase5ProbeBlockEntity(pos, state);
                }, PROBE_BLOCK).build(null));

        String registryKey = Registries.BLOCK_ENTITY_TYPE.getKey().getValue().toString();
        String typeId = Registries.BLOCK_ENTITY_TYPE.getId(PROBE_BLOCK_ENTITY_TYPE).toString();
        if (!"minecraft:block_entity_type".equals(registryKey)
                || !(MOD_ID + ":" + TYPE_PATH).equals(typeId)) {
            throw new IllegalStateException(
                    "registered BlockEntityType key changed: " + registryKey + " / " + typeId);
        }
        invokeBridge(
                "onJavaOwnedTypeRegistered",
                new Class<?>[] {Object.class, Object.class, Class.class},
                Registries.BLOCK_ENTITY_TYPE,
                PROBE_BLOCK_ENTITY_TYPE,
                Phase5ProbeBlockEntity.class);

        requireOwnership(registryKey, typeId, 1, "registered custom BlockEntityType");
        requireOwnership(registryKey, "minecraft:furnace", 0, "vanilla furnace control");
        requireOwnership(registryKey, "minecraft:chest", 0, "unregistered chest control");
        System.out.printf(
                "RS_FABRIC_PHASE5_TYPE_REGISTERED registry=%s type=%s class=%s%n",
                registryKey, typeId, Phase5ProbeBlockEntity.class.getName());

        if (Boolean.getBoolean(PHASE7_PROBE_PROPERTY)) {
            installJavaObjectMaterializer();
            ServerTickEvents.END_SERVER_TICK.register(Phase5OwnershipProbeMod::observePhase7Contamination);
            ServerLifecycleEvents.SERVER_STOPPED.register(Phase5OwnershipProbeMod::clearMaterializationTracking);
            System.out.println("RS_FABRIC_PHASE7_CONTAMINATION_PROBE_REGISTERED");
        } else if (Boolean.getBoolean(PHASE6_PROBE_PROPERTY)) {
            installJavaObjectMaterializer();
            ServerTickEvents.END_SERVER_TICK.register(Phase5OwnershipProbeMod::observePhase6Handle);
            ServerLifecycleEvents.SERVER_STOPPED.register(Phase5OwnershipProbeMod::clearMaterializationTracking);
            System.out.println("RS_FABRIC_PHASE6_MATERIALIZER_REGISTERED");
        } else {
            ServerLifecycleEvents.SERVER_STARTED.register(Phase5OwnershipProbeMod::placeProbeBlock);
        }
    }

    private static void placeProbeBlock(MinecraftServer server) {
        World world = server.getOverworld();
        BlockEntity created = placeRegisteredBlock(world, PROBE_POS);
        if (REGISTERED_FACTORY_INVOCATIONS.get() != 1) {
            throw new IllegalStateException(
                    "the registered BlockEntityType factory ran "
                            + REGISTERED_FACTORY_INVOCATIONS.get() + " times, expected once");
        }
        System.out.printf(
                "RS_FABRIC_PHASE5_BLOCK_PLACED dimension=%s pos=%s class=%s%n",
                world.getRegistryKey().getValue(), PROBE_POS, created.getClass().getName());
        ServerTickEvents.END_SERVER_TICK.register(Phase5OwnershipProbeMod::observeLiveInstance);
    }

    private static Object materializeForRust(long rustObjectId, Object serverValue) {
        if (!(serverValue instanceof MinecraftServer server) || !server.isOnThread()) {
            throw new IllegalStateException(
                    "Phase 6 materialization must run on the Minecraft server thread");
        }
        World world = server.getOverworld();
        BlockPos pos = phase6Position(rustObjectId);
        net.minecraft.block.BlockState previousState = world.getBlockState(pos);
        if (rustObjectId == SECOND_RUST_OBJECT_ID && phase6InitialSecondBlockState == null) {
            phase6InitialSecondBlockState = previousState;
        }
        BlockEntity created = placeRegisteredBlock(world, pos);
        PHASE6_PREVIOUS_BLOCK_STATES.put(rustObjectId, previousState);
        PHASE6_CREATED_INSTANCES.put(rustObjectId, created);
        if (Boolean.getBoolean(PHASE6_PROBE_PROPERTY)
                && rustObjectId == SECOND_RUST_OBJECT_ID
                && !phase6IdentityMismatchInjected) {
            phase6IdentityMismatchInjected = true;
            return new Phase5ProbeBlockEntity(created.getPos(), world.getBlockState(pos));
        }
        return created;
    }

    private static Object materializationRecord(long rustObjectId, Object serverValue, Object instance) {
        if (!(serverValue instanceof MinecraftServer server) || !server.isOnThread()) {
            throw new IllegalStateException("BlockEntity metadata must be captured on the Minecraft server thread");
        }
        World world = server.getOverworld();
        BlockPos pos = phase6Position(rustObjectId);
        BlockEntity actual = world.getBlockEntity(pos);
        if (actual == null || actual != instance || actual.getType() != PROBE_BLOCK_ENTITY_TYPE) {
            throw new IllegalStateException(
                    "materialized BlockEntity metadata does not reference the exact registered world object");
        }
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> recordType = systemLoader.loadClass(BRIDGE_CLASS + "$JavaObjectMaterialization");
            return recordType.getConstructor(
                            Object.class, String.class, String.class, String.class, int.class, int.class)
                    .newInstance(
                            instance,
                            Registries.BLOCK_ENTITY_TYPE.getKey().getValue().toString(),
                            Registries.BLOCK_ENTITY_TYPE.getId(actual.getType()).toString(),
                            world.getRegistryKey().getValue().toString(),
                            actual.getPos().getX(),
                            actual.getPos().getZ());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not create the system-loader Java materialization record", error);
        }
    }

    private static BlockEntity placeRegisteredBlock(World world, BlockPos pos) {
        if (!world.isInBuildLimit(pos)) {
            throw new IllegalStateException("Phase 6 probe position is outside the build limit");
        }
        world.getChunk(pos);
        net.minecraft.block.BlockState previousState = world.getBlockState(pos);
        if (world.getBlockEntity(pos) != null || previousState.getBlock() == PROBE_BLOCK) {
            throw new IllegalStateException("Rust requested materialization into an occupied position");
        }
        try {
            if (!world.setBlockState(pos, PROBE_BLOCK.getDefaultState(), Block.NOTIFY_ALL)) {
                throw new IllegalStateException("could not place the registered probe block");
            }
            BlockEntity created = world.getBlockEntity(pos);
            verifyRegisteredFactoryInstance(created, world, pos);
            return created;
        } catch (RuntimeException | Error failure) {
            if (world.getBlockState(pos).getBlock() == PROBE_BLOCK) {
                boolean restored = world.setBlockState(pos, previousState, Block.NOTIFY_ALL);
                if (!restored || world.getBlockEntity(pos) != null) {
                    failure.addSuppressed(new IllegalStateException(
                            "failed to restore the world position after BlockEntity factory validation failed"));
                }
            }
            throw failure;
        }
    }

    private static void rollbackForRust(long rustObjectId, Object serverValue, Object ignoredMaterializerValue) {
        if (!(serverValue instanceof MinecraftServer server) || !server.isOnThread()) {
            throw new IllegalStateException("Phase 6 rollback must run on the server thread for a BlockEntity");
        }
        BlockPos pos = phase6Position(rustObjectId);
        World world = server.getOverworld();
        net.minecraft.block.BlockState previousState = PHASE6_PREVIOUS_BLOCK_STATES.get(rustObjectId);
        // Use the exact object installed in the world; the materializer's returned value may be invalid.
        BlockEntity created = PHASE6_CREATED_INSTANCES.get(rustObjectId);
        if (created == null
                || world.getBlockEntity(pos) != created
                || created.getType() != PROBE_BLOCK_ENTITY_TYPE
                || world.getBlockState(pos).getBlock() != PROBE_BLOCK) {
            throw new IllegalStateException("Phase 6 rollback target no longer matches the created object");
        }
        if (previousState == null
                || !world.setBlockState(pos, previousState, Block.NOTIFY_ALL)
                || world.getBlockEntity(pos) != null) {
            throw new IllegalStateException("could not remove a Java object after Rust materialization failed");
        }
        PHASE6_PREVIOUS_BLOCK_STATES.remove(rustObjectId);
        PHASE6_CREATED_INSTANCES.remove(rustObjectId);
    }

    private static void clearMaterializationTracking(MinecraftServer server) {
        PHASE6_PREVIOUS_BLOCK_STATES.clear();
        PHASE6_CREATED_INSTANCES.clear();
        phase6FirstReference = null;
        phase6Handle = 0;
        phase7FirstHandle = 0;
        phase7SecondHandle = 0;
        phase7ThirdHandle = 0;
    }

    private static BlockPos phase6Position(long rustObjectId) {
        if (rustObjectId == FIRST_RUST_OBJECT_ID) {
            return PROBE_POS;
        }
        if (rustObjectId == SECOND_RUST_OBJECT_ID) {
            return SECOND_PROBE_POS;
        }
        if (Boolean.getBoolean(PHASE7_PROBE_PROPERTY)
                && rustObjectId == 3) {
            return THIRD_PROBE_POS;
        }
        throw new IllegalArgumentException("Rust object id is outside the Phase 6 fixture range");
    }

    private static void observePhase7Contamination(MinecraftServer server) {
        if (phase7Stage >= 4) {
            return;
        }
        if (!server.isOnThread()) {
            throw new IllegalStateException("Phase 7 contamination probe left the Minecraft server thread");
        }
        World world = server.getOverworld();
        if (phase7Stage == 0) {
            installFurnaceControl(world);
            validatePhase7Checkpoint(0);
            phase7FirstHandle = requestJavaMaterialization(server, FIRST_RUST_OBJECT_ID);
            phase7SecondHandle = requestJavaMaterialization(server, SECOND_RUST_OBJECT_ID);
            verifyPhase7Object(world, FIRST_RUST_OBJECT_ID, phase7FirstHandle, PROBE_POS);
            verifyPhase7Object(world, SECOND_RUST_OBJECT_ID, phase7SecondHandle, SECOND_PROBE_POS);
            if (REGISTERED_FACTORY_INVOCATIONS.get() != 2) {
                throw new IllegalStateException("Phase 7 did not use the registered BlockEntity factory twice");
            }
            validatePhase7Checkpoint(1);
            phase7Stage = 1;
            return;
        }
        if (phase7Stage == 1) {
            removeAndReleasePhase7Object(world, FIRST_RUST_OBJECT_ID, phase7FirstHandle, PROBE_POS);
            validatePhase7Checkpoint(2);
            if (resolveJavaObject(phase7FirstHandle) != null) {
                throw new IllegalStateException("released Phase 7 handle resolved after removal");
            }
            phase7ThirdHandle = requestJavaMaterialization(server, 3);
            if (phase7ThirdHandle == phase7FirstHandle || REGISTERED_FACTORY_INVOCATIONS.get() != 3) {
                throw new IllegalStateException("Phase 7 slot reuse did not create a new generated handle");
            }
            requireServerThreadRejected(
                    () -> releaseJavaObject(3, phase7FirstHandle), "stale handle release after slot reuse");
            if (resolveJavaObject(phase7FirstHandle) != null) {
                throw new IllegalStateException("stale Phase 7 handle resolved to a reused slot");
            }
            verifyPhase7Object(world, 3, phase7ThirdHandle, THIRD_PROBE_POS);
            validatePhase7Checkpoint(3);
            phase7Stage = 2;
            return;
        }
        if (phase7Stage == 2) {
            removeAndReleasePhase7Object(world, SECOND_RUST_OBJECT_ID, phase7SecondHandle, SECOND_PROBE_POS);
            validatePhase7Checkpoint(4);
            phase7Stage = 3;
            return;
        }

        removeAndReleasePhase7Object(world, 3, phase7ThirdHandle, THIRD_PROBE_POS);
        validatePhase7Checkpoint(5);
        restoreFurnaceControl(world);
        System.out.printf(
                "RS_FABRIC_PHASE7_CONTAMINATION_OK objects=3 checkpoints=6 same_chunk_contributors=2 last_contributor_cleanup=true adjacent_chunk_independent=true furnace_unclassified=true stale_generation_rejected=true type_policy_retained=true factory_invocations=%d%n",
                REGISTERED_FACTORY_INVOCATIONS.get());
        phase7Stage = 4;
    }

    private static void installFurnaceControl(World world) {
        if (!world.isInBuildLimit(FURNACE_CONTROL_POS)) {
            throw new IllegalStateException("Phase 7 furnace control is outside a live server world");
        }
        world.getChunk(FURNACE_CONTROL_POS);
        phase7PreviousFurnaceState = world.getBlockState(FURNACE_CONTROL_POS);
        if (world.getBlockEntity(FURNACE_CONTROL_POS) != null
                || !world.setBlockState(FURNACE_CONTROL_POS, Blocks.FURNACE.getDefaultState(), Block.NOTIFY_ALL)) {
            throw new IllegalStateException("could not create the Phase 7 vanilla furnace control");
        }
        BlockEntity furnace = world.getBlockEntity(FURNACE_CONTROL_POS);
        if (furnace == null || !"minecraft:furnace".equals(Registries.BLOCK_ENTITY_TYPE.getId(furnace.getType()).toString())) {
            throw new IllegalStateException("Phase 7 furnace control did not create the vanilla furnace type");
        }
        requireOwnership(
                Registries.BLOCK_ENTITY_TYPE.getKey().getValue().toString(),
                "minecraft:furnace",
                0,
                "vanilla furnace control");
    }

    private static void restoreFurnaceControl(World world) {
        if (phase7PreviousFurnaceState == null
                || !world.setBlockState(FURNACE_CONTROL_POS, phase7PreviousFurnaceState, Block.NOTIFY_ALL)
                || world.getBlockEntity(FURNACE_CONTROL_POS) != null) {
            throw new IllegalStateException("could not restore the Phase 7 vanilla furnace control position");
        }
        phase7PreviousFurnaceState = null;
    }

    private static void verifyPhase7Object(World world, long rustObjectId, long handle, BlockPos pos) {
        Object resolved = resolveJavaObject(handle);
        BlockEntity worldObject = world.getBlockEntity(pos);
        if (!(resolved instanceof Phase5ProbeBlockEntity)
                || resolved != worldObject
                || worldObject.getPos().getX() != pos.getX()
                || worldObject.getPos().getZ() != pos.getZ()) {
            throw new IllegalStateException("Phase 7 stable handle did not resolve the exact registered world object");
        }
        verifyRegisteredFactoryInstance(worldObject, world, pos);
        if (rustObjectId <= 0) {
            throw new IllegalArgumentException("Phase 7 Rust object ID must be positive");
        }
    }

    private static void removeAndReleasePhase7Object(
            World world, long rustObjectId, long handle, BlockPos pos) {
        Object resolved = resolveJavaObject(handle);
        if (!(resolved instanceof BlockEntity instance)
                || world.getBlockEntity(pos) != instance
                || instance.getType() != PROBE_BLOCK_ENTITY_TYPE) {
            throw new IllegalStateException("Phase 7 removal target does not match its Java handle and world position");
        }
        net.minecraft.block.BlockState previous = PHASE6_PREVIOUS_BLOCK_STATES.get(rustObjectId);
        if (previous == null
                || !world.setBlockState(pos, previous, Block.NOTIFY_ALL)
                || world.getBlockEntity(pos) != null) {
            throw new IllegalStateException("Phase 7 world removal failed before contamination release");
        }
        PHASE6_PREVIOUS_BLOCK_STATES.remove(rustObjectId);
        PHASE6_CREATED_INSTANCES.remove(rustObjectId);
        releaseJavaObject(rustObjectId, handle);
    }

    private static void validatePhase7Checkpoint(int stage) {
        invokeBridge(
                "validatePhase7ContaminationCheckpoint",
                new Class<?>[] {int.class},
                stage);
    }

    private static void observePhase6Handle(MinecraftServer server) {
        if (phase6Complete) {
            return;
        }
        if (!server.isOnThread()) {
            throw new IllegalStateException("Phase 6 handle access left the Minecraft server thread");
        }
        if (phase6Handle == 0) {
            phase6Handle = requestJavaMaterialization(server, FIRST_RUST_OBJECT_ID);
            long duplicateRequest = requestJavaMaterialization(server, FIRST_RUST_OBJECT_ID);
            if (phase6Handle <= 0 || duplicateRequest != phase6Handle
                    || REGISTERED_FACTORY_INVOCATIONS.get() != 1) {
                throw new IllegalStateException(
                        "repeated access rematerialized the Rust object or changed its stable handle");
            }
        }
        if (!phase6OffThreadVerified) {
            verifyOffThreadOperationsRejected(server, phase6Handle);
            phase6OffThreadVerified = true;
        }
        if (!phase6FailurePathsVerified) {
            requireServerThreadRejected(
                    () -> requestJavaMaterialization(server, 99), "unknown Rust object request");
            phase6FailurePathsVerified = true;
        }

        World world = server.getOverworld();
        Object resolved = resolveJavaObject(phase6Handle);
        if (!(resolved instanceof BlockEntity current)) {
            throw new IllegalStateException("Rust handle did not resolve to the materialized BlockEntity");
        }
        verifyRegisteredFactoryInstance(current, world, PROBE_POS);
        if (world.getBlockEntity(PROBE_POS) != current) {
            throw new IllegalStateException("Rust handle resolved to a different world BlockEntity reference");
        }
        if (phase6FirstReference == null) {
            phase6FirstReference = current;
        } else if (phase6FirstReference != current) {
            throw new IllegalStateException("stable handle changed Java object identity during its lifecycle");
        }

        Phase5ProbeBlockEntity probe = (Phase5ProbeBlockEntity) current;
        long javaState = probe.advanceJavaOwnedMutableState();
        long mixinState = 0x6000L + phase6Observations;
        Phase5BlockEntityAccess mixinAccess = (Phase5BlockEntityAccess) current;
        mixinAccess.rsfabric$setPhase5OwnershipState(mixinState);
        if (mixinAccess.rsfabric$getPhase5OwnershipState() != mixinState
                || javaState != phase6Observations + 1) {
            throw new IllegalStateException("Rust handle changed Java or Mixin-owned mutable state");
        }

        phase6Observations++;
        if (phase6Observations == REQUIRED_LIVE_TICKS) {
            net.minecraft.block.BlockState previousState =
                    PHASE6_PREVIOUS_BLOCK_STATES.remove(FIRST_RUST_OBJECT_ID);
            if (previousState == null
                    || !world.setBlockState(PROBE_POS, previousState, Block.NOTIFY_ALL)
                    || world.getBlockEntity(PROBE_POS) != null) {
                throw new IllegalStateException("removing the Phase 6 Java object did not clear its BlockEntity");
            }
            PHASE6_CREATED_INSTANCES.remove(FIRST_RUST_OBJECT_ID);
            phase6FirstReference = null;
            requireServerThreadRejected(
                    () -> releaseJavaObject(SECOND_RUST_OBJECT_ID, phase6Handle), "wrong-owner release");
            releaseJavaObject(FIRST_RUST_OBJECT_ID, phase6Handle);
            long releasedHandle = phase6Handle;
            requireServerThreadRejected(
                    () -> releaseJavaObject(FIRST_RUST_OBJECT_ID, releasedHandle), "duplicate release");
            requireServerThreadRejected(
                    () -> requestJavaMaterialization(server, FIRST_RUST_OBJECT_ID),
                    "retired object rematerialization");
            requireServerThreadRejected(
                    () -> requestJavaMaterialization(server, SECOND_RUST_OBJECT_ID),
                    "registered factory failure");
            if (!phase6FactoryFailureInjected
                    || world.getBlockEntity(SECOND_PROBE_POS) != null
                    || !world.getBlockState(SECOND_PROBE_POS).equals(phase6InitialSecondBlockState)) {
                throw new IllegalStateException("registered factory failure left a partial world placement");
            }
            requireServerThreadRejected(
                    () -> requestJavaMaterialization(server, SECOND_RUST_OBJECT_ID),
                    "wrong instance identity materialization");
            if (PHASE6_CREATED_INSTANCES.containsKey(SECOND_RUST_OBJECT_ID)
                    || world.getBlockEntity(SECOND_PROBE_POS) != null
                    || !world.getBlockState(SECOND_PROBE_POS).equals(phase6InitialSecondBlockState)) {
                throw new IllegalStateException("failed instance identity validation left its world object behind");
            }
            requireServerThreadRejected(
                    () -> requestJavaMaterialization(server, SECOND_RUST_OBJECT_ID),
                    "wrong runtime class materialization");
            if (!phase6RuntimeClassMismatchInjected
                    || PHASE6_CREATED_INSTANCES.containsKey(SECOND_RUST_OBJECT_ID)
                    || world.getBlockEntity(SECOND_PROBE_POS) != null
                    || !world.getBlockState(SECOND_PROBE_POS).equals(phase6InitialSecondBlockState)) {
                throw new IllegalStateException("failed runtime class validation left its world object behind");
            }
            long secondHandle = requestJavaMaterialization(server, SECOND_RUST_OBJECT_ID);
            if (secondHandle <= 0 || secondHandle == releasedHandle
                    || REGISTERED_FACTORY_INVOCATIONS.get() != 5) {
                throw new IllegalStateException(
                        "reused handle slot did not advance its generation for the next Rust object");
            }
            if (resolveJavaObject(releasedHandle) != null) {
                throw new IllegalStateException("stale pre-reuse Java object handle resolved successfully");
            }
            Object second = resolveJavaObject(secondHandle);
            BlockEntity secondWorldReference = world.getBlockEntity(SECOND_PROBE_POS);
            if (second != secondWorldReference) {
                throw new IllegalStateException("reused slot did not resolve to the new world object");
            }
            verifyRegisteredFactoryInstance(secondWorldReference, world, SECOND_PROBE_POS);
            System.out.printf(
                    "RS_FABRIC_PHASE6_LAZY_HANDLE_OK rust_objects=2 materializations=2 duplicate_request_same_handle=true wrong_thread_operations_rejected=true unknown_object_rejected=true wrong_owner_release_rejected=true duplicate_release_rejected=true retired_object_rematerialization_rejected=true factory_throw_rollback=true wrong_instance_identity_rollback=true wrong_runtime_class_rollback=true observations=%d reference_same=true java_mutable_state=%d mixin_state=%d first_removed=true stale_old_handle=true new_generation=true active_until_server_stop=true factory_invocations=%d%n",
            phase6Observations,
                    javaState,
                    mixinAccess.rsfabric$getPhase5OwnershipState(),
                    REGISTERED_FACTORY_INVOCATIONS.get());
            phase6Complete = true;
        }
    }

    private static void observeLiveInstance(MinecraftServer server) {
        World world = server.getOverworld();
        BlockEntity current = world.getBlockEntity(PROBE_POS);
        verifyRegisteredFactoryInstance(current, world);
        if (retainedJavaReference == null) {
            retainedJavaReference = current;
        } else if (retainedJavaReference != current) {
            throw new IllegalStateException(
                    "Minecraft replaced the Java-owned BlockEntity reference during its live lifecycle");
        }

        Phase5ProbeBlockEntity probe = (Phase5ProbeBlockEntity) current;
        long javaState = probe.advanceJavaOwnedMutableState();
        long mixinState = 0x5000L + observations;
        Phase5BlockEntityAccess mixinAccess = (Phase5BlockEntityAccess) current;
        mixinAccess.rsfabric$setPhase5OwnershipState(mixinState);
        if (mixinAccess.rsfabric$getPhase5OwnershipState() != mixinState
                || javaState != observations + 1) {
            throw new IllegalStateException("Phase 5 Java or Mixin-owned mutable state changed unexpectedly");
        }

        if (!ownershipReported) {
            String registryKey = Registries.BLOCK_ENTITY_TYPE.getKey().getValue().toString();
            String typeId = Registries.BLOCK_ENTITY_TYPE.getId(current.getType()).toString();
            int owner = (int) invokeBridge(
                    "onJavaOwnedTypeInstance",
                    new Class<?>[] {String.class, String.class, Object.class},
                    registryKey,
                    typeId,
                    current);
            if (owner != 1) {
                throw new IllegalStateException("Rust did not classify the live custom type as Java-owned");
            }
            ownershipReported = true;
        }

        observations++;
        if (observations == REQUIRED_LIVE_TICKS) {
            requireOwnership(
                    Registries.BLOCK_ENTITY_TYPE.getKey().getValue().toString(),
                    "rsfabric:ownership_probe",
                    1,
                    "live custom BlockEntityType");
            requireOwnership(
                    Registries.BLOCK_ENTITY_TYPE.getKey().getValue().toString(),
                    "minecraft:furnace",
                    0,
                    "vanilla furnace control");
            System.out.printf(
                    "RS_FABRIC_PHASE5_LIVE_OWNERSHIP_OK registry=minecraft:block_entity_type type=rsfabric:ownership_probe owner=java class=%s loader=%s reference_same=true mixin_state=%d java_mutable_state=%d observations=%d factory_invocations=%d%n",
                    current.getClass().getName(),
                    current.getClass().getClassLoader().getClass().getName(),
                    mixinAccess.rsfabric$getPhase5OwnershipState(),
                    javaState,
                    observations,
                    REGISTERED_FACTORY_INVOCATIONS.get());
        }
    }

    static Phase5ProbeBlockEntity instantiateRegisteredFactory(
            BlockPos pos, net.minecraft.block.BlockState state) {
        return PROBE_BLOCK_ENTITY_TYPE.instantiate(pos, state);
    }

    private static void installJavaObjectMaterializer() {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(BRIDGE_CLASS);
            Class<?> materializerType = systemLoader.loadClass(BRIDGE_CLASS + "$JavaObjectMaterializer");
            Object materializer = Proxy.newProxyInstance(
                    systemLoader,
                    new Class<?>[] {materializerType},
                    (proxy, method, arguments) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return switch (method.getName()) {
                                case "toString" -> "Phase 6 Fabric Java object materializer";
                                case "hashCode" -> System.identityHashCode(proxy);
                                case "equals" -> proxy == arguments[0];
                                default -> throw new IllegalStateException("unexpected proxy Object method");
                            };
                        }
                        if (arguments == null || arguments.length == 0
                                || !(arguments[0] instanceof Long rustObjectId)) {
                            throw new IllegalStateException("unexpected Java object materializer invocation");
                        }
                        if ("materialize".equals(method.getName()) && arguments.length == 2) {
                            Object instance = null;
                            try {
                                instance = materializeForRust(rustObjectId, arguments[1]);
                                return materializationRecord(rustObjectId, arguments[1], instance);
                            } catch (RuntimeException | Error failure) {
                                if (PHASE6_CREATED_INSTANCES.containsKey(rustObjectId)) {
                                    try {
                                        rollbackForRust(rustObjectId, arguments[1], instance);
                                    } catch (RuntimeException | Error rollbackFailure) {
                                        failure.addSuppressed(rollbackFailure);
                                    }
                                }
                                throw failure;
                            }
                        }
                        if ("rollback".equals(method.getName()) && arguments.length == 3) {
                            rollbackForRust(rustObjectId, arguments[1], arguments[2]);
                            return null;
                        }
                        throw new IllegalStateException("unexpected Java object materializer invocation");
                    });
            Method install = bridge.getMethod("installJavaObjectMaterializer", materializerType);
            install.invoke(null, materializer);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException(
                    "Phase 6 system-loader Java object materializer installation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(
                    "Phase 6 system-loader Bridge materializer API is unavailable", error);
        }
    }

    private static long requestJavaMaterialization(MinecraftServer server, long rustObjectId) {
        return (long) invokeBridge(
                "requestJavaMaterialization",
                new Class<?>[] {Object.class, long.class},
                server,
                rustObjectId);
    }

    private static Object resolveJavaObject(long handle) {
        return invokeBridge("resolveJavaObject", new Class<?>[] {long.class}, handle);
    }

    private static void releaseJavaObject(long rustObjectId, long handle) {
        invokeBridge(
                "releaseJavaObject",
                new Class<?>[] {long.class, long.class},
                rustObjectId,
                handle);
    }

    private static void verifyOffThreadOperationsRejected(MinecraftServer server, long handle) {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread probe = new Thread(
                () -> {
                    try {
                        requireOffThreadRejected(
                                () -> requestJavaMaterialization(server, FIRST_RUST_OBJECT_ID), "request");
                        requireOffThreadRejected(() -> resolveJavaObject(handle), "resolve");
                        requireOffThreadRejected(
                                () -> releaseJavaObject(FIRST_RUST_OBJECT_ID, handle), "release");
                    } catch (Throwable error) {
                        failure.set(error);
                    }
                },
                "rs-fabric-phase6-thread-boundary-probe");
        probe.start();
        try {
            probe.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while checking Phase 6 thread confinement", error);
        }
        if (probe.isAlive()) {
            probe.interrupt();
            throw new IllegalStateException("Phase 6 off-thread object checks did not complete promptly");
        }
        if (failure.get() != null) {
            throw new IllegalStateException("Phase 6 off-thread object access was not rejected", failure.get());
        }
    }

    private static void requireOffThreadRejected(Runnable operation, String label) {
        try {
            operation.run();
        } catch (IllegalStateException rejected) {
            return;
        }
        throw new IllegalStateException("Phase 6 " + label + " unexpectedly succeeded off the server thread");
    }

    private static void requireServerThreadRejected(Runnable operation, String label) {
        boolean rejected = false;
        try {
            operation.run();
        } catch (IllegalStateException expected) {
            rejected = true;
        }
        if (!rejected) {
            throw new IllegalStateException("Phase 6 " + label + " unexpectedly succeeded");
        }
    }

    private static void verifyRegisteredFactoryInstance(BlockEntity instance, World world) {
        verifyRegisteredFactoryInstance(instance, world, PROBE_POS);
    }

    private static void verifyRegisteredFactoryInstance(BlockEntity instance, World world, BlockPos pos) {
        if (!(instance instanceof Phase5ProbeBlockEntity)
                || instance.getType() != PROBE_BLOCK_ENTITY_TYPE
                || world.getBlockState(pos).getBlock() != PROBE_BLOCK) {
            throw new IllegalStateException(
                    "world lookup did not return the registered BlockEntity factory instance");
        }
        ClassLoader loader = instance.getClass().getClassLoader();
        if (loader != BlockEntity.class.getClassLoader()
                || !loader.getClass().getName().contains("Knot")) {
            throw new IllegalStateException(
                    "custom BlockEntity is not defined by the active Fabric Knot class loader: " + loader);
        }
        if (!(instance instanceof Phase5BlockEntityAccess)) {
            throw new IllegalStateException("BlockEntity base class is missing the Phase 5 Mixin interface");
        }
    }

    private static void requireOwnership(String registry, String typeId, int expected, String label) {
        int observed = (int) invokeBridge(
                "classifyType",
                new Class<?>[] {String.class, String.class},
                registry,
                typeId);
        if (observed != expected) {
            throw new IllegalStateException(
                    "Rust type ownership for " + label + " was " + observed + ", expected " + expected);
        }
    }

    private static Object invokeBridge(String methodName, Class<?>[] parameterTypes, Object... args) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = systemLoader.loadClass(BRIDGE_CLASS);
            Method method = bridge.getMethod(methodName, parameterTypes);
            return method.invoke(null, args);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 5 Rust ownership bridge invocation failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 5 Rust ownership bridge is unavailable", error);
        }
    }
}
