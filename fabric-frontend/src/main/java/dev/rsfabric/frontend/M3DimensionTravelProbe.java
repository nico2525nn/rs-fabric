package dev.rsfabric.frontend;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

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

    private static final String PLAYER_ACTION_TRANSACTION_PROPERTY =
            "rsfabric.m3.playerActionTransactionProbe";
    private static final String PLAYER_ACTION_DURABLE_COMMIT_PROPERTY =
            "rsfabric.m3.playerActionDurableCommit";
    private static final String PLAYER_ACTION_DIMENSION_PROPERTY = "rsfabric.m3.playerActionDimension";
    private static final String PLAYER_ACTION_DIMENSION_SEQUENCE_PROPERTY =
            "rsfabric.m3.testPlayerActionDimensionSequence";
    private static final String PLAYER_ACTION_DIMENSION_SEQUENCE =
            "minecraft:the_nether,minecraft:the_end";
    private static final String[] PLAYER_ACTION_DIMENSIONS = {
        M3WorldDimension.NETHER,
        M3WorldDimension.END,
    };
    private static final BlockPos PLAYER_ACTION_POSITION = new BlockPos(100, 100, 0);

    private static Probe activeProbe;
    private static final Map<String, List<ActivityInterval>> activeWorldTickIntervals = new TreeMap<>();
    private static final Map<String, Long> openActiveWorldIntervals = new TreeMap<>();
    private static MinecraftServer activityServer;
    private static long lastActivitySampledTick;

    private M3DimensionTravelProbe() {}

    static void reset() {
        activeProbe = null;
        activeWorldTickIntervals.clear();
        openActiveWorldIntervals.clear();
        activityServer = null;
        lastActivitySampledTick = 0;
        M3DimensionScopedRecoveryProbe.reset();
    }

    static void reportWorldActivityAtStop(MinecraftServer server) {
        if (System.getProperty(SEQUENCE_PROPERTY) == null) {
            return;
        }
        if (server == null || activityServer != server || lastActivitySampledTick <= 0
                || activeWorldTickIntervals.isEmpty()
                || !activeWorldTickIntervals.keySet().containsAll(openActiveWorldIntervals.keySet())) {
            throw new IllegalStateException(
                    "M3 dimension travel did not capture exact loaded-world idle-timeout activity");
        }
        String activityRanges = encodeActivityRanges();
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_WORLD_ACTIVITY sampled_ticks=%d dimensions=%d "
                        + "activity_ranges=%s%n",
                lastActivitySampledTick,
                activeWorldTickIntervals.size(),
                activityRanges);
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
                || !isTransportOnlyOrDurableEndActionProfile()) {
            throw new IllegalStateException(
                    "M3 dimension travel probe requires its exact tick-gated transport-only or durable End-action profile");
        }
        recordWorldActivity(server, tickSequence);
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
            if (isDurableEndActionProfile()) {
                M3DimensionScopedRecoveryProbe.captureOtherDimensionBaseline(server);
            }
            activeProbe = new Probe(server, generation, player, tickSequence);
            printStep(0, "none", initialDimension, tickSequence, generation, player);
            if (isDurableEndActionProfile()) {
                System.out.printf(
                        "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PROFILE "
                                + "action_dimension=%s durable_action_after_travel=true "
                                + "transaction_probe=true durable_commit=true generation=%d player_uuid=%s%n",
                        M3WorldDimension.END,
                        generation,
                        player.getUuid());
            }
            return;
        }

        Probe probe = activeProbe;
        validateLiveSession(probe, server, generation, player, tickSequence);
        if (probe.completed || tickSequence - probe.lastTransitionTick < ACKNOWLEDGED_TICKS_BETWEEN_TRAVEL) {
            return;
        }

        int nextIndex = probe.dimensionIndex + 1;
        if (isDurableDimensionActionSequenceProfile()
                && probe.dimensionIndex == 1
                && probe.durableDimensionActionReceipts != 1) {
            return;
        }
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

    static void afterPostCommitTick(
            MinecraftServer server, long tickSequence, long generation, ServerPlayerEntity player) {
        if (isDurableDimensionActionSequenceProfile()) {
            prepareNextDimensionAction(server, tickSequence, generation, player);
            return;
        }
        if (!isDurableEndActionProfile()) {
            return;
        }
        Probe probe = activeProbe;
        if (probe == null || !probe.completed || probe.durableEndActionPrepared) {
            return;
        }
        if (server == null
                || !server.isOnThread()
                || tickSequence != probe.lastObservedTick
                || server != probe.server
                || generation != probe.generation
                || player != probe.player
                || player.networkHandler != probe.player.networkHandler
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || !(player.getWorld() instanceof ServerWorld world)
                || !M3WorldDimension.END.equals(M3WorldDimension.id(world))) {
            throw new IllegalStateException(
                    "M3 durable End action preparation lost the exact post-commit player session");
        }
        M3TickTransactionApplier.preparePlayerInteractionTarget(server, player);
        probe.durableEndActionPrepared = true;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
                        + "action_dimension=%s after_travel_complete=true after_tick_commit=true "
                        + "generation=%d player_uuid=%s%n",
                M3WorldDimension.END,
                generation,
                player.getUuid());
    }

    private static void prepareNextDimensionAction(
            MinecraftServer server, long tickSequence, long generation, ServerPlayerEntity player) {
        Probe probe = activeProbe;
        int receiptCount = probe == null ? -1 : probe.durableDimensionActionReceipts;
        if (probe == null || receiptCount >= PLAYER_ACTION_DIMENSIONS.length
                || probe.dimensionIndex != receiptCount + 1
                || probe.durableDimensionActionPreparedForReceipt == receiptCount) {
            return;
        }
        String expectedDimension = PLAYER_ACTION_DIMENSIONS[receiptCount];
        if (server == null
                || !server.isOnThread()
                || tickSequence != probe.lastObservedTick
                || server != probe.server
                || generation != probe.generation
                || player != probe.player
                || player.networkHandler != probe.player.networkHandler
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || !(player.getWorld() instanceof ServerWorld world)
                || !expectedDimension.equals(M3WorldDimension.id(world))
                || !expectedDimension.equals(System.getProperty(PLAYER_ACTION_DIMENSION_PROPERTY))) {
            throw new IllegalStateException(
                    "M3 dimension-action preparation lost the exact post-commit player session or expected dimension");
        }
        M3TickTransactionApplier.preparePlayerInteractionTarget(server, player);
        probe.durableDimensionActionPreparedForReceipt = receiptCount;
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_PREPARED "
                        + "action_dimension=%s position=%d,%d,%d action_index=%d after_tick_commit=true "
                        + "generation=%d player_uuid=%s%n",
                expectedDimension,
                PLAYER_ACTION_POSITION.getX(),
                PLAYER_ACTION_POSITION.getY(),
                PLAYER_ACTION_POSITION.getZ(),
                receiptCount + 1,
                generation,
                player.getUuid());
    }

    /** Advances the narrowly admitted two-dimension fixture after an exact durable Rust receipt. */
    static void afterDurablePlayerActionReceipt(
            MinecraftServer server,
            M3WorldCommitPersistentState.Snapshot receipt,
            M3PlayerActionTransaction transaction) {
        if (!isDurableDimensionActionSequenceProfile()) {
            return;
        }
        Probe probe = activeProbe;
        int receiptIndex = probe == null ? -1 : probe.durableDimensionActionReceipts;
        String expectedDimension = receiptIndex >= 0 && receiptIndex < PLAYER_ACTION_DIMENSIONS.length
                ? PLAYER_ACTION_DIMENSIONS[receiptIndex]
                : null;
        if (probe == null
                || receipt == null
                || transaction == null
                || expectedDimension == null
                || server == null
                || !server.isOnThread()
                || server != probe.server
                || probe.generation != transaction.sessionGeneration()
                || probe.durableDimensionActionPreparedForReceipt != receiptIndex
                || transaction.operationSequence() != receiptIndex + 1
                || !transaction.playerUuid().equals(probe.player.getUuid())
                || probe.player.networkHandler == null
                || server.getPlayerManager().getPlayer(probe.player.getUuid()) != probe.player
                || !(probe.player.getWorld() instanceof ServerWorld world)
                || !expectedDimension.equals(M3WorldDimension.id(world))
                || !matchesDurableDimensionActionReceipt(receiptIndex, receipt, transaction)
                || (probe.durableDimensionActionWorldId != null
                        && !probe.durableDimensionActionWorldId.equals(receipt.worldId()))) {
            throw new IllegalStateException(
                    "M3 dimension-action receipt does not match the exact ordered dimension/coordinate mutation: "
                            + describeDimensionActionReceipt(receiptIndex, expectedDimension, receipt, transaction));
        }
        probe.durableDimensionActionWorldId = receipt.worldId();
        probe.durableDimensionActionReceipts++;
        probe.durableDimensionActionPreparedForReceipt = -1;
        if (receiptIndex == 0) {
            System.setProperty(PLAYER_ACTION_DIMENSION_PROPERTY, M3WorldDimension.END);
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTION_RECEIPT dimension=%s position=%d,%d,%d "
                        + "revision=%d receipt_count=%d same_world=true rust_receipt=true%n",
                expectedDimension,
                PLAYER_ACTION_POSITION.getX(),
                PLAYER_ACTION_POSITION.getY(),
                PLAYER_ACTION_POSITION.getZ(),
                receipt.revision(),
                probe.durableDimensionActionReceipts);
        if (probe.durableDimensionActionReceipts == PLAYER_ACTION_DIMENSIONS.length) {
            probe.completed = true;
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_DURABLE_ACTIONS_COMPLETE "
                            + "dimensions=%s position=%d,%d,%d receipts=2 revisions=1,2 same_world=true "
                            + "same_player_object=true same_network_handler=true same_rust_generation=true%n",
                    PLAYER_ACTION_DIMENSION_SEQUENCE,
                    PLAYER_ACTION_POSITION.getX(),
                    PLAYER_ACTION_POSITION.getY(),
                    PLAYER_ACTION_POSITION.getZ());
        }
    }

    static boolean matchesDurableDimensionActionReceipt(
            int receiptIndex,
            M3WorldCommitPersistentState.Snapshot receipt,
            M3PlayerActionTransaction transaction) {
        if (receiptIndex < 0
                || receiptIndex >= PLAYER_ACTION_DIMENSIONS.length
                || receipt == null
                || transaction == null) {
            return false;
        }
        String expectedDimension = PLAYER_ACTION_DIMENSIONS[receiptIndex];
        long expectedRevision = receiptIndex + 1L;
        // Snapshot.idempotencyKey is the tick key. The player's action key is a separate identity;
        // M3PlayerSessionBridge validates the exact candidate and its transaction before this hook.
        return receipt.worldId().equals(transaction.worldId())
                && receipt.epoch().equals(transaction.epoch())
                && receipt.revision() == expectedRevision
                && receipt.dimension().equals(expectedDimension)
                && receipt.x() == PLAYER_ACTION_POSITION.getX()
                && receipt.y() == PLAYER_ACTION_POSITION.getY()
                && receipt.z() == PLAYER_ACTION_POSITION.getZ()
                && "minecraft:glass".equals(receipt.beforeBlockId())
                && receipt.beforeBlockStateId() == 519
                && "minecraft:air".equals(receipt.afterBlockId())
                && receipt.afterBlockStateId() == 0
                && transaction.operationSequence() == expectedRevision
                && "stop".equals(transaction.phase())
                && transaction.dimension().equals(expectedDimension)
                && transaction.x() == PLAYER_ACTION_POSITION.getX()
                && transaction.y() == PLAYER_ACTION_POSITION.getY()
                && transaction.z() == PLAYER_ACTION_POSITION.getZ()
                && "minecraft:glass".equals(transaction.expectedBlock())
                && "minecraft:air".equals(transaction.resultBlock());
    }

    private static String describeDimensionActionReceipt(
            int receiptIndex,
            String expectedDimension,
            M3WorldCommitPersistentState.Snapshot receipt,
            M3PlayerActionTransaction transaction) {
        String receiptDescription = receipt == null
                ? "null"
                : "world_id=" + receipt.worldId() + ",epoch=" + receipt.epoch() + ",tick_key="
                        + receipt.idempotencyKey() + ",revision=" + receipt.revision() + ",dimension="
                        + receipt.dimension() + ",position=" + receipt.x() + "," + receipt.y() + "," + receipt.z()
                        + ",before=" + receipt.beforeBlockId() + ":" + receipt.beforeBlockStateId() + ",after="
                        + receipt.afterBlockId() + ":" + receipt.afterBlockStateId();
        String transactionDescription = transaction == null
                ? "null"
                : "world_id=" + transaction.worldId() + ",epoch=" + transaction.epoch() + ",action_key="
                        + transaction.idempotencyKey() + ",operation_sequence=" + transaction.operationSequence()
                        + ",dimension=" + transaction.dimension() + ",position=" + transaction.x() + ","
                        + transaction.y() + "," + transaction.z() + ",phase=" + transaction.phase()
                        + ",before=" + transaction.expectedBlock() + ",after=" + transaction.resultBlock();
        return "index=" + receiptIndex + ",expected_dimension=" + expectedDimension + ",receipt={"
                + receiptDescription + "},transaction={" + transactionDescription + "}";
    }

    /**
     * Holds action-profile setup in the Overworld and Nether until this probe has carried the exact
     * Rust-bound player session to the End. This keeps the transaction bound to the player's live
     * dimension instead of teleporting around the travel proof at startup.
     */
    static boolean deferPlayerActionPreparationUntilEnd(
            ServerPlayerEntity player, String actionDimension) {
        if (isDurableDimensionActionSequenceProfile() && player != null) {
            int receiptCount = activeProbe == null ? 0 : activeProbe.durableDimensionActionReceipts;
            if (receiptCount >= PLAYER_ACTION_DIMENSIONS.length) {
                throw new IllegalStateException("M3 dimension-action preparation ran after its exact receipt sequence");
            }
            String expectedDimension = PLAYER_ACTION_DIMENSIONS[receiptCount];
            if (!expectedDimension.equals(actionDimension)) {
                throw new IllegalStateException(
                        "M3 dimension-action profile changed its admitted action dimension out of order");
            }
            return !(player.getWorld() instanceof ServerWorld world)
                    || !expectedDimension.equals(M3WorldDimension.id(world));
        }
        if (!isDurableEndActionProfile() || player == null) {
            return false;
        }
        if (!M3WorldDimension.END.equals(actionDimension)) {
            throw new IllegalStateException("M3 dimension-travel durable action must target the End");
        }
        return !(player.getWorld() instanceof ServerWorld world)
                || !M3WorldDimension.END.equals(M3WorldDimension.id(world));
    }

    private static boolean isTransportOnlyOrDurableEndActionProfile() {
        boolean transactionEnabled = Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY);
        boolean durableCommitEnabled = Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY);
        return (!transactionEnabled && !durableCommitEnabled)
                || (transactionEnabled
                        && durableCommitEnabled
                        && (isDurableEndActionProfile() || isDurableDimensionActionSequenceProfile()));
    }

    static boolean isDurableDimensionActionSequenceProfile() {
        String configuredActionDimension = System.getProperty(PLAYER_ACTION_DIMENSION_PROPERTY);
        return Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY)
                && Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                && PLAYER_ACTION_DIMENSION_SEQUENCE.equals(System.getProperty(PLAYER_ACTION_DIMENSION_SEQUENCE_PROPERTY))
                && SEQUENCE.equals(System.getProperty(SEQUENCE_PROPERTY))
                && (M3WorldDimension.NETHER.equals(configuredActionDimension)
                        || M3WorldDimension.END.equals(configuredActionDimension));
    }

    static boolean isDurableEndActionProfile() {
        return Boolean.getBoolean(PLAYER_ACTION_TRANSACTION_PROPERTY)
                && Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_PROPERTY)
                && System.getProperty(PLAYER_ACTION_DIMENSION_SEQUENCE_PROPERTY) == null
                && M3WorldDimension.END.equals(System.getProperty(PLAYER_ACTION_DIMENSION_PROPERTY))
                && SEQUENCE.equals(System.getProperty(SEQUENCE_PROPERTY));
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

    private static void recordWorldActivity(MinecraftServer server, long tickSequence) {
        if ((activityServer != null && activityServer != server)
                || (lastActivitySampledTick == 0 && tickSequence != 1)
                || (lastActivitySampledTick != 0 && tickSequence != lastActivitySampledTick + 1)) {
            throw new IllegalStateException(
                    "M3 dimension travel world-activity samples changed server or skipped an acknowledged tick");
        }
        activityServer = server;
        for (ServerWorld world : server.getWorlds()) {
            String dimension = M3WorldDimension.id(world);
            if (dimension == null || dimension.isBlank()) {
                throw new IllegalStateException("M3 dimension travel sampled an unidentified ServerWorld");
            }
            activeWorldTickIntervals.computeIfAbsent(dimension, ignored -> new ArrayList<>());
            boolean active = !world.getPlayers().isEmpty() || !world.getForcedChunks().isEmpty();
            if (active) {
                openActiveWorldIntervals.putIfAbsent(dimension, tickSequence);
            } else {
                Long startTick = openActiveWorldIntervals.remove(dimension);
                if (startTick != null) {
                    activeWorldTickIntervals.get(dimension)
                            .add(new ActivityInterval(startTick, tickSequence - 1));
                }
            }
        }
        lastActivitySampledTick = tickSequence;
    }

    private static String encodeActivityRanges() {
        return activeWorldTickIntervals.entrySet().stream()
                .map(entry -> {
                    List<ActivityInterval> intervals = new ArrayList<>(entry.getValue());
                    Long openStart = openActiveWorldIntervals.get(entry.getKey());
                    if (openStart != null) {
                        intervals.add(new ActivityInterval(openStart, lastActivitySampledTick));
                    }
                    String encoded = intervals.isEmpty()
                            ? "none"
                            : intervals.stream()
                                    .map(interval -> interval.startTick() + "-" + interval.endTick())
                                    .collect(java.util.stream.Collectors.joining(","));
                    return entry.getKey() + "=" + encoded;
                })
                .collect(java.util.stream.Collectors.joining("|"));
    }

    private record ActivityInterval(long startTick, long endTick) {}

    private static final class Probe {
        private final MinecraftServer server;
        private final long generation;
        private final ServerPlayerEntity player;
        private int dimensionIndex;
        private long lastObservedTick;
        private long lastTransitionTick;
        private boolean completed;
        private boolean durableEndActionPrepared;
        private int durableDimensionActionReceipts;
        private int durableDimensionActionPreparedForReceipt = -1;
        private java.util.UUID durableDimensionActionWorldId;

        private Probe(MinecraftServer server, long generation, ServerPlayerEntity player, long tickSequence) {
            this.server = server;
            this.generation = generation;
            this.player = player;
            this.lastObservedTick = tickSequence;
            this.lastTransitionTick = tickSequence;
        }
    }
}
