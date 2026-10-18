package dev.rsfabric.phase9;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.state.property.Property;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

/** Test-only live fixture proving a Create kinetic network runs in FULL_JAVA. */
public final class CreateKineticIslandProbeMod implements ModInitializer {
    private static final String ENABLE_ENV = "RS_FABRIC_CREATE_KINETIC_PROBE";
    private static final int MAX_TICKS = 240;

    private static World world;
    private static BlockPos motorPos;
    private static BlockPos shaftPos;
    private static Direction shaftDirection;
    private static float generatedSpeed;
    private static int ticks;
    private static boolean complete;
    private static boolean fixtureReloaded;

    @Override
    public void onInitialize() {
        if (!"1".equals(System.getenv(ENABLE_ENV))) {
            System.out.println("RS_FABRIC_PHASE9_CREATE_PROBE_DISABLED");
            return;
        }
        if (!FabricLoader.getInstance().isModLoaded("create")) {
            throw new IllegalStateException("Phase 9 Create probe was enabled without Create installed");
        }

        ServerLifecycleEvents.SERVER_STARTED.register(CreateKineticIslandProbeMod::placeKineticFixture);
        ServerTickEvents.END_SERVER_TICK.register(CreateKineticIslandProbeMod::observeKineticNetwork);
        System.out.println("RS_FABRIC_PHASE9_CREATE_PROBE_ARMED");
    }

    private static void placeKineticFixture(MinecraftServer server) {
        world = server.getOverworld();
        Block motor = requireCreateBlock("creative_motor");
        Block shaft = requireCreateBlock("shaft");
        BlockPos spawn = world.getSpawnPos();
        int spawnChunkX = Math.floorDiv(spawn.getX(), 16) * 16;
        int spawnChunkZ = Math.floorDiv(spawn.getZ(), 16) * 16;
        BlockPos connectionProbePos = new BlockPos(spawnChunkX + 8, spawn.getY(), spawnChunkZ + 8);
        world.getChunk(connectionProbePos);

        // Create's generating motor only starts a new source when its facing produces a
        // positive generated speed. Its default NORTH state points along the negative Z axis.
        BlockState motorState = withProperty(motor.getDefaultState(), "facing", Direction.SOUTH);
        Direction.Axis rotationAxis = (Direction.Axis) invokeNamed(
                motor, "getRotationAxis", new Object[] {motorState});
        shaftDirection = Arrays.stream(Direction.values())
                .filter(direction -> direction.getAxis() == rotationAxis)
                .filter(direction -> hasShaftTowards(motor, world, connectionProbePos, motorState, direction))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Create creative motor has no shaft connection on its rotation axis " + rotationAxis));
        BlockState shaftState = withProperty(shaft.getDefaultState(), "axis", rotationAxis);
        BlockPos vacantMotorPos = null;
        BlockPos vacantShaftPos = null;
        searchFixture:
        for (int y = Math.max(world.getBottomY(), spawn.getY()); y < world.getTopY(); y++) {
            for (int z = spawnChunkZ; z < spawnChunkZ + 16; z++) {
                for (int x = spawnChunkX; x < spawnChunkX + 16; x++) {
                    BlockPos candidateMotorPos = new BlockPos(x, y, z);
                    BlockPos candidateShaftPos = candidateMotorPos.offset(shaftDirection);
                    if (candidateShaftPos.getX() < spawnChunkX
                            || candidateShaftPos.getX() >= spawnChunkX + 16
                            || candidateShaftPos.getZ() < spawnChunkZ
                            || candidateShaftPos.getZ() >= spawnChunkZ + 16) {
                        continue;
                    }
                    BlockState existingMotorState = world.getBlockState(candidateMotorPos);
                    BlockState existingShaftState = world.getBlockState(candidateShaftPos);
                    if (existingMotorState.equals(motorState) && existingShaftState.equals(shaftState)) {
                        motorPos = candidateMotorPos;
                        shaftPos = candidateShaftPos;
                        fixtureReloaded = true;
                        break searchFixture;
                    }
                    if (vacantMotorPos == null
                            && existingMotorState.isAir()
                            && existingShaftState.isAir()
                            && world.getBlockEntity(candidateMotorPos) == null
                            && world.getBlockEntity(candidateShaftPos) == null) {
                        vacantMotorPos = candidateMotorPos;
                        vacantShaftPos = candidateShaftPos;
                    }
                }
            }
        }
        if (motorPos == null) {
            if (vacantMotorPos == null) {
                throw new IllegalStateException(
                        "no vacant pair for the Phase 9 Create fixture exists in the spawn chunk");
            }
            motorPos = vacantMotorPos;
            shaftPos = vacantShaftPos;
            world.getChunk(motorPos);
            world.getChunk(shaftPos);
            if (!world.setBlockState(shaftPos, shaftState, Block.NOTIFY_ALL)
                    || !world.setBlockState(motorPos, motorState, Block.NOTIFY_ALL)) {
                throw new IllegalStateException("could not place the Phase 9 Create kinetic fixture");
            }
        }
        if (world.getBlockEntity(motorPos) == null || world.getBlockEntity(shaftPos) == null) {
            throw new IllegalStateException("Create did not register block entities for the kinetic fixture");
        }

        generatedSpeed = number(invokeNamed(world.getBlockEntity(motorPos), "getGeneratedSpeed", new Object[0]));
        if (!Float.isFinite(generatedSpeed) || generatedSpeed == 0.0f) {
            throw new IllegalStateException("Create creative motor generated no rotation: " + generatedSpeed);
        }
        System.out.printf(
                "RS_FABRIC_PHASE9_CREATE_FIXTURE_PLACED fixture=%s motor=%s pos=%s shaft=%s "
                        + "shaft_pos=%s axis=%s generated_speed=%s%n",
                fixtureReloaded ? "existing" : "new",
                Registries.BLOCK.getId(motor), motorPos, Registries.BLOCK.getId(shaft), shaftPos,
                rotationAxis, generatedSpeed);
    }

    private static void observeKineticNetwork(MinecraftServer server) {
        if (complete || world == null) {
            return;
        }
        if (server.getOverworld() != world || !server.isOnThread()) {
            throw new IllegalStateException("Phase 9 Create kinetic fixture escaped its server world or thread");
        }
        ticks++;
        BlockEntity motor = world.getBlockEntity(motorPos);
        BlockEntity shaft = world.getBlockEntity(shaftPos);
        if (motor == null || shaft == null) {
            throw new IllegalStateException("Create removed a block entity from the live kinetic fixture");
        }

        float motorSpeed = number(invokeNamed(motor, "getSpeed", new Object[0]));
        float shaftSpeed = number(invokeNamed(shaft, "getSpeed", new Object[0]));
        boolean motorNetwork = bool(invokeNamed(motor, "hasNetwork", new Object[0]));
        boolean shaftNetwork = bool(invokeNamed(shaft, "hasNetwork", new Object[0]));
        if (ticks == 1) {
            System.out.printf(
                    "RS_FABRIC_PHASE9_CREATE_INITIAL_STATE motor_speed=%s shaft_speed=%s "
                            + "motor_network=%s shaft_network=%s motor_source=%s motor_is_source=%s "
                            + "motor_update_needed=%s motor_theoretical_speed=%s motor_state=%s shaft_state=%s%n",
                    motorSpeed, shaftSpeed, motorNetwork, shaftNetwork,
                    invokeNamed(motor, "hasSource", new Object[0]),
                    invokeNamed(motor, "isSource", new Object[0]),
                    invokeNamed(motor, "needsSpeedUpdate", new Object[0]),
                    invokeNamed(motor, "getTheoreticalSpeed", new Object[0]),
                    world.getBlockState(motorPos), world.getBlockState(shaftPos));
        }
        if (motorNetwork && shaftNetwork && motorSpeed != 0.0f && shaftSpeed != 0.0f
                && Math.abs(Math.abs(motorSpeed) - Math.abs(shaftSpeed)) < 0.001f) {
            complete = true;
            System.out.printf(
                    "RS_FABRIC_PHASE9_CREATE_KINETICS_OK mod=create motor=%s shaft=%s axis=%s "
                    + "generated_speed=%s motor_speed=%s shaft_speed=%s network_ticks=%d fixture=%s%n",
                    Registries.BLOCK.getId(world.getBlockState(motorPos).getBlock()),
                    Registries.BLOCK.getId(world.getBlockState(shaftPos).getBlock()),
                    shaftDirection.getAxis(), generatedSpeed, motorSpeed, shaftSpeed, ticks,
                    fixtureReloaded ? "existing" : "new");
            return;
        }
        if (ticks >= MAX_TICKS) {
            throw new IllegalStateException(String.format(
                    "Create kinetic network did not become active after %d ticks: "
                            + "motor_network=%s shaft_network=%s motor_speed=%s shaft_speed=%s",
                    ticks, motorNetwork, shaftNetwork, motorSpeed, shaftSpeed));
        }
    }

    private static Block requireCreateBlock(String path) {
        Block block = Registries.BLOCK.get(new Identifier("create", path));
        if (block == Blocks.AIR) {
            throw new IllegalStateException("Create block is missing from the registry: create:" + path);
        }
        return block;
    }

    private static boolean hasShaftTowards(
            Block motor, World world, BlockPos pos, BlockState state, Direction direction) {
        Object connected = invokeNamed(motor, "hasShaftTowards", new Object[] {world, pos, state, direction});
        return bool(connected);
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
        Method method = Arrays.stream(target.getClass().getMethods())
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
}
