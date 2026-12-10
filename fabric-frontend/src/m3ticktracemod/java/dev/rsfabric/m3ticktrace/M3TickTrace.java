package dev.rsfabric.m3ticktrace;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import dev.rsfabric.m3ticktrace.mixin.AnvilChunkStorageAccessor;
import dev.rsfabric.m3ticktrace.mixin.ChunkManagerAccessor;
import dev.rsfabric.m3ticktrace.mixin.EntityAgeAccessor;
import dev.rsfabric.m3ticktrace.mixin.TicketManagerAccessor;
import dev.rsfabric.m3ticktrace.mixin.ServerWorldPropertiesAccessor;
import net.minecraft.block.Blocks;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ChunkHolder;
import net.minecraft.server.world.ChunkTicket;
import net.minecraft.server.world.ChunkTicketManager;
import net.minecraft.server.world.ChunkTicketType;
import net.minecraft.util.collection.SortedArraySet;
import net.minecraft.server.world.ServerChunkManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Test-only trace of admitted M3 server ticks and the Fabric callbacks around them.
 *
 * <p>Inert unless the fixture directory contains {@value #ENABLE_FILE}. The scenario needs
 * {@value #SCENARIO_FILE} as well. Every output line is
 * {@code RS_FABRIC_M3_TICK_TRACE seq=N kind=K grant=G ...}. {@code seq} is a process-wide counter, and
 * {@code grant} is the admitted tick ordinal, or {@code 0} between admitted ticks. A grant opens when the
 * Fabric START_SERVER_TICK callback fires, which happens only after the M3 tick gate admitted the tick.
 * All state is touched on the Minecraft server thread; methods are synchronized as a guard.
 */
public final class M3TickTrace {
    public static final String ENABLE_FILE = "rs-fabric-m3-tick-trace.enabled";
    public static final String SCENARIO_FILE = "rs-fabric-m3-tick-trace.scenario";
    static final String LINE_PREFIX = "RS_FABRIC_M3_TICK_TRACE ";
    private static final ChunkPos SCENARIO_CHUNK = new ChunkPos(20, 20);

    private static volatile boolean enabled;
    private static volatile boolean scenario;
    private static final AtomicLong SEQUENCE = new AtomicLong();
    private static final Counters COUNTERS = new Counters();
    private static long grantCounter;
    private static long activeGrant;
    private static int headTicks;
    private static String activeWorld = "none";

    private M3TickTrace() {}

    static synchronized void configure(boolean traceEnabled, boolean scenarioEnabled) {
        enabled = traceEnabled;
        scenario = traceEnabled && scenarioEnabled;
        System.out.println("RS_FABRIC_M3_TICK_TRACE_CONFIGURED enabled=" + traceEnabled
                + " scenario=" + scenario);
    }

    public static boolean enabled() {
        return enabled;
    }

    /** Remembers the counter when a server tick begins; grants are numbered from START_SERVER_TICK. */
    public static synchronized void tickHead(int ticks) {
        headTicks = ticks;
    }

    /** Opens the grant at START_SERVER_TICK, after the M3 gate admitted this tick. */
    public static synchronized void startServerTick(MinecraftServer server) {
        if (!enabled) {
            return;
        }
        if (activeGrant != 0) {
            emit("GRANT_OVERLAP", "previous=" + activeGrant);
        }
        grantCounter++;
        activeGrant = grantCounter;
        activeWorld = "none";
        COUNTERS.reset();
        emit("GRANT", "ticks_before=" + headTicks + " dimensions=" + dimensions(server));
        sampleWorlds(server, "GRANT_SAMPLE");
        COUNTERS.startServer++;
        emit("START_SERVER_TICK", "");
    }

    public static synchronized void endServerTick(MinecraftServer server) {
        if (!enabled) {
            return;
        }
        if (activeGrant == 0) {
            // A Fabric END_SERVER_TICK with no admitted grant is a violation; record it so the audit fails.
            emit("END_SERVER_TICK", "");
            return;
        }
        COUNTERS.endServer++;
        emit("END_SERVER_TICK", "");
        sampleWorlds(server, "ACK_SAMPLE");
        emit("GRANT_SUMMARY", COUNTERS.summary());
    }

    /** Closes the grant when the tick method returns; the counter after the body is the acknowledged value. */
    public static synchronized void tickReturn(MinecraftServer server, int ticksAfter) {
        if (!enabled || activeGrant == 0) {
            return;
        }
        emit("ACK_REQUEST", "ticks_after=" + ticksAfter);
        emit("ACK", "ticks_after=" + ticksAfter);
        activeGrant = 0;
        activeWorld = "none";
    }

    public static synchronized void startWorldTick(ServerWorld world) {
        if (!enabled) {
            return;
        }
        String dimension = dimension(world);
        activeWorld = dimension;
        if (activeGrant != 0) {
            COUNTERS.world(dimension)[Counters.START_WORLD] += 1;
        }
        emit("START_WORLD_TICK", "dim=" + dimension + " time=" + worldTime(world));
        scenarioWorldTick(world);
    }

    public static synchronized void endWorldTick(ServerWorld world) {
        if (!enabled) {
            return;
        }
        String dimension = dimension(world);
        if (activeGrant != 0) {
            COUNTERS.world(dimension)[Counters.END_WORLD] += 1;
        }
        emit("END_WORLD_TICK", "dim=" + dimension + " time=" + worldTime(world));
        activeWorld = "none";
    }

    public static synchronized void chunkLoaded(ServerWorld world, WorldChunk chunk) {
        if (!enabled) {
            return;
        }
        COUNTERS.chunkLoads++;
        emit("CHUNK_LOAD", "dim=" + dimension(world) + " chunk=" + chunk.getPos().x + ","
                + chunk.getPos().z + " during_world=" + activeWorld);
    }

    public static synchronized void chunkUnloaded(ServerWorld world, WorldChunk chunk) {
        if (!enabled) {
            return;
        }
        COUNTERS.chunkUnloads++;
        emit("CHUNK_UNLOAD", "dim=" + dimension(world) + " chunk=" + chunk.getPos().x + ","
                + chunk.getPos().z + " during_world=" + activeWorld);
    }

    public static synchronized void entityLoaded(Entity entity, ServerWorld world) {
        if (!enabled || entity instanceof PlayerEntity) {
            return;
        }
        COUNTERS.entityLoads++;
        emit("ENTITY_LOAD", "dim=" + dimension(world) + " uuid=" + entity.getUuid()
                + " type=" + entityType(entity) + " during_world=" + activeWorld);
    }

    public static synchronized void entityUnloaded(Entity entity, ServerWorld world) {
        if (!enabled || entity instanceof PlayerEntity) {
            return;
        }
        COUNTERS.entityUnloads++;
        emit("ENTITY_UNLOAD", "dim=" + dimension(world) + " uuid=" + entity.getUuid()
                + " type=" + entityType(entity) + " during_world=" + activeWorld);
    }

    public static synchronized void playerJoined(ServerPlayerEntity player) {
        if (!enabled) {
            return;
        }
        COUNTERS.joins++;
        emit("PLAYER_JOIN", "uuid=" + player.getUuid() + " dim=" + dimension(player.getWorld()));
    }

    public static synchronized void playerDisconnected(ServerPlayerEntity player) {
        if (!enabled) {
            return;
        }
        COUNTERS.disconnects++;
        emit("PLAYER_DISCONNECT", "uuid=" + player.getUuid());
    }

    public static synchronized void playerChangedWorld(
            ServerPlayerEntity player, ServerWorld origin, ServerWorld destination) {
        if (!enabled) {
            return;
        }
        COUNTERS.worldChanges++;
        emit("PLAYER_WORLD_CHANGE", "uuid=" + player.getUuid() + " from=" + dimension(origin)
                + " to=" + dimension(destination));
    }

    /** Wraps a scheduler callback without changing the position or object it receives. */
    public static BiConsumer<Object, Object> countingScheduledTicker(
            BiConsumer<Object, Object> ticker, boolean fluid) {
        if (!enabled) {
            return ticker;
        }
        return (position, object) -> {
            countScheduledTick(fluid);
            ticker.accept(position, object);
        };
    }

    static synchronized void countScheduledTick(boolean fluid) {
        if (!enabled || "none".equals(activeWorld)) {
            return;
        }
        COUNTERS.world(activeWorld)[fluid ? Counters.SCHEDULED_FLUID : Counters.SCHEDULED_BLOCK] += 1;
    }

    public static synchronized void countEntityTick() {
        if (!enabled || "none".equals(activeWorld)) {
            return;
        }
        COUNTERS.world(activeWorld)[Counters.ENTITY_TICKS] += 1;
    }

    public static synchronized void countRandomTickChunk() {
        if (!enabled || "none".equals(activeWorld)) {
            return;
        }
        COUNTERS.world(activeWorld)[Counters.RANDOM_CHUNKS] += 1;
    }

    public static synchronized void countBlockEntityPass() {
        if (!enabled || "none".equals(activeWorld)) {
            return;
        }
        COUNTERS.world(activeWorld)[Counters.BLOCK_ENTITY_PASSES] += 1;
    }

    /** The fixed live scenario, applied on the Overworld at chosen admitted ticks. */
    private static void scenarioWorldTick(ServerWorld world) {
        if (!scenario || activeGrant == 0 || !World.OVERWORLD.equals(world.getRegistryKey())) {
            return;
        }
        long grant = activeGrant;
        try {
            if (grant == 59 || grant == 60 || grant == 61 || grant == 299 || grant == 300 || grant == 301
                    || grant == 330 || grant == 419 || grant == 420 || grant == 421 || grant == 1000
                    || grant == 3000 || grant == 5000) {
                logScenarioChunk(world, grant);
            }
            if (grant == 40) {
                world.setBlockState(new BlockPos(100, -60, 102), Blocks.GLASS.getDefaultState());
                world.setBlockState(new BlockPos(101, -60, 102), Blocks.GLASS.getDefaultState());
                world.setBlockState(new BlockPos(95, -60, 95), Blocks.FURNACE.getDefaultState());
                world.setBlockState(new BlockPos(95, -60, 97), Blocks.HOPPER.getDefaultState());
                world.setBlockState(new BlockPos(90, -60, 90), Blocks.WATER.getDefaultState());
                // Falling sand schedules block ticks when placed above air, giving the block-tick counter a real source.
                world.setBlockState(new BlockPos(92, -50, 92), Blocks.SAND.getDefaultState());
                Entity cow = EntityType.COW.create(world);
                if (cow != null) {
                    cow.refreshPositionAndAngles(97.5, -60.0, 95.5, 0.0F, 0.0F);
                    world.spawnEntity(cow);
                }
                world.spawnEntity(new ItemEntity(world, 96.5, -59.0, 98.5, new ItemStack(Items.STONE)));
                emit("SCENARIO_STEP", "step=blocks_entities_fluid");
            } else if (grant == 60) {
                chunkManager(world).addTicket(ChunkTicketType.FORCED, SCENARIO_CHUNK, 1, SCENARIO_CHUNK);
                emit("SCENARIO_STEP", "step=chunk_ticket_add");
            } else if (grant == 300) {
                chunkManager(world).removeTicket(ChunkTicketType.FORCED, SCENARIO_CHUNK, 1, SCENARIO_CHUNK);
                emit("SCENARIO_STEP", "step=chunk_ticket_remove");
            } else if (grant == 420) {
                chunkManager(world).addTicket(ChunkTicketType.FORCED, SCENARIO_CHUNK, 1, SCENARIO_CHUNK);
                emit("SCENARIO_STEP", "step=chunk_ticket_readd");
            }
        } catch (RuntimeException error) {
            emit("SCENARIO_FAILED", "step=grant_" + grant + " error=" + error.getClass().getName());
        }
    }

    /** Diagnostic only: vanilla tickets at the scenario chunk and its holder, outside the trace kinds. */
    private static void logScenarioChunk(ServerWorld world, long grant) {
        ServerChunkManager manager = world.getChunkManager();
        ChunkTicketManager tickets = ((ChunkManagerAccessor) (Object) manager).rsfabric$getTicketManager();
        long key = SCENARIO_CHUNK.toLong();
        SortedArraySet<ChunkTicket<?>> set = ((TicketManagerAccessor) (Object) tickets)
                .rsfabric$getTicketsByPosition().get(key);
        StringBuilder list = new StringBuilder();
        if (set != null) {
            for (ChunkTicket<?> ticket : set) {
                list.append(list.length() == 0 ? "" : "|").append(ticket);
            }
        }
        ChunkHolder holder = ((AnvilChunkStorageAccessor) (Object) manager.threadedAnvilChunkStorage)
                .rsfabric$getChunkHolder(key);
        System.out.println("RS_FABRIC_M3_SCENARIO_CHUNK_STATE grant=" + grant
                + " tickets=[" + list + "] holder="
                + (holder == null ? "absent"
                        : "level=" + holder.getLevel() + " type=" + holder.getLevelType()
                                + " loaded=" + (holder.getWorldChunk() != null))
                + " isChunkLoaded=" + world.isChunkLoaded(SCENARIO_CHUNK.x, SCENARIO_CHUNK.z));
    }

    private static ServerChunkManager chunkManager(ServerWorld world) {
        return world.getChunkManager();
    }

    static String formatLine(long sequence, String kind, long grant, String fields) {
        return LINE_PREFIX + "seq=" + sequence + " kind=" + kind + " grant=" + grant
                + (fields.isEmpty() ? "" : " " + fields);
    }

    private static void emit(String kind, String fields) {
        System.out.println(formatLine(SEQUENCE.incrementAndGet(), kind, activeGrant, fields));
    }

    private static void sampleWorlds(MinecraftServer server, String kind) {
        for (ServerWorld world : server.getWorlds()) {
            String dimension = dimension(world);
            emit(kind, "dim=" + dimension + " time=" + worldTime(world));
            for (Entity entity : world.iterateEntities()) {
                if (entity instanceof PlayerEntity) {
                    continue;
                }
                int age = ((EntityAgeAccessor) (Object) entity).rsfabric$getAge();
                emit("ENTITY_AGE", "dim=" + dimension + " uuid=" + entity.getUuid() + " age=" + age
                        + " sample=" + kind);
            }
        }
    }

    private static String dimensions(MinecraftServer server) {
        StringBuilder builder = new StringBuilder();
        for (ServerWorld world : server.getWorlds()) {
            if (builder.length() > 0) {
                builder.append('|');
            }
            builder.append(dimension(world));
        }
        return builder.toString();
    }

    private static String dimension(World world) {
        return world.getRegistryKey().getValue().toString();
    }

    private static String entityType(Entity entity) {
        return Registries.ENTITY_TYPE.getId(entity.getType()).toString();
    }

    private static long worldTime(ServerWorld world) {
        return ((ServerWorldPropertiesAccessor) (Object) world).rsfabric$getWorldProperties().getTime();
    }

    /** Per-grant counters. Each dimension row is keyed by its registry id and emitted in sorted order. */
    static final class Counters {
        static final int START_WORLD = 0;
        static final int END_WORLD = 1;
        static final int SCHEDULED_BLOCK = 2;
        static final int SCHEDULED_FLUID = 3;
        static final int RANDOM_CHUNKS = 4;
        static final int BLOCK_ENTITY_PASSES = 5;
        static final int ENTITY_TICKS = 6;
        static final int WIDTH = 7;

        final Map<String, long[]> worlds = new TreeMap<>();
        long startServer;
        long endServer;
        long chunkLoads;
        long chunkUnloads;
        long entityLoads;
        long entityUnloads;
        long joins;
        long disconnects;
        long worldChanges;

        long[] world(String dimension) {
            return worlds.computeIfAbsent(dimension, ignored -> new long[WIDTH]);
        }

        void reset() {
            worlds.clear();
            startServer = 0;
            endServer = 0;
            chunkLoads = 0;
            chunkUnloads = 0;
            entityLoads = 0;
            entityUnloads = 0;
            joins = 0;
            disconnects = 0;
            worldChanges = 0;
        }

        String summary() {
            StringBuilder builder = new StringBuilder();
            builder.append("start_server=").append(startServer)
                    .append(" end_server=").append(endServer)
                    .append(" chunk_loads=").append(chunkLoads)
                    .append(" chunk_unloads=").append(chunkUnloads)
                    .append(" entity_loads=").append(entityLoads)
                    .append(" entity_unloads=").append(entityUnloads)
                    .append(" joins=").append(joins)
                    .append(" disconnects=").append(disconnects)
                    .append(" world_changes=").append(worldChanges)
                    .append(" worlds=");
            boolean first = true;
            for (Map.Entry<String, long[]> entry : worlds.entrySet()) {
                if (!first) {
                    builder.append('|');
                }
                first = false;
                long[] row = entry.getValue();
                builder.append(entry.getKey())
                        .append(':').append("start=").append(row[START_WORLD])
                        .append(",end=").append(row[END_WORLD])
                        .append(",scheduled_block=").append(row[SCHEDULED_BLOCK])
                        .append(",scheduled_fluid=").append(row[SCHEDULED_FLUID])
                        .append(",random_chunks=").append(row[RANDOM_CHUNKS])
                        .append(",block_entity_passes=").append(row[BLOCK_ENTITY_PASSES])
                        .append(",entity_ticks=").append(row[ENTITY_TICKS]);
            }
            return builder.toString();
        }
    }
}
