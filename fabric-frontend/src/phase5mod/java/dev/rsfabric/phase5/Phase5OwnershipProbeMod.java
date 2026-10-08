package dev.rsfabric.phase5;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicLong;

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
    private static final BlockPos PROBE_POS = new BlockPos(0, 100, 0);
    private static final int REQUIRED_LIVE_TICKS = 40;

    static Block PROBE_BLOCK;
    static BlockEntityType<Phase5ProbeBlockEntity> PROBE_BLOCK_ENTITY_TYPE;

    private static BlockEntity retainedJavaReference;
    private static long observations;
    private static boolean ownershipReported;
    private static final AtomicLong REGISTERED_FACTORY_INVOCATIONS = new AtomicLong();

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

        ServerLifecycleEvents.SERVER_STARTED.register(Phase5OwnershipProbeMod::placeProbeBlock);
    }

    private static void placeProbeBlock(MinecraftServer server) {
        World world = server.getOverworld();
        if (!world.isInBuildLimit(PROBE_POS)) {
            throw new IllegalStateException("Phase 5 probe position is outside the build limit");
        }
        world.getChunk(PROBE_POS);
        if (!world.setBlockState(PROBE_POS, PROBE_BLOCK.getDefaultState(), Block.NOTIFY_ALL)) {
            throw new IllegalStateException("could not place the Phase 5 registered probe block");
        }
        BlockEntity created = world.getBlockEntity(PROBE_POS);
        verifyRegisteredFactoryInstance(created, world);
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

    private static void verifyRegisteredFactoryInstance(BlockEntity instance, World world) {
        if (!(instance instanceof Phase5ProbeBlockEntity)
                || instance.getType() != PROBE_BLOCK_ENTITY_TYPE
                || world.getBlockState(PROBE_POS).getBlock() != PROBE_BLOCK) {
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
