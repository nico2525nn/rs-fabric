package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/** Test-only server-thread probe for one Rust-bound player crossing the three vanilla dimensions. */
final class M3DimensionTravelProbe {
    private static final String SEQUENCE_PROPERTY = "rsfabric.m3.testDimensionTravelSequence";
    private static final String SEQUENCE =
            "minecraft:overworld,minecraft:the_nether,minecraft:the_end";
    private static final String[] DIMENSIONS = {
        M3WorldDimension.OVERWORLD,
        M3WorldDimension.NETHER,
        M3WorldDimension.END,
    };
    private static final long ACKNOWLEDGED_TICKS_BETWEEN_TRAVEL = 20;

    private static Probe activeProbe;

    private M3DimensionTravelProbe() {}

    static void reset() {
        activeProbe = null;
    }

    static void afterAcknowledgedTick(
            MinecraftServer server, long tickSequence, long generation, ServerPlayerEntity player) {
        String configuredSequence = System.getProperty(SEQUENCE_PROPERTY);
        if (configuredSequence == null) {
            return;
        }
        if (!SEQUENCE.equals(configuredSequence)) {
            throw new IllegalStateException("M3 dimension travel probe received an unadmitted dimension sequence");
        }
        if (server == null
                || !server.isOnThread()
                || tickSequence <= 0
                || !Boolean.getBoolean("rsfabric.m3.tickGate")
                || Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")
                || Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            throw new IllegalStateException(
                    "M3 dimension travel probe requires the tick-gated transport-only runtime");
        }
        if (player == null) {
            if (activeProbe != null && !activeProbe.completed) {
                throw new IllegalStateException("M3 dimension travel lost its bound Java player session");
            }
            return;
        }
        if (generation <= 0
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player) {
            throw new IllegalStateException(
                    "M3 dimension travel probe requires one exact live Rust-bound Java player session");
        }

        if (activeProbe == null) {
            String initialDimension = player.getWorld() instanceof ServerWorld world
                    ? M3WorldDimension.id(world)
                    : null;
            if (!DIMENSIONS[0].equals(initialDimension)) {
                throw new IllegalStateException(
                        "M3 dimension travel probe must begin in the Overworld: " + initialDimension);
            }
            activeProbe = new Probe(server, generation, player, tickSequence);
            printStep(0, "none", initialDimension, tickSequence, generation, player);
            return;
        }

        Probe probe = activeProbe;
        validateLiveSession(probe, server, generation, player, tickSequence);
        if (probe.completed || tickSequence - probe.lastTransitionTick < ACKNOWLEDGED_TICKS_BETWEEN_TRAVEL) {
            return;
        }

        int nextIndex = probe.dimensionIndex + 1;
        if (nextIndex >= DIMENSIONS.length) {
            throw new IllegalStateException("M3 dimension travel probe advanced beyond its exact three-step sequence");
        }
        String fromDimension = DIMENSIONS[probe.dimensionIndex];
        String nextDimension = DIMENSIONS[nextIndex];
        ServerWorld nextWorld = M3WorldDimension.resolve(server, nextDimension);
        if (nextWorld == null) {
            throw new IllegalStateException("M3 dimension travel target is unavailable: " + nextDimension);
        }
        BlockPos safePosition = safePosition(nextWorld);
        player.teleport(
                nextWorld,
                safePosition.getX() + 0.5,
                safePosition.getY(),
                safePosition.getZ() + 0.5,
                player.getYaw(),
                player.getPitch());
        if (player.getWorld() != nextWorld
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || player.networkHandler != probe.player.networkHandler) {
            throw new IllegalStateException(
                    "M3 dimension travel did not retain the exact Java player and network session for "
                            + nextDimension);
        }
        probe.dimensionIndex = nextIndex;
        probe.lastTransitionTick = tickSequence;
        printStep(nextIndex, fromDimension, nextDimension, tickSequence, generation, player);
        if (nextIndex == DIMENSIONS.length - 1) {
            probe.completed = true;
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_COMPLETE dimensions=%s transitions=2 "
                            + "same_player_object=true same_network_handler=true same_rust_generation=true "
                            + "generation=%d player_uuid=%s exact_server_player=true%n",
                    SEQUENCE,
                    generation,
                    player.getUuid());
        }
    }

    private static BlockPos safePosition(ServerWorld world) {
        int highestSafeY = world.getTopY() - 8;
        for (int radius = 0; radius <= 8; radius++) {
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) != radius) {
                        continue;
                    }
                    for (int y = highestSafeY; y > world.getBottomY() + 1; y--) {
                        BlockPos floor = new BlockPos(x, y - 1, z);
                        BlockPos feet = new BlockPos(x, y, z);
                        BlockPos head = new BlockPos(x, y + 1, z);
                        var floorState = world.getBlockState(floor);
                        if (floorState.isSolidBlock(world, floor)
                                && floorState.getFluidState().isEmpty()
                                && world.getBlockState(feet).isAir()
                                && world.getBlockState(head).isAir()) {
                            return feet;
                        }
                    }
                }
            }
        }
        throw new IllegalStateException(
                "M3 dimension travel could not find a safe vanilla landing position in "
                        + M3WorldDimension.id(world));
    }

    private static void validateLiveSession(
            Probe probe,
            MinecraftServer server,
            long generation,
            ServerPlayerEntity player,
            long tickSequence) {
        String expectedDimension = DIMENSIONS[probe.dimensionIndex];
        if (server != probe.server
                || generation != probe.generation
                || player != probe.player
                || player.networkHandler != probe.player.networkHandler
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || !(player.getWorld() instanceof ServerWorld world)
                || !expectedDimension.equals(M3WorldDimension.id(world))
                || tickSequence <= probe.lastObservedTick) {
            throw new IllegalStateException(
                    "M3 dimension travel changed the bound server, Java player, Rust generation, or expected dimension");
        }
        probe.lastObservedTick = tickSequence;
    }

    private static void printStep(
            int index,
            String fromDimension,
            String dimension,
            long tickSequence,
            long generation,
            ServerPlayerEntity player) {
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_STEP index=%d from_dimension=%s dimension=%s "
                        + "tick_sequence=%d generation=%d player_uuid=%s exact_server_player=true "
                        + "same_java_player_object=true same_network_handler=true%n",
                index,
                fromDimension,
                dimension,
                tickSequence,
                generation,
                player.getUuid());
    }

    private static final class Probe {
        private final MinecraftServer server;
        private final long generation;
        private final ServerPlayerEntity player;
        private int dimensionIndex;
        private long lastObservedTick;
        private long lastTransitionTick;
        private boolean completed;

        private Probe(MinecraftServer server, long generation, ServerPlayerEntity player, long tickSequence) {
            this.server = server;
            this.generation = generation;
            this.player = player;
            this.lastObservedTick = tickSequence;
            this.lastTransitionTick = tickSequence;
        }
    }
}
