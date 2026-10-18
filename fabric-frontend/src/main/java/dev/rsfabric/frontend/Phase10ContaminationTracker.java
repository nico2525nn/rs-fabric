package dev.rsfabric.frontend;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Arrays;
import java.util.stream.Collectors;

import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.WorldChunk;

/** Tracks live Java-owned BlockEntities at their actual world and chunk lifecycle boundaries. */
public final class Phase10ContaminationTracker {
    private static final String ENABLE_PROPERTY = "rsfabric.phase10.contamination";
    private static final String STARTUP_TYPES_PROPERTY = "rsfabric.phase10.startupTypes";
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
    private static final Set<String> PRE_CAPTURE_TYPE_IDS = Arrays.stream(
                    System.getProperty(STARTUP_TYPES_PROPERTY, "").split(","))
            .map(String::trim)
            .filter(typeId -> !typeId.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    private static final IdentityHashMap<BlockEntity, Long> HANDLES = new IdentityHashMap<>();
    private static final IdentityHashMap<BlockEntity, Location> LOCATIONS = new IdentityHashMap<>();
    private static final IdentityHashMap<World, Map<BlockPos, BlockEntity>> WORLD_POSITIONS =
            new IdentityHashMap<>();
    private static final IdentityHashMap<BlockEntity, Boolean> PENDING_STARTUP = new IdentityHashMap<>();

    private Phase10ContaminationTracker() {}

    public static void track(BlockEntity blockEntity) {
        if (!Boolean.getBoolean(ENABLE_PROPERTY) || blockEntity == null) {
            return;
        }
        World world = blockEntity.getWorld();
        if (!(world instanceof ServerWorld serverWorld) || world.isClient) {
            return;
        }
        if (!Phase4EventProbeMod.hasCapturedServer()) {
            String registryId = Registries.BLOCK_ENTITY_TYPE.getId(blockEntity.getType()).toString();
            if (PRE_CAPTURE_TYPE_IDS.contains(registryId)) {
                synchronized (PENDING_STARTUP) {
                    PENDING_STARTUP.put(blockEntity, Boolean.TRUE);
                }
            }
            return;
        }
        requireServerThread(serverWorld);
        Location nextLocation = new Location(world, blockEntity.getPos().toImmutable());
        Location previousLocation = LOCATIONS.get(blockEntity);
        if (previousLocation != null && !previousLocation.equals(nextLocation)) {
            untrack(blockEntity);
        }
        BlockPos position = nextLocation.position();
        Map<BlockPos, BlockEntity> positions = WORLD_POSITIONS.get(world);
        if (positions != null) {
            BlockEntity previousAtPosition = positions.get(position);
            if (previousAtPosition != null && previousAtPosition != blockEntity) {
                untrack(previousAtPosition);
            }
        }
        if (HANDLES.containsKey(blockEntity)) {
            if (positions == null) {
                throw new IllegalStateException("Phase 10 tracked BlockEntity lost its world position index");
            }
            positions.put(position, blockEntity);
            return;
        }

        long handle = observeJavaBlockEntity(blockEntity);
        if (handle == 0) {
            return;
        }
        HANDLES.put(blockEntity, handle);
        LOCATIONS.put(blockEntity, nextLocation);
        WORLD_POSITIONS.computeIfAbsent(world, ignored -> new HashMap<>()).put(position, blockEntity);
    }

    public static void untrackAt(WorldChunk chunk, BlockPos position) {
        if (!Boolean.getBoolean(ENABLE_PROPERTY) || chunk == null || position == null) {
            return;
        }
        World world = chunk.getWorld();
        if (!(world instanceof ServerWorld serverWorld) || world.isClient) {
            return;
        }
        if (!Phase4EventProbeMod.hasCapturedServer()) {
            return;
        }
        requireServerThread(serverWorld);
        BlockPos immutablePosition = position.toImmutable();
        BlockEntity tracked = WORLD_POSITIONS
                .getOrDefault(world, Map.of())
                .get(immutablePosition);
        if (tracked == null || chunk.getBlockEntities().get(immutablePosition) == tracked) {
            return;
        }
        untrack(tracked);
    }

    public static void untrackChunk(WorldChunk chunk) {
        if (!Boolean.getBoolean(ENABLE_PROPERTY) || chunk == null) {
            return;
        }
        World world = chunk.getWorld();
        if (!(world instanceof ServerWorld serverWorld) || world.isClient) {
            return;
        }
        if (!Phase4EventProbeMod.hasCapturedServer()) {
            return;
        }
        requireServerThread(serverWorld);
        for (BlockPos position : new ArrayList<>(chunk.getBlockEntities().keySet())) {
            BlockEntity tracked = WORLD_POSITIONS
                    .getOrDefault(world, Map.of())
                    .get(position);
            if (tracked != null) {
                untrack(tracked);
            }
        }
    }

    public static void clearAtServerStop(Object server) {
        if (!Boolean.getBoolean(ENABLE_PROPERTY)) {
            return;
        }
        if (server == null || !invokeBoolean(server, "isOnThread")) {
            throw new IllegalStateException("Phase 10 contamination cleanup must run on the server thread");
        }
        synchronized (PENDING_STARTUP) {
            PENDING_STARTUP.clear();
        }
        for (BlockEntity blockEntity : new ArrayList<>(HANDLES.keySet())) {
            untrack(blockEntity);
        }
        if (!HANDLES.isEmpty() || !LOCATIONS.isEmpty() || !WORLD_POSITIONS.isEmpty()) {
            throw new IllegalStateException("Phase 10 contamination tracker retained world objects at shutdown");
        }
    }

    /** Test probe accessor; the returned handle remains owned by the tracker. */
    public static long handleFor(BlockEntity blockEntity) {
        return HANDLES.getOrDefault(blockEntity, 0L);
    }

    /**
     * Tracks BlockEntities created during chunk deserialization before server capture and type
     * registration. Objects removed before this call are discarded by identity.
     */
    public static int trackPendingStartupObjects() {
        if (!Boolean.getBoolean(ENABLE_PROPERTY)) {
            return 0;
        }
        if (!Phase4EventProbeMod.hasCapturedServer()) {
            throw new IllegalStateException("Phase 10 startup observations cannot drain before server capture");
        }
        List<BlockEntity> pending;
        synchronized (PENDING_STARTUP) {
            pending = new ArrayList<>(PENDING_STARTUP.keySet());
            PENDING_STARTUP.clear();
        }
        int tracked = 0;
        for (BlockEntity blockEntity : pending) {
            World world = blockEntity.getWorld();
            if (!(world instanceof ServerWorld serverWorld) || world.isClient || blockEntity.isRemoved()) {
                continue;
            }
            requireServerThread(serverWorld);
            if (world.getBlockEntity(blockEntity.getPos()) == blockEntity) {
                track(blockEntity);
                if (handleFor(blockEntity) > 0) {
                    tracked++;
                }
            }
        }
        return tracked;
    }

    /** Reports whether this exact Java object was deferred from pre-capture chunk loading. */
    public static boolean wasPendingStartup(BlockEntity blockEntity) {
        synchronized (PENDING_STARTUP) {
            return PENDING_STARTUP.containsKey(blockEntity);
        }
    }

    private static void untrack(BlockEntity blockEntity) {
        Long handle = HANDLES.get(blockEntity);
        if (handle == null) {
            return;
        }
        releaseObservedJavaBlockEntity(handle);
        HANDLES.remove(blockEntity);
        Location location = LOCATIONS.remove(blockEntity);
        if (location == null) {
            throw new IllegalStateException("Phase 10 tracked BlockEntity lost its location");
        }
        Map<BlockPos, BlockEntity> positions = WORLD_POSITIONS.get(location.world());
        if (positions == null || positions.get(location.position()) != blockEntity) {
            throw new IllegalStateException("Phase 10 tracked BlockEntity lost its world position index");
        }
        positions.remove(location.position());
        if (positions.isEmpty()) {
            WORLD_POSITIONS.remove(location.world());
        }
    }

    private static long observeJavaBlockEntity(BlockEntity blockEntity) {
        Object result = invokeBridge("observeJavaBlockEntity", new Class<?>[] {Object.class}, blockEntity);
        if (!(result instanceof Number number) || number.longValue() < 0) {
            throw new IllegalStateException("Rust returned an invalid Java BlockEntity handle: " + result);
        }
        return number.longValue();
    }

    private static void releaseObservedJavaBlockEntity(long handle) {
        invokeBridge("releaseObservedJavaBlockEntity", new Class<?>[] {long.class}, handle);
    }

    private static void requireServerThread(ServerWorld world) {
        if (!world.getServer().isOnThread()) {
            throw new IllegalStateException("Phase 10 BlockEntity lifecycle escaped the server thread");
        }
    }

    private static boolean invokeBoolean(Object target, String methodName) {
        try {
            return Boolean.TRUE.equals(target.getClass().getMethod(methodName).invoke(target));
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not verify the Minecraft server thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Minecraft server thread check is unavailable", error);
        }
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

    private record Location(World world, BlockPos position) {}
}
