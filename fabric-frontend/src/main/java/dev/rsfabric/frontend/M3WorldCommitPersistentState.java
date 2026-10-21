package dev.rsfabric.frontend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import net.minecraft.block.Block;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.PersistentState;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.registry.Registries;

/** Java persistence participant for the bounded M3 marker commit fixture. */
public final class M3WorldCommitPersistentState extends PersistentState {
    static final String DATA_ID = "rsfabric_m3_world_commit";
    private static final String SCHEMA_KEY = "schema";
    private static final String RECEIPT_KEY = "receipt";
    private static final int SCHEMA_VERSION = 1;
    private static final int MAX_ENCODED_RECEIPT_BYTES = 4096;
    private static final int MAX_HORIZONTAL_COORDINATE = 29_999_984;

    record Snapshot(
            UUID worldId,
            UUID epoch,
            UUID idempotencyKey,
            long sequence,
            long revision,
            String dimension,
            int x,
            int y,
            int z,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId,
            String digest) {
        Snapshot {
            if (worldId == null || worldId.equals(new UUID(0, 0))
                    || epoch == null || epoch.equals(new UUID(0, 0))
                    || idempotencyKey == null || idempotencyKey.equals(new UUID(0, 0))
                    || sequence <= 0 || revision <= 0
                    || !validResourceId(dimension)
                    || !validResourceId(beforeBlockId)
                    || !validResourceId(afterBlockId)
                    || !validPosition(x, y, z)
                    || !validBlockStateId(beforeBlockStateId)
                    || !validBlockStateId(afterBlockStateId)) {
                throw new IllegalArgumentException("M3 persisted commit snapshot contains an invalid field");
            }
            String expected = sha256(payload(
                    worldId,
                    epoch,
                    idempotencyKey,
                    sequence,
                    revision,
                    dimension,
                    x,
                    y,
                    z,
                    beforeBlockId,
                    beforeBlockStateId,
                    afterBlockId,
                    afterBlockStateId));
            if (!expected.equals(digest)) {
                throw new IllegalArgumentException("M3 persisted commit snapshot checksum does not match");
            }
        }

        static Snapshot create(
                UUID worldId,
                UUID epoch,
                UUID idempotencyKey,
                long sequence,
                long revision,
                String dimension,
                int x,
                int y,
                int z,
                String beforeBlockId,
                int beforeBlockStateId,
                String afterBlockId,
                int afterBlockStateId) {
            String digest = sha256(payload(
                    worldId,
                    epoch,
                    idempotencyKey,
                    sequence,
                    revision,
                    dimension,
                    x,
                    y,
                    z,
                    beforeBlockId,
                    beforeBlockStateId,
                    afterBlockId,
                    afterBlockStateId));
            return new Snapshot(
                    worldId,
                    epoch,
                    idempotencyKey,
                    sequence,
                    revision,
                    dimension,
                    x,
                    y,
                    z,
                    beforeBlockId,
                    beforeBlockStateId,
                    afterBlockId,
                    afterBlockStateId,
                    digest);
        }

        String encode() {
            return payload(
                            worldId,
                            epoch,
                            idempotencyKey,
                            sequence,
                            revision,
                            dimension,
                            x,
                            y,
                            z,
                            beforeBlockId,
                            beforeBlockStateId,
                            afterBlockId,
                            afterBlockStateId)
                    + "|"
                    + digest;
        }

        static Snapshot decode(String encoded) {
            if (encoded == null
                    || encoded.isEmpty()
                    || encoded.length() > MAX_ENCODED_RECEIPT_BYTES
                    || !StandardCharsets.US_ASCII.newEncoder().canEncode(encoded)) {
                throw new IllegalArgumentException("M3 persisted commit snapshot is empty, oversized, or non-ASCII");
            }
            String[] fields = encoded.split("\\|", -1);
            if (fields.length != 16 || !"RSFCP".equals(fields[0]) || !"1".equals(fields[1])) {
                throw new IllegalArgumentException("M3 persisted commit snapshot has an unsupported header");
            }
            Snapshot snapshot = new Snapshot(
                    parseUuid(fields[2], "world ID"),
                    parseUuid(fields[3], "epoch"),
                    parseUuid(fields[4], "idempotency key"),
                    parsePositiveLong(fields[5], "sequence"),
                    parsePositiveLong(fields[6], "revision"),
                    fields[7],
                    parseInt(fields[8], "x"),
                    parseInt(fields[9], "y"),
                    parseInt(fields[10], "z"),
                    fields[11],
                    parseInt(fields[12], "before state ID"),
                    fields[13],
                    parseInt(fields[14], "after state ID"),
                    fields[15]);
            if (!snapshot.encode().equals(encoded)) {
                throw new IllegalArgumentException("M3 persisted commit snapshot is not canonical");
            }
            return snapshot;
        }

        private static String payload(
                UUID worldId,
                UUID epoch,
                UUID idempotencyKey,
                long sequence,
                long revision,
                String dimension,
                int x,
                int y,
                int z,
                String beforeBlockId,
                int beforeBlockStateId,
                String afterBlockId,
                int afterBlockStateId) {
            return "RSFCP|1|" + worldId + "|" + epoch + "|" + idempotencyKey + "|" + sequence + "|"
                    + revision + "|" + dimension + "|" + x + "|" + y + "|" + z + "|" + beforeBlockId + "|"
                    + beforeBlockStateId + "|" + afterBlockId + "|" + afterBlockStateId;
        }
    }

    private String encodedReceipt = "";

    private M3WorldCommitPersistentState() {}

    private M3WorldCommitPersistentState(String encodedReceipt) {
        if (!encodedReceipt.isEmpty()) {
            Snapshot.decode(encodedReceipt);
        }
        this.encodedReceipt = encodedReceipt;
    }

    static Snapshot stageAppliedCommit(
            MinecraftServer server,
            M3TickTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        requireServerThread(server, "stage an M3 applied commit");
        M3WorldCommitPersistentState state = state(server);
        Snapshot previous = state.snapshot();
        long expectedRevision = previous == null ? 1 : Math.addExact(previous.revision(), 1);
        if ((previous != null && !previous.worldId().equals(transaction.worldId()))
                || transaction.revision() != expectedRevision) {
            throw new IllegalStateException("M3 applied commit does not extend the persisted world revision");
        }
        Snapshot snapshot = Snapshot.create(
                transaction.worldId(),
                transaction.epoch(),
                transaction.idempotencyKey(),
                transaction.sequence(),
                transaction.revision(),
                transaction.dimension(),
                transaction.x(),
                transaction.y(),
                transaction.z(),
                beforeBlockId,
                beforeBlockStateId,
                afterBlockId,
                afterBlockStateId);
        state.encodedReceipt = snapshot.encode();
        state.markDirty();
        return snapshot;
    }

    /** Restores the monotonic Rust revision only after the saved live block agrees with its checksum. */
    static void restoreBaseline(MinecraftServer server, BlockPos expectedMarkerPosition) {
        requireServerThread(server, "restore an M3 commit baseline");
        Snapshot snapshot = state(server).snapshot();
        if (snapshot == null) {
            return;
        }
        requireLiveWorldMatches(server, expectedMarkerPosition, snapshot);
        boolean restored = Boolean.TRUE.equals(invokeBridge(
                "restoreM3WorldCommitBaseline", new Class<?>[] {Object.class, String.class}, server, snapshot.encode()));
        if (!restored) {
            throw new IllegalStateException("Rust rejected the checksummed M3 world commit baseline");
        }
        System.out.printf(
                "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id=%s sequence=%d revision=%d "
                        + "dimension=%s position=%d,%d,%d after=%s after_state_id=%d digest=%s%n",
                snapshot.worldId(),
                snapshot.sequence(),
                snapshot.revision(),
                snapshot.dimension(),
                snapshot.x(),
                snapshot.y(),
                snapshot.z(),
                snapshot.afterBlockId(),
                snapshot.afterBlockStateId(),
                snapshot.digest());
    }

    /** Called only after a successful flush save; readback and the exact dirty-chunk guard gate durability. */
    public static void acknowledgeAfterSuccessfulFlush(MinecraftServer server) {
        requireServerThread(server, "acknowledge an M3 durable commit");
        Snapshot expected = state(server).snapshot();
        if (expected == null) {
            return;
        }
        ServerWorld world = server.getOverworld();
        if (world == null || !"minecraft:overworld".equals(expected.dimension())) {
            throw new IllegalStateException("M3 commit participant has no matching overworld");
        }
        BlockPos position = new BlockPos(expected.x(), expected.y(), expected.z());
        long chunkPos = new ChunkPos(position).toLong();
        if (M3UnsafeWorldSaveGuard.shouldDeferWorldSaveReplay(server, world)
                || M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos)
                || M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, chunkPos)) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=%d reason=exact-chunk-save-incomplete%n",
                    expected.revision());
            return;
        }
        if (!world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 commit chunk unloaded before its durable receipt");
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (chunk.needsSaving()) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=%d reason=chunk-remains-dirty%n",
                    expected.revision());
            return;
        }
        requireLiveWorldMatches(server, position, expected);
        Snapshot persisted = readPersistedSnapshot(server);
        if (!expected.equals(persisted)) {
            throw new IllegalStateException("M3 commit participant readback differs from the flushed snapshot");
        }
        boolean acknowledged = Boolean.TRUE.equals(invokeBridge(
                "recordM3WorldDurableReceipt", new Class<?>[] {Object.class, String.class}, server, expected.encode()));
        if (!acknowledged) {
            throw new IllegalStateException("Rust rejected the flushed M3 world commit receipt");
        }
        System.out.printf(
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s sequence=%d revision=%d "
                        + "dimension=%s position=%d,%d,%d after=%s after_state_id=%d "
                        + "flush=true participant_readback=true chunk_clean=true digest=%s durable=true%n",
                expected.worldId(),
                expected.sequence(),
                expected.revision(),
                expected.dimension(),
                expected.x(),
                expected.y(),
                expected.z(),
                expected.afterBlockId(),
                expected.afterBlockStateId(),
                expected.digest());
    }

    static Snapshot decodeSnapshot(String encoded) {
        return Snapshot.decode(encoded);
    }

    public static boolean hasSnapshot(MinecraftServer server) {
        requireServerThread(server, "inspect the M3 commit participant");
        return state(server).snapshot() != null;
    }

    private static void requireLiveWorldMatches(MinecraftServer server, BlockPos expectedPosition, Snapshot snapshot) {
        if (expectedPosition == null
                || !"minecraft:overworld".equals(snapshot.dimension())
                || expectedPosition.getX() != snapshot.x()
                || expectedPosition.getY() != snapshot.y()
                || expectedPosition.getZ() != snapshot.z()) {
            throw new IllegalStateException("M3 commit snapshot does not identify the fixture marker position");
        }
        ServerWorld world = server.getOverworld();
        if (world == null || !world.isChunkLoaded(expectedPosition)) {
            throw new IllegalStateException("M3 persisted commit marker chunk is not loaded");
        }
        Block state = world.getBlockState(expectedPosition).getBlock();
        String blockId = Registries.BLOCK.getId(state).toString();
        int stateId = Block.STATE_IDS.getRawId(world.getBlockState(expectedPosition));
        if (!snapshot.afterBlockId().equals(blockId) || snapshot.afterBlockStateId() != stateId) {
            throw new IllegalStateException(
                    "M3 persisted commit does not match the live block at its exact marker position");
        }
    }

    private static Snapshot readPersistedSnapshot(MinecraftServer server) {
        Path statePath = server.getSavePath(WorldSavePath.ROOT).resolve("data").resolve(DATA_ID + ".dat");
        try {
            NbtCompound root = NbtIo.readCompressed(statePath.toFile());
            if (!root.contains("data", NbtElement.COMPOUND_TYPE)) {
                throw new IllegalStateException("M3 persisted commit file has no data compound");
            }
            return fromNbt(root.getCompound("data")).snapshot();
        } catch (IOException error) {
            throw new IllegalStateException("could not read back the flushed M3 commit participant", error);
        }
    }

    private static M3WorldCommitPersistentState state(MinecraftServer server) {
        return server.getOverworld()
                .getPersistentStateManager()
                .getOrCreate(M3WorldCommitPersistentState::fromNbt, M3WorldCommitPersistentState::new, DATA_ID);
    }

    private Snapshot snapshot() {
        return encodedReceipt.isEmpty() ? null : Snapshot.decode(encodedReceipt);
    }

    static M3WorldCommitPersistentState fromNbt(NbtCompound nbt) {
        if (!nbt.contains(SCHEMA_KEY, NbtElement.INT_TYPE)
                || nbt.getInt(SCHEMA_KEY) != SCHEMA_VERSION
                || !nbt.contains(RECEIPT_KEY, NbtElement.STRING_TYPE)) {
            throw new IllegalStateException("M3 persisted commit state has an unsupported or incomplete schema");
        }
        String receipt = nbt.getString(RECEIPT_KEY);
        if (!receipt.isEmpty()) {
            Snapshot.decode(receipt);
        }
        return new M3WorldCommitPersistentState(receipt);
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        nbt.putInt(SCHEMA_KEY, SCHEMA_VERSION);
        nbt.putString(RECEIPT_KEY, encodedReceipt);
        return nbt;
    }

    private static Object invokeBridge(String name, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Class<?> bridge = Class.forName("dev.rsfabric.bridge.Phase4NativeEventBridge", true,
                    ClassLoader.getSystemClassLoader());
            return bridge.getMethod(name, parameterTypes).invoke(null, arguments);
        } catch (ReflectiveOperationException | LinkageError error) {
            Throwable cause = error instanceof java.lang.reflect.InvocationTargetException invocation
                    && invocation.getCause() != null ? invocation.getCause() : error;
            throw new IllegalStateException("M3 persistence bridge invocation failed: " + name, cause);
        }
    }

    private static void requireServerThread(MinecraftServer server, String operation) {
        if (server == null || !server.isOnThread() || server.getOverworld() == null) {
            throw new IllegalStateException(operation + " requires the live Minecraft server thread");
        }
    }

    private static UUID parseUuid(String value, String field) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("noncanonical UUID");
            }
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("M3 persisted commit has an invalid " + field, error);
        }
    }

    private static long parsePositiveLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0 || !Long.toString(parsed).equals(value)) {
                throw new NumberFormatException("not positive canonical decimal");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 persisted commit has an invalid " + field, error);
        }
    }

    private static int parseInt(String value, String field) {
        try {
            int parsed = Integer.parseInt(value);
            if (!Integer.toString(parsed).equals(value)) {
                throw new NumberFormatException("not canonical decimal");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 persisted commit has an invalid " + field, error);
        }
    }

    private static boolean validPosition(int x, int y, int z) {
        return x >= -MAX_HORIZONTAL_COORDINATE && x <= MAX_HORIZONTAL_COORDINATE
                && z >= -MAX_HORIZONTAL_COORDINATE && z <= MAX_HORIZONTAL_COORDINATE
                && y >= -64 && y <= 319;
    }

    private static boolean validBlockStateId(int id) {
        return id >= 0 && id <= 1_048_575;
    }

    private static boolean validResourceId(String value) {
        return value != null && value.length() <= 256 && value.matches("[a-z0-9_.-]+:[a-z0-9_./-]+");
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                    value.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable for the M3 persistence participant", error);
        }
    }
}
