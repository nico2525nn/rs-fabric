package dev.rsfabric.phase10;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import dev.rsfabric.frontend.Phase10ContaminationTracker;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import net.minecraft.world.chunk.WorldChunk;

/** Live Create type and spatial contamination proof for real server-owned BlockEntities. */
public final class Phase10CreateSpatialProbeMod implements ModInitializer {
    private static final String ENABLE_ENV = "RS_FABRIC_PHASE10_CREATE_SPATIAL_PROBE";
    private static final String RESTART_ENV = "RS_FABRIC_PHASE10_CREATE_RESTART_PROBE";
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final String MOTOR_BLOCK_ID = "create:creative_motor";
    private static final String MOTOR_TYPE_ID = "create:motor";
    private static final String BLOCK_ENTITY_REGISTRY = "minecraft:block_entity_type";
    private static final int JAVA_BLOCK_ENTITY_MASK = 1;
    private static final int CREATE_BLOCK_ENTITY_MASK = 1 << 1;
    private static final int MAX_TICKS = 240;

    private static World world;
    private static BlockEntityType<?> motorType;
    private static BlockPos probeMotorPos;
    private static BlockPos primaryMotorPos;
    private static BlockPos clearMotorPos;
    private static BlockEntity clearMotorEntity;
    private static int ticks;
    private static int stage;
    private static int activeNetworkTick = -1;
    private static boolean restartProbe;
    private static boolean spatialFixtureStarted;

    @Override
    public void onInitialize() {
        if (!"1".equals(System.getenv(ENABLE_ENV))) {
            System.out.println("RS_FABRIC_PHASE10_CREATE_SPATIAL_PROBE_DISABLED");
            return;
        }
        if (!FabricLoader.getInstance().isModLoaded("create")) {
            throw new IllegalStateException("Phase 10 Create probe was enabled without Create installed");
        }

        restartProbe = "1".equals(System.getenv(RESTART_ENV));
        ServerLifecycleEvents.SERVER_STARTED.register(Phase10CreateSpatialProbeMod::registerSpatialType);
        ServerTickEvents.END_SERVER_TICK.register(Phase10CreateSpatialProbeMod::onEndServerTick);
        System.out.println("RS_FABRIC_PHASE10_CREATE_SPATIAL_PROBE_ARMED");
    }

    private static BlockEntityType<?> registerExactCreateType() {
        Block motor = Registries.BLOCK.get(new Identifier(MOTOR_BLOCK_ID));
        BlockEntityType<?> type = Registries.BLOCK_ENTITY_TYPE.get(new Identifier(MOTOR_TYPE_ID));
        if (motor == Blocks.AIR) {
            throw new IllegalStateException("Create creative motor block is not registered: " + MOTOR_BLOCK_ID);
        }
        if (type == null) {
            throw new IllegalStateException("Create creative motor BlockEntityType is not registered: " + MOTOR_TYPE_ID);
        }
        BlockState state = withProperty(motor.getDefaultState(), "facing", Direction.SOUTH);
        BlockEntity sample = type.instantiate(BlockPos.ORIGIN, state);
        if (sample == null || sample.getType() != type) {
            throw new IllegalStateException("Create creative motor type factory returned an invalid instance");
        }
        String registryId = Registries.BLOCK_ENTITY_TYPE.getId(type).toString();
        if (!MOTOR_TYPE_ID.equals(registryId)) {
            throw new IllegalStateException("Create creative motor registered under an unexpected type: " + registryId);
        }
        invokeBridge(
                "onJavaOwnedTypeRegisteredWithMask",
                new Class<?>[] {String.class, String.class, String.class, int.class},
                BLOCK_ENTITY_REGISTRY,
                registryId,
                sample.getClass().getName(),
                JAVA_BLOCK_ENTITY_MASK | CREATE_BLOCK_ENTITY_MASK);
        System.out.printf(
                "RS_FABRIC_PHASE10_TYPE_REGISTERED registry=%s type=%s class=%s mask=%d%n",
                BLOCK_ENTITY_REGISTRY,
                registryId,
                sample.getClass().getName(),
                JAVA_BLOCK_ENTITY_MASK | CREATE_BLOCK_ENTITY_MASK);
        return type;
    }

    private static void registerSpatialType(MinecraftServer server) {
        world = server.getOverworld();
        motorType = registerExactCreateType();
    }

    private static void onEndServerTick(MinecraftServer server) {
        if (!spatialFixtureStarted) {
            spatialFixtureStarted = true;
            startSpatialFixture(server);
            return;
        }
        observeSpatialFixture(server);
    }

    private static void startSpatialFixture(MinecraftServer server) {
        if (world == null || motorType == null || server.getOverworld() != world || !server.isOnThread()) {
            throw new IllegalStateException("Phase 10 fixture did not start after server type registration");
        }
        if (restartProbe) {
            reloadPersistedFixture();
            return;
        }

        Phase10ContaminationTracker.trackPendingStartupObjects();
        trackExistingSpawnChunkMotors();
        Block motor = Registries.BLOCK.get(new Identifier(MOTOR_BLOCK_ID));
        BlockState motorState = withProperty(motor.getDefaultState(), "facing", Direction.SOUTH);
        BlockPos spawn = world.getSpawnPos();
        int spawnChunkX = Math.floorDiv(spawn.getX(), 16);
        int spawnChunkZ = Math.floorDiv(spawn.getZ(), 16);
        int probeChunkX = spawnChunkX + 2;
        BlockPos candidate = findVacantPosition(world, probeChunkX, spawnChunkZ, spawn.getY());
        world.getChunk(candidate);
        if (!world.setBlockState(candidate, motorState, Block.NOTIFY_ALL)) {
            throw new IllegalStateException("could not place the Phase 10 Create spatial fixture");
        }
        probeMotorPos = candidate.toImmutable();
        if (world.getBlockEntity(probeMotorPos) == null
                || Phase10ContaminationTracker.handleFor(world.getBlockEntity(probeMotorPos)) <= 0) {
            throw new IllegalStateException("Create motor placement did not publish a native contamination handle");
        }

        BlockEntity previous = world.getBlockEntity(probeMotorPos);
        WorldChunk probeChunk = (WorldChunk) world.getChunk(probeMotorPos);
        BlockEntity replacement = motorType.instantiate(probeMotorPos, motorState);
        if (replacement == null) {
            throw new IllegalStateException("Create motor type could not create a replacement fixture");
        }
        probeChunk.setBlockEntity(replacement);
        if (!previous.isRemoved()
                || Phase10ContaminationTracker.handleFor(previous) != 0
                || Phase10ContaminationTracker.handleFor(replacement) <= 0) {
            throw new IllegalStateException("same-position Create replacement did not retire the previous handle");
        }

        BlockPos furnacePos = findVacantPosition(world, probeChunkX, spawnChunkZ, spawn.getY());
        world.getChunk(furnacePos);
        if (!world.setBlockState(furnacePos, Blocks.FURNACE.getDefaultState(), Block.NOTIFY_ALL)) {
            throw new IllegalStateException("could not place an unregistered vanilla furnace fixture");
        }
        BlockEntity furnace = world.getBlockEntity(furnacePos);
        if (furnace == null
                || !"minecraft:furnace".equals(Registries.BLOCK_ENTITY_TYPE.getId(furnace.getType()).toString())
                || Phase10ContaminationTracker.handleFor(furnace) != 0) {
            throw new IllegalStateException("unregistered vanilla furnace was incorrectly captured by Phase 10");
        }

        int clearChunkX = spawnChunkX + 3;
        clearMotorPos = findVacantPosition(world, clearChunkX, spawnChunkZ, spawn.getY());
        world.getChunk(clearMotorPos);
        if (!world.setBlockState(clearMotorPos, motorState, Block.NOTIFY_ALL)) {
            throw new IllegalStateException("could not place the Phase 10 clear-chunk fixture");
        }
        clearMotorEntity = world.getBlockEntity(clearMotorPos);
        if (clearMotorEntity == null || Phase10ContaminationTracker.handleFor(clearMotorEntity) <= 0) {
            throw new IllegalStateException("Create clear-chunk fixture did not publish a native handle");
        }
        primaryMotorPos = findPrimaryMotor(world, probeMotorPos);
        requireTrackedMotor(world.getBlockEntity(primaryMotorPos), "Phase 9 kinetic fixture");
        validateCheckpoint(0);
        stage = 1;
        System.out.printf(
                "RS_FABRIC_PHASE10_CREATE_FIXTURES_PLACED type=%s primary=%s replacement=%s clear=%s "
                        + "unclassified_furnace=%s handle=%d%n",
                MOTOR_TYPE_ID,
                primaryMotorPos,
                probeMotorPos,
                clearMotorPos,
                furnacePos,
                Phase10ContaminationTracker.handleFor(world.getBlockEntity(probeMotorPos)));
        System.out.printf(
                "RS_FABRIC_PHASE10_CREATE_SPATIAL_STAGE stage=0 motors=3 chunks=3 replacement=true "
                        + "furnace=unclassified%n");
    }

    private static void observeSpatialFixture(MinecraftServer server) {
        if (restartProbe || stage >= 4 || world == null) {
            return;
        }
        if (server.getOverworld() != world || !server.isOnThread()) {
            throw new IllegalStateException("Phase 10 Create fixture escaped its server world or thread");
        }
        ticks++;
        if (stage == 1) {
            BlockEntity primaryMotor = world.getBlockEntity(primaryMotorPos);
            if (primaryMotor == null) {
                throw new IllegalStateException("Phase 9 Create kinetic motor disappeared before network proof");
            }
            if (bool(invokeNamed(primaryMotor, "hasNetwork", new Object[0]))
                    && number(invokeNamed(primaryMotor, "getSpeed", new Object[0])) != 0.0f) {
                if (activeNetworkTick < 0) {
                    activeNetworkTick = ticks;
                } else if (ticks > activeNetworkTick) {
                    removeMotor(probeMotorPos);
                    validateCheckpoint(1);
                    stage = 2;
                    System.out.printf(
                            "RS_FABRIC_PHASE10_CREATE_SPATIAL_STAGE stage=1 motors=2 chunks=2 removed=%s%n",
                            probeMotorPos);
                }
            }
        } else if (stage == 2) {
            if (ticks <= activeNetworkTick + 1) {
                return;
            }
            WorldChunk clearedChunk = (WorldChunk) world.getChunk(clearMotorPos);
            clearedChunk.clear();
            if (Phase10ContaminationTracker.handleFor(clearMotorEntity) != 0
                    || clearedChunk.getBlockEntities().containsKey(clearMotorPos)) {
                throw new IllegalStateException("WorldChunk.clear did not remove the Create object from its chunk");
            }
            if (!world.setBlockState(clearMotorPos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL)
                    || !world.getBlockState(clearMotorPos).isAir()) {
                throw new IllegalStateException("could not clear the test block state after WorldChunk.clear");
            }
            validateCheckpoint(2);
            stage = 3;
            System.out.printf(
                    "RS_FABRIC_PHASE10_CREATE_SPATIAL_STAGE stage=2 motors=1 chunks=1 cleared=%s%n",
                    clearMotorPos);
        } else if (stage == 3) {
            if (ticks <= activeNetworkTick + 2) {
                return;
            }
            removeMotor(primaryMotorPos);
            validateCheckpoint(3);
            System.out.printf(
                    "RS_FABRIC_PHASE10_CREATE_SPATIAL_STAGE stage=3 motors=0 chunks=0 removed=%s%n",
                    primaryMotorPos);
            BlockPos persistentPosition = findVacantPosition(
                    world,
                    Math.floorDiv(world.getSpawnPos().getX(), 16),
                    Math.floorDiv(world.getSpawnPos().getZ(), 16),
                    world.getSpawnPos().getY());
            world.getChunk(persistentPosition);
            Block motor = Registries.BLOCK.get(new Identifier(MOTOR_BLOCK_ID));
            BlockState motorState = withProperty(motor.getDefaultState(), "facing", Direction.SOUTH);
            if (!world.setBlockState(persistentPosition, motorState, Block.NOTIFY_ALL)
                    || Phase10ContaminationTracker.handleFor(world.getBlockEntity(persistentPosition)) <= 0) {
                throw new IllegalStateException("persisted Create motor seed was not tracked");
            }
            stage = 4;
            System.out.printf(
                    "RS_FABRIC_PHASE10_CREATE_SPATIAL_OK type=%s class=verified java_mask=%d "
                            + "create_mask=%d checkpoints=4 removed=4 active_objects=0 active_chunks=0 "
                            + "persisted=%s%n",
                    MOTOR_TYPE_ID,
                    JAVA_BLOCK_ENTITY_MASK,
                    CREATE_BLOCK_ENTITY_MASK,
                    persistentPosition);
            return;
        }

        if (ticks >= MAX_TICKS) {
            throw new IllegalStateException(
                    "Phase 10 did not observe an active Phase 9 Create kinetic network before timeout");
        }
    }

    private static void reloadPersistedFixture() {
        BlockPos spawn = world.getSpawnPos();
        int chunkX = Math.floorDiv(spawn.getX(), 16);
        int chunkZ = Math.floorDiv(spawn.getZ(), 16);
        WorldChunk chunk = (WorldChunk) world.getChunk(chunkX, chunkZ);
        BlockPos persistedPosition = findCreateMotor(chunk);
        BlockEntity persisted = world.getBlockEntity(persistedPosition);
        if (persisted == null || persisted.getType() != motorType
                || !Phase10ContaminationTracker.wasPendingStartup(persisted)) {
            throw new IllegalStateException("saved Create motor was not observed before server capture");
        }
        Phase10ContaminationTracker.trackPendingStartupObjects();
        if (Phase10ContaminationTracker.handleFor(persisted) <= 0) {
            throw new IllegalStateException("saved Create motor was not re-tracked when its chunk was reloaded");
        }
        validateCheckpoint(4);
        removeMotor(persistedPosition);
        validateCheckpoint(5);
        stage = 4;
        System.out.printf(
                "RS_FABRIC_PHASE10_CREATE_PERSISTED_RELOAD_OK type=%s pos=%s prestart_identity_queued=true "
                        + "removed=true checkpoints=2%n",
                MOTOR_TYPE_ID,
                persistedPosition);
    }

    private static BlockPos findCreateMotor(WorldChunk chunk) {
        for (BlockEntity blockEntity : chunk.getBlockEntities().values()) {
            if (blockEntity.getType() == motorType) {
                return blockEntity.getPos().toImmutable();
            }
        }
        throw new IllegalStateException("saved Create motor was missing from its persisted chunk");
    }

    private static void trackExistingSpawnChunkMotors() {
        int chunkX = Math.floorDiv(world.getSpawnPos().getX(), 16);
        int chunkZ = Math.floorDiv(world.getSpawnPos().getZ(), 16);
        WorldChunk spawnChunk = (WorldChunk) world.getChunk(chunkX, chunkZ);
        int tracked = 0;
        for (BlockEntity blockEntity : spawnChunk.getBlockEntities().values()) {
            if (MOTOR_TYPE_ID.equals(Registries.BLOCK_ENTITY_TYPE.getId(blockEntity.getType()).toString())) {
                Phase10ContaminationTracker.track(blockEntity);
                requireTrackedMotor(blockEntity, "loaded Create motor");
                tracked++;
            }
        }
        if (tracked == 0) {
            throw new IllegalStateException("Phase 10 did not find the Phase 9 motor in the loaded spawn chunk");
        }
    }

    private static BlockPos findPrimaryMotor(World targetWorld, BlockPos excluded) {
        int chunkX = Math.floorDiv(targetWorld.getSpawnPos().getX(), 16);
        int chunkZ = Math.floorDiv(targetWorld.getSpawnPos().getZ(), 16);
        for (BlockEntity blockEntity : targetWorld.getChunk(chunkX, chunkZ).getBlockEntities().values()) {
            if (!blockEntity.getPos().equals(excluded)
                    && MOTOR_TYPE_ID.equals(Registries.BLOCK_ENTITY_TYPE.getId(blockEntity.getType()).toString())) {
                return blockEntity.getPos().toImmutable();
            }
        }
        throw new IllegalStateException("Phase 9 Create probe did not place its creative motor in the spawn chunk");
    }

    private static void requireTrackedMotor(BlockEntity blockEntity, String description) {
        if (blockEntity == null
                || !MOTOR_TYPE_ID.equals(Registries.BLOCK_ENTITY_TYPE.getId(blockEntity.getType()).toString())
                || Phase10ContaminationTracker.handleFor(blockEntity) <= 0) {
            throw new IllegalStateException(description + " is missing its exact Java-owned Create handle");
        }
    }

    private static void removeMotor(BlockPos position) {
        if (!world.setBlockState(position, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL)
                || world.getBlockEntity(position) != null) {
            throw new IllegalStateException("Create motor removal did not remove its world BlockEntity at " + position);
        }
    }

    private static void validateCheckpoint(int stage) {
        invokeBridge(
                "validatePhase10ContaminationCheckpoint",
                new Class<?>[] {int.class},
                stage);
    }

    private static BlockPos findVacantPosition(World targetWorld, int chunkX, int chunkZ, int startY) {
        int startX = chunkX * 16;
        int startZ = chunkZ * 16;
        int minimumY = Math.max(targetWorld.getBottomY(), startY);
        for (int y = minimumY; y < targetWorld.getTopY(); y++) {
            for (int z = startZ; z < startZ + 16; z++) {
                for (int x = startX; x < startX + 16; x++) {
                    BlockPos position = new BlockPos(x, y, z);
                    if (targetWorld.getBlockState(position).isAir()
                            && targetWorld.getBlockEntity(position) == null) {
                        return position;
                    }
                }
            }
        }
        throw new IllegalStateException("no vacant position for the Phase 10 Create motor exists in target chunk");
    }

    private static BlockState withProperty(BlockState state, String name, Comparable<?> value) {
        Property<?> property = state.getProperties().stream()
                .filter(candidate -> name.equals(candidate.getName()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Create block state does not define the expected " + name + " property: " + state));
        return withPropertyUnchecked(state, property, value);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static BlockState withPropertyUnchecked(BlockState state, Property property, Comparable value) {
        if (!property.getValues().contains(value)) {
            throw new IllegalStateException("block property " + property.getName() + " rejects value " + value);
        }
        return state.with(property, value);
    }

    private static Object invokeNamed(Object target, String name, Object[] arguments) {
        Method method = java.util.Arrays.stream(target.getClass().getMethods())
                .filter(candidate -> name.equals(candidate.getName()))
                .filter(candidate -> candidate.getParameterCount() == arguments.length)
                .filter(candidate -> {
                    for (int index = 0; index < arguments.length; index++) {
                        if (arguments[index] != null
                                && !candidate.getParameterTypes()[index].isInstance(arguments[index])) {
                            return false;
                        }
                    }
                    return true;
                })
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Create runtime method is unavailable: " + target.getClass().getName() + "." + name));
        try {
            return method.invoke(target, arguments);
        } catch (IllegalAccessException | InvocationTargetException error) {
            Throwable cause = error instanceof InvocationTargetException invocation
                    ? invocation.getTargetException()
                    : error;
            throw new IllegalStateException("Create runtime method failed: " + name, cause);
        }
    }

    private static float number(Object value) {
        if (!(value instanceof Number number)) {
            throw new IllegalStateException("Create runtime method did not return a number: " + value);
        }
        return number.floatValue();
    }

    private static boolean bool(Object value) {
        if (!(value instanceof Boolean result)) {
            throw new IllegalStateException("Create runtime method did not return a boolean: " + value);
        }
        return result;
    }

    private static Object invokeBridge(String methodName, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Class<?> bridge = ClassLoader.getSystemClassLoader().loadClass(BRIDGE_CLASS);
            Method method = bridge.getMethod(methodName, parameterTypes);
            return method.invoke(null, arguments);
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("Phase 10 Rust contamination callback failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 10 Rust contamination callback is unavailable", error);
        }
    }
}
