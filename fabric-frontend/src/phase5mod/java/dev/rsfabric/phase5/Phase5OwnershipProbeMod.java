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
    private static final BlockPos PROBE_POS = new BlockPos(0, 100, 0);
    private static final int REQUIRED_LIVE_TICKS = 40;
    private static final long FIRST_RUST_OBJECT_ID = 1;
    private static final long SECOND_RUST_OBJECT_ID = 2;
    private static final BlockPos SECOND_PROBE_POS = new BlockPos(1, 100, 0);
    private static final Map<Long, net.minecraft.block.BlockState> PHASE6_PREVIOUS_BLOCK_STATES =
            new HashMap<>();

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
    private static boolean phase6RollbackFailureInjected;
    private static boolean phase6FactoryFailureInjected;
    private static BlockEntity phase6PendingRollbackTarget;
    private static net.minecraft.block.BlockState phase6InitialSecondBlockState;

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
                new Class<?>[] {String.class, String.class, String.class},
                registryKey,
                typeId,
                Phase5ProbeBlockEntity.class.getName());

        requireOwnership(registryKey, typeId, 1, "registered custom BlockEntityType");
        requireOwnership(registryKey, "minecraft:furnace", 0, "vanilla furnace control");
        requireOwnership(registryKey, "minecraft:chest", 0, "unregistered chest control");
        System.out.printf(
                "RS_FABRIC_PHASE5_TYPE_REGISTERED registry=%s type=%s class=%s%n",
                registryKey, typeId, Phase5ProbeBlockEntity.class.getName());

        if (Boolean.getBoolean(PHASE6_PROBE_PROPERTY)) {
            installJavaObjectMaterializer();
            ServerTickEvents.END_SERVER_TICK.register(Phase5OwnershipProbeMod::observePhase6Handle);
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
        if (rustObjectId == SECOND_RUST_OBJECT_ID && !phase6RollbackFailureInjected) {
            phase6RollbackFailureInjected = true;
            phase6PendingRollbackTarget = created;
            return new Object();
        }
        return created;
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

    private static void rollbackForRust(long rustObjectId, Object serverValue, Object instanceValue) {
        if (!(serverValue instanceof MinecraftServer server) || !server.isOnThread()) {
            throw new IllegalStateException("Phase 6 rollback must run on the server thread for a BlockEntity");
        }
        BlockPos pos = phase6Position(rustObjectId);
        World world = server.getOverworld();
        net.minecraft.block.BlockState previousState = PHASE6_PREVIOUS_BLOCK_STATES.get(rustObjectId);
        BlockEntity instance = rustObjectId == SECOND_RUST_OBJECT_ID
                        && phase6PendingRollbackTarget != null
                ? phase6PendingRollbackTarget
                : instanceValue instanceof BlockEntity blockEntity ? blockEntity : null;
        if (instance == null
                || world.getBlockEntity(pos) != instance
                || instance.getType() != PROBE_BLOCK_ENTITY_TYPE
                || world.getBlockState(pos).getBlock() != PROBE_BLOCK) {
            throw new IllegalStateException("Phase 6 rollback target no longer matches the created object");
        }
        if (previousState == null
                || !world.setBlockState(pos, previousState, Block.NOTIFY_ALL)
                || world.getBlockEntity(pos) != null) {
            throw new IllegalStateException("could not remove a Java object after Rust materialization failed");
        }
        PHASE6_PREVIOUS_BLOCK_STATES.remove(rustObjectId);
        if (instance == phase6PendingRollbackTarget) {
            phase6PendingRollbackTarget = null;
        }
    }

    private static BlockPos phase6Position(long rustObjectId) {
        if (rustObjectId == FIRST_RUST_OBJECT_ID) {
            return PROBE_POS;
        }
        if (rustObjectId == SECOND_RUST_OBJECT_ID) {
            return SECOND_PROBE_POS;
        }
        throw new IllegalArgumentException("Rust object id is outside the Phase 6 fixture range");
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
                    "wrong runtime class materialization");
            if (phase6PendingRollbackTarget != null
                    || world.getBlockEntity(SECOND_PROBE_POS) != null
                    || !world.getBlockState(SECOND_PROBE_POS).equals(phase6InitialSecondBlockState)) {
                throw new IllegalStateException("failed Java class validation left its world object behind");
            }
            long secondHandle = requestJavaMaterialization(server, SECOND_RUST_OBJECT_ID);
            if (secondHandle <= 0 || secondHandle == releasedHandle
                    || REGISTERED_FACTORY_INVOCATIONS.get() != 4) {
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
                    "RS_FABRIC_PHASE6_LAZY_HANDLE_OK rust_objects=2 materializations=2 duplicate_request_same_handle=true wrong_thread_operations_rejected=true unknown_object_rejected=true wrong_owner_release_rejected=true duplicate_release_rejected=true retired_object_rematerialization_rejected=true factory_throw_rollback=true wrong_runtime_class_rollback=true observations=%d reference_same=true java_mutable_state=%d mixin_state=%d first_removed=true stale_old_handle=true new_generation=true active_until_server_stop=true factory_invocations=%d%n",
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
                            return materializeForRust(rustObjectId, arguments[1]);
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
