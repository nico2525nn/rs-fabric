package dev.rsfabric.frontend;

import dev.rsfabric.bridge.M3RuntimeProfileAdmission;
import dev.rsfabric.frontend.mixin.FrontendMixinConfigPlugin;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtTagSizeTracker;
import net.minecraft.network.packet.s2c.play.BlockUpdateS2CPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.server.world.ThreadedAnvilChunkStorage;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.PersistentState;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ProtoChunk;
import net.minecraft.world.storage.RegionFile;
import net.minecraft.world.WorldView;
import net.minecraft.registry.Registries;

/** Java persistence participant for bounded M3 world mutation commits. */
public final class M3WorldCommitPersistentState extends PersistentState {
    static final String DATA_ID = "rsfabric_m3_world_commit";
    private static final String SCHEMA_KEY = "schema";
    private static final String COMMITTED_RECEIPT_KEY = "committed_receipt";
    private static final String PENDING_RECEIPT_KEY = "pending_receipt";
    private static final String ROLLBACK_RECEIPT_KEY = "rollback_receipt";
    private static final String WORLD_AUTHORITY_CHECKPOINT_KEY = "world_authority_checkpoint";
    private static final String COMMITTED_AUTHORITY_OWNER_KEY = "committed_authority_owner";
    private static final String PENDING_AUTHORITY_OWNER_KEY = "pending_authority_owner";
    private static final String LEGACY_RECEIPT_KEY = "receipt";
    private static final int LEGACY_SCHEMA_VERSION = 1;
    private static final int SCHEMA_3_VERSION = 3;
    private static final int PREVIOUS_SCHEMA_VERSION = 4;
    private static final int SCHEMA_5_VERSION = 5;
    private static final int SCHEMA_VERSION = 6;
    private static final int MAX_ENCODED_RECEIPT_BYTES = 4096;
    private static final int MAX_WORLD_AUTHORITY_CHECKPOINT_BYTES = 44 * 1024;
    private static final long MAX_PARTICIPANT_FILE_BYTES = 64 * 1024;
    private static final long MAX_PARTICIPANT_NBT_BYTES = 1024 * 1024;
    private static final int MAX_HORIZONTAL_COORDINATE = 29_999_984;
    private static final String M3_TICK_GATE_PROPERTY = "rsfabric.m3.tickGate";
    private static final String M3_STARTUP_AUTHORITY_PROPERTY = "rsfabric.m3.startupAuthority";
    private static final String RECOVER_MISSING_CHECKPOINT_AS_JAVA_PROPERTY =
            "rsfabric.m3.recoverMissingCheckpointAsJava";
    private static final Map<MinecraftServer, Boolean> PREFLIGHTED_SERVERS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, Boolean> REJECTED_STARTUP_SERVERS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, Boolean> REJECTED_STARTUP_WORLD_LOADED_SERVERS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, Boolean> REJECTED_STARTUP_STOP_CALLBACKS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, Boolean> REJECTED_STARTUP_SHUTDOWN_RETURNS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, M3WorldCommitPersistentState> ACTIVE_STATES =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<MinecraftServer, Long> PENDING_MUTATION_WRITE_DENIAL_LOGGED_OPERATIONS =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final ThreadLocal<SerializerUnloadedMapProbe> SERIALIZER_UNLOADED_MAP_PROBE = new ThreadLocal<>();
    private static final String SERIALIZER_UNLOADED_MAP_PROBE_PROPERTY =
            "rsfabric.m3.testSerializerChunkUnloadedMap";
    private static final String PLAYER_ACTION_PERSISTENCE_PROBE_PROPERTY =
            "rsfabric.m3.playerActionPersistenceProbe";
    private static final String PLAYER_ACTION_PERSISTENCE_POSITION_PROPERTY =
            "rsfabric.m3.playerActionPersistencePosition";
    private static final String PLAYER_ACTION_CROSS_TARGET_POSITION_PROPERTY =
            "rsfabric.m3.playerActionCrossTargetPosition";
    private static final String PLAYER_ACTION_RUNTIME_DISABLE_HANDOFF_PROBE_PROPERTY =
            "rsfabric.m3.playerActionRuntimeDisableHandoffProbe";
    private static final String PLAYER_ACTION_STARTUP_DISABLE_HANDOFF_PROBE_PROPERTY =
            "rsfabric.m3.playerActionStartupDisableHandoffProbe";
    private static final String STARTUP_LIVE_CHECKPOINT_MISMATCH_TEST_PROPERTY =
            "rsfabric.m3.testStartupLiveCheckpointMismatch";
    private static final String PLAYER_ACTION_HANDOFF_FAILURE_INJECTION_PROPERTY =
            "rsfabric.m3.testPlayerActionRuntimeDisableHandoffFailure";
    private static final String PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY =
            "rsfabric.m3.playerActionDurableCommitRecovery";

    private record SerializerUnloadedMapProbe(WorldView world, BlockPos position) {}

    private record AuthorityCell(String dimension, BlockPos position, String blockId, int blockStateId) {}

    /** The one callback inventory transition whose playerdata file joins this WAL transaction. */
    record PlayerInventoryTransition(
            long operationSequence,
            UUID actionIdempotencyKey,
            long sessionGeneration,
            UUID playerUuid,
            int callbackVersion,
            String callbackId,
            String domainId,
            int slot,
            String beforeItemId,
            int beforeCount,
            String afterItemId,
            int afterCount) {
        PlayerInventoryTransition {
            boolean callbackTransition = callbackVersion == M3PlayerInventoryCallbackReceipt.VERSION
                    && M3PlayerInventoryCallbackReceipt.CALLBACK_ID.equals(callbackId)
                    && "minecraft:air".equals(beforeItemId)
                    && beforeCount == 0
                    && "minecraft:diamond".equals(afterItemId)
                    && afterCount == 1;
            boolean placementTransition = callbackVersion == M3PlayerInventoryCallbackReceipt.PLACEMENT_VERSION
                    && M3PlayerInventoryCallbackReceipt.PLACEMENT_CALLBACK_ID.equals(callbackId)
                    && "minecraft:stone".equals(beforeItemId)
                    && beforeCount == 1
                    && "minecraft:air".equals(afterItemId)
                    && afterCount == 0;
            if (operationSequence <= 0
                    || actionIdempotencyKey == null
                    || actionIdempotencyKey.equals(new UUID(0, 0))
                    || sessionGeneration <= 0
                    || playerUuid == null
                    || playerUuid.equals(new UUID(0, 0))
                    || (!callbackTransition && !placementTransition)
                    || !M3PlayerInventoryCallbackReceipt.DOMAIN_ID.equals(domainId)
                    || slot != M3PlayerInventoryCallbackReceipt.SLOT
                    ) {
                throw new IllegalArgumentException("M3 playerdata WAL transition is outside its exact callback allowlist");
            }
        }

        static PlayerInventoryTransition from(M3PlayerActionTransaction transaction) {
            M3PlayerInventoryCallbackPermit permit = transaction.inventoryCallbackPermit();
            if (permit == null) {
                return null;
            }
            return new PlayerInventoryTransition(
                    transaction.operationSequence(),
                    transaction.idempotencyKey(),
                    transaction.sessionGeneration(),
                    transaction.playerUuid(),
                    permit.version(),
                    permit.callbackId(),
                    permit.domainId(),
                    permit.slot(),
                    permit.beforeItemId(),
                    permit.beforeCount(),
                    permit.afterItemId(),
                    permit.afterCount());
        }
    }

    private static boolean validInventoryWorldTransition(
            PlayerInventoryTransition transition,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        if (transition.callbackVersion() == M3PlayerInventoryCallbackReceipt.VERSION) {
            return "minecraft:glass".equals(beforeBlockId)
                    && beforeBlockStateId > 0
                    && "minecraft:air".equals(afterBlockId)
                    && afterBlockStateId == 0;
        }
        return transition.callbackVersion() == M3PlayerInventoryCallbackReceipt.PLACEMENT_VERSION
                && "minecraft:air".equals(beforeBlockId)
                && beforeBlockStateId == 0
                && "minecraft:stone".equals(afterBlockId)
                && afterBlockStateId == Block.STATE_IDS.getRawId(Blocks.STONE.getDefaultState());
    }

    private static boolean validPlayerActionBlockTransition(
            M3PlayerActionTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        return validPlayerActionBlockTransition(
                transaction, beforeBlockId, beforeBlockStateId, afterBlockId, afterBlockStateId, null);
    }

    private static boolean validPlayerActionBlockTransition(
            M3PlayerActionTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId,
            M3PlayerActionTransaction.JavaFallbackReason javaFallbackReason) {
        if (transaction == null
                || !transaction.resultBlock().equals(afterBlockId)) {
            return false;
        }
        if (javaFallbackReason != null) {
            return transaction.matchesJavaFallbackBaseline(beforeBlockId, beforeBlockStateId, javaFallbackReason)
                    && "minecraft:air".equals(afterBlockId)
                    && afterBlockStateId == 0;
        }
        if (!transaction.expectedBlock().equals(beforeBlockId)) {
            return false;
        }
        if ("minecraft:glass".equals(beforeBlockId)) {
            return beforeBlockStateId > 0
                    && (("minecraft:air".equals(afterBlockId) && afterBlockStateId == 0)
                            || ("minecraft:gold_block".equals(afterBlockId) && afterBlockStateId > 0));
        }
        return "minecraft:air".equals(beforeBlockId)
                && beforeBlockStateId == 0
                && "minecraft:stone".equals(afterBlockId)
                && afterBlockStateId == Block.STATE_IDS.getRawId(Blocks.STONE.getDefaultState())
                && transaction.inventoryCallbackPermit() != null
                && transaction.inventoryCallbackPermit().version()
                        == M3PlayerInventoryCallbackReceipt.PLACEMENT_VERSION;
    }

    record LiveBlockState(String blockId, int blockStateId) {}

    record ParticipantReadback(
            String committedReceipt,
            String pendingReceipt,
            String rollbackReceipt,
            String worldAuthorityCheckpoint,
            String committedAuthorityOwner,
            String pendingAuthorityOwner,
            String workerThreadName) {
        ParticipantReadback {
            if (committedReceipt == null
                    || pendingReceipt == null
                    || rollbackReceipt == null
                    || worldAuthorityCheckpoint == null
                    || committedAuthorityOwner == null
                    || pendingAuthorityOwner == null
                    || workerThreadName == null) {
                throw new IllegalArgumentException("M3 participant readback is incomplete");
            }
        }

        boolean matchesPersistedState(ParticipantReadback actual) {
            return actual != null
                    && committedReceipt.equals(actual.committedReceipt)
                    && pendingReceipt.equals(actual.pendingReceipt)
                    && rollbackReceipt.equals(actual.rollbackReceipt)
                    && worldAuthorityCheckpoint.equals(actual.worldAuthorityCheckpoint)
                    && committedAuthorityOwner.equals(actual.committedAuthorityOwner)
                    && pendingAuthorityOwner.equals(actual.pendingAuthorityOwner);
        }
    }

    private record PendingReceiptParticipantIo(
            MinecraftServer server,
            M3WorldCommitPersistentState participant,
            Snapshot expected,
            String expectedCheckpoint,
            AuthorityOwner expectedCommittedAuthorityOwner,
            AuthorityOwner expectedPendingAuthorityOwner,
            boolean globalFlush,
            CompletableFuture<ParticipantReadback> future) {}

    private enum AuthorityOwner {
        UNKNOWN("unknown"),
        RUST("rust"),
        JAVA("java");

        private final String persistedValue;

        AuthorityOwner(String persistedValue) {
            this.persistedValue = persistedValue;
        }

        static AuthorityOwner decode(String value) {
            for (AuthorityOwner owner : values()) {
                if (owner.persistedValue.equals(value)) {
                    return owner;
                }
            }
            throw new IllegalStateException("M3 persisted authority owner is unsupported");
        }
    }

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
            PlayerInventoryTransition playerInventoryTransition,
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
                    || !validBlockStateId(afterBlockStateId)
                    || (playerInventoryTransition != null
                            && !validInventoryWorldTransition(
                                    playerInventoryTransition,
                                    beforeBlockId,
                                    beforeBlockStateId,
                                    afterBlockId,
                                    afterBlockStateId))) {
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
                    afterBlockStateId,
                    playerInventoryTransition));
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
                    afterBlockStateId,
                    null));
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
                    null,
                    digest);
        }

        static Snapshot createWithPlayerInventoryTransition(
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
                PlayerInventoryTransition playerInventoryTransition) {
            if (playerInventoryTransition == null) {
                throw new IllegalArgumentException("M3 playerdata WAL snapshot requires a callback transition");
            }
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
                    afterBlockStateId,
                    playerInventoryTransition));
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
                    playerInventoryTransition,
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
                            afterBlockStateId,
                            playerInventoryTransition)
                    + "|"
                    + digest;
        }

        /** Projects the Java WAL's block commit onto Rust's established world-only receipt protocol. */
        Snapshot toRustWorldCommitReceipt() {
            if (playerInventoryTransition == null) {
                return this;
            }
            return create(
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
                    afterBlockStateId);
        }

        static Snapshot decode(String encoded) {
            if (encoded == null
                    || encoded.isEmpty()
                    || encoded.length() > MAX_ENCODED_RECEIPT_BYTES
                    || !StandardCharsets.US_ASCII.newEncoder().canEncode(encoded)) {
                throw new IllegalArgumentException("M3 persisted commit snapshot is empty, oversized, or non-ASCII");
            }
            String[] fields = encoded.split("\\|", -1);
            if (fields.length < 2 || !"RSFCP".equals(fields[0])) {
                throw new IllegalArgumentException("M3 persisted commit snapshot has an unsupported header");
            }
            if (!("1".equals(fields[1]) && fields.length == 16)
                    && !("2".equals(fields[1]) && fields.length == 28)) {
                throw new IllegalArgumentException("M3 persisted commit snapshot has an unsupported header");
            }
            PlayerInventoryTransition inventoryTransition = null;
            String digest;
            if ("2".equals(fields[1])) {
                inventoryTransition = new PlayerInventoryTransition(
                        parsePositiveLong(fields[15], "inventory operation sequence"),
                        parseUuid(fields[16], "inventory action idempotency key"),
                        parsePositiveLong(fields[17], "inventory session generation"),
                        parseUuid(fields[18], "inventory player UUID"),
                        parseInt(fields[19], "inventory callback version"),
                        fields[20],
                        fields[21],
                        parseInt(fields[22], "inventory slot"),
                        fields[23],
                        parseInt(fields[24], "inventory before count"),
                        fields[25],
                        parseInt(fields[26], "inventory after count"));
                digest = fields[27];
            } else {
                digest = fields[15];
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
                    inventoryTransition,
                    digest);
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
                int afterBlockStateId,
                PlayerInventoryTransition playerInventoryTransition) {
            String prefix = "RSFCP|" + (playerInventoryTransition == null ? "1" : "2") + "|" + worldId + "|"
                    + epoch + "|" + idempotencyKey + "|" + sequence + "|" + revision + "|" + dimension + "|"
                    + x + "|" + y + "|" + z + "|" + beforeBlockId + "|" + beforeBlockStateId + "|"
                    + afterBlockId + "|" + afterBlockStateId;
            if (playerInventoryTransition == null) {
                return prefix;
            }
            return prefix + "|" + playerInventoryTransition.operationSequence() + "|"
                    + playerInventoryTransition.actionIdempotencyKey() + "|"
                    + playerInventoryTransition.sessionGeneration() + "|"
                    + playerInventoryTransition.playerUuid() + "|"
                    + playerInventoryTransition.callbackVersion() + "|"
                    + playerInventoryTransition.callbackId() + "|"
                    + playerInventoryTransition.domainId() + "|"
                    + playerInventoryTransition.slot() + "|"
                    + playerInventoryTransition.beforeItemId() + "|"
                    + playerInventoryTransition.beforeCount() + "|"
                    + playerInventoryTransition.afterItemId() + "|"
                    + playerInventoryTransition.afterCount();
        }
    }

    /** Latest marker receipt whose chunk serializer completed successfully. */
    private String encodedCommittedReceipt = "";
    /** Write-ahead intent, persisted before the exact marker chunk can be serialized. */
    private String encodedPendingReceipt = "";
    /** First uncommitted intent, retaining the last known disk state across coalesced ticks. */
    private String encodedRollbackReceipt = "";
    /** Rust-owned cells at encodedCommittedReceipt's world revision; empty means incomplete. */
    private String encodedWorldAuthorityCheckpoint = "";
    /** Durable provenance for the committed receipt and pending write-ahead intent. */
    private AuthorityOwner committedAuthorityOwner = AuthorityOwner.UNKNOWN;
    private AuthorityOwner pendingAuthorityOwner = AuthorityOwner.UNKNOWN;
    /** Keeps every writer fenced if a Rust-to-Java ownership handoff is incomplete or failed. */
    private volatile boolean authorityHandoffBlocked;
    /** Dimension-qualified cells decoded from the last complete Rust checkpoint for the write guard. */
    private Set<M3WorldDimension.CellKey> worldAuthorityCells = Set.of();
    private boolean worldAuthorityCellIndexLoaded;
    /**
     * Target cells of admitted Rust actions, keyed by action idempotency key, from the start of the Rust
     * mutation until its commit or abort (server thread only). An entry leaves this map only after a
     * checkpoint that covers its cell is published, or when its own action aborts.
     */
    private final java.util.Map<UUID, M3WorldDimension.CellKey> worldAuthorityInFlightCells =
            new java.util.LinkedHashMap<>();
    /**
     * Immutable tracked-cell publication read by writes on any thread. Server-thread code replaces the
     * whole record after every change to the checkpoint, its index, the handoff latch or the in-flight cell.
     */
    private volatile M3WorldChunkCellWriteDecision.PublishedWorldCells publishedWorldCells =
            M3WorldChunkCellWriteDecision.PublishedWorldCells.EMPTY;
    /** In-memory proof that the current pending intent file and directory were forced before chunk I/O. */
    private String forcedIntentReceipt = "";
    /** In-memory proof that the current pending marker region file and directory were forced after chunk I/O. */
    private String forcedRegionReceipt = "";
    /** In-memory proof that the exact participant and region artifacts were forced for the receipt. */
    private String forcedReceiptParticipantFile = "";
    private String forcedReceiptRegionFile = "";
    /** In-memory proof that this WAL's exact callback playerdata participant was forced and read back. */
    private String forcedPlayerDataReadbackReceipt = "";
    /** Keeps an ambiguous region write frozen until process restart can reconcile the WAL. */
    private String failedRegionWriteReceipt = "";
    /** Transient receipt for a startup rollback whose exact restored chunk has not been saved yet. */
    private String startupRollbackReceipt = "";
    /** Transient proof that the forced region chunk was read back with the exact pending state. */
    private String forcedRegionReadbackReceipt = "";
    /** Save return captured while the exact marker-region StorageIoWorker future is incomplete. */
    private String deferredAsyncRegionSaveReceipt = "";
    private boolean deferredAsyncRegionSaveGlobalFlush;
    /** Process-local fences for exact region and playerdata commit I/O and completion handoffs. */
    private transient M3DurableCommitIoFence durableCommitIoFence = new M3DurableCommitIoFence();
    private transient boolean durableCommitIoTickDeferralReported;
    private transient PendingReceiptParticipantIo pendingReceiptParticipantIo;
    /** Serialized final participant state held off the canonical WAL until its worker force succeeds. */
    private transient byte[] pendingReceiptParticipantCandidate;

    private M3WorldCommitPersistentState() {}

    /**
     * The participant file belongs to the M3 atomic publish. Reporting clean keeps vanilla's
     * PersistentStateManager from rewriting the canonical WAL on any save, including autosave.
     */
    @Override
    public boolean isDirty() {
        return false;
    }

    private M3WorldCommitPersistentState(
            String encodedCommittedReceipt, String encodedPendingReceipt, String encodedRollbackReceipt) {
        if (!encodedCommittedReceipt.isEmpty()) {
            Snapshot.decode(encodedCommittedReceipt);
        }
        if (!encodedPendingReceipt.isEmpty()) {
            Snapshot.decode(encodedPendingReceipt);
        }
        if (!encodedRollbackReceipt.isEmpty()) {
            Snapshot.decode(encodedRollbackReceipt);
        }
        this.encodedCommittedReceipt = encodedCommittedReceipt;
        this.encodedPendingReceipt = encodedPendingReceipt;
        this.encodedRollbackReceipt = encodedRollbackReceipt;
    }

    static Snapshot stageAppliedCommit(
            MinecraftServer server,
            M3TickTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        requireServerThread(server, "stage an M3 applied commit");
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
        requireSavedBaselineForNewTarget(server, state(server), snapshot);
        return stageSnapshot(server, snapshot, AuthorityOwner.JAVA);
    }

    /** Forces the exact Rust-selected player block result before Vanilla or its admitted callback can write. */
    static Snapshot preparePlayerActionCommitIntent(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            int beforeBlockStateId,
            long reservedRevision,
            boolean rustAuthorityMutation) {
        return preparePlayerActionCommitIntent(
                server, tickSequence, transaction, beforeBlockStateId, reservedRevision, rustAuthorityMutation, false);
    }

    static Snapshot preparePlayerActionCommitIntent(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            int beforeBlockStateId,
            long reservedRevision,
            boolean rustAuthorityMutation,
            boolean javaFallback) {
        return preparePlayerActionCommitIntent(
                server,
                tickSequence,
                transaction,
                beforeBlockStateId,
                reservedRevision,
                rustAuthorityMutation,
                javaFallback
                        ? M3PlayerActionTransaction.JavaFallbackReason.UNSUPPORTED_BLOCK_BASELINE
                        : null);
    }

    static Snapshot preparePlayerActionCommitIntent(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            int beforeBlockStateId,
            long reservedRevision,
            boolean rustAuthorityMutation,
            M3PlayerActionTransaction.JavaFallbackReason javaFallbackReason) {
        requireServerThread(server, "prepare an M3 player-action write intent");
        boolean javaFallback = javaFallbackReason != null;
        boolean glassBreak = transaction != null
                && "minecraft:glass".equals(transaction.expectedBlock())
                && ("minecraft:air".equals(transaction.resultBlock())
                        || ("minecraft:gold_block".equals(transaction.resultBlock())
                                && Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe")));
        boolean fallbackBreak = javaFallback
                && !rustAuthorityMutation
                && transaction != null
                && transaction.supportsJavaFallbackBreak();
        boolean stonePlacement = transaction != null
                && "minecraft:air".equals(transaction.expectedBlock())
                && "minecraft:stone".equals(transaction.resultBlock())
                && transaction.inventoryCallbackPermit() != null
                && transaction.inventoryCallbackPermit().version()
                        == M3PlayerInventoryCallbackReceipt.PLACEMENT_VERSION;
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || !M3RuntimeProfileAdmission.isRustWorldTimeEnabled()
                || !Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                || !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")
                || tickSequence <= 0
                || reservedRevision <= 0
                || transaction == null
                || !M3WorldDimension.isSupported(transaction.dimension())
                || (!glassBreak && !fallbackBreak && !stonePlacement)
                || beforeBlockStateId < 0
                || ((glassBreak || fallbackBreak) && beforeBlockStateId == 0)
                || (stonePlacement && beforeBlockStateId != 0)
                || !transaction.worldId().toString().equals(System.getProperty("rsfabric.m3.worldId", ""))
                || !transaction.epoch().toString().equals(System.getProperty("rsfabric.m3.tickEpoch", ""))) {
            throw new IllegalStateException("M3 player-action write intent has an invalid authority or action identity");
        }
        ServerWorld world = M3WorldDimension.resolve(server, transaction.dimension());
        BlockPos position = transaction.position();
        if (world == null
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)
                || !world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 player-action write intent has no exact loaded vanilla-dimension target");
        }
        BlockState before = world.getBlockState(position);
        BlockState after = switch (transaction.resultBlock()) {
            case "minecraft:air" -> Blocks.AIR.getDefaultState();
            case "minecraft:gold_block" -> Blocks.GOLD_BLOCK.getDefaultState();
            case "minecraft:stone" -> Blocks.STONE.getDefaultState();
            default -> throw new IllegalStateException("M3 player-action result block is outside its exact allowlist");
        };
        String beforeBlockId = Registries.BLOCK.getId(before.getBlock()).toString();
        String afterBlockId = Registries.BLOCK.getId(after.getBlock()).toString();
        int afterBlockStateId = Block.STATE_IDS.getRawId(after);
        if ((!fallbackBreak && !beforeBlockId.equals(transaction.expectedBlock()))
                || (fallbackBreak
                        && !transaction.matchesJavaFallbackBaseline(
                                beforeBlockId, beforeBlockStateId, javaFallbackReason))
                || Block.STATE_IDS.getRawId(before) != beforeBlockStateId
                || !afterBlockId.equals(transaction.resultBlock())
                || !validPlayerActionBlockTransition(
                        transaction,
                        beforeBlockId,
                        beforeBlockStateId,
                        afterBlockId,
                        afterBlockStateId,
                        javaFallbackReason)) {
            throw new IllegalStateException("M3 player-action write intent does not match its exact before/result pair");
        }

        String tickIdempotencyKey = M3PlayerSessionBridge.activeTickIdempotencyKey(server, tickSequence);
        UUID tickKey = parseUuid(tickIdempotencyKey, "active tick idempotency key");
        M3WorldCommitPersistentState participant = state(server);
        if (!participant.failedRegionWriteReceipt.isEmpty() || participant.pendingSnapshot() != null) {
            throw new IllegalStateException("M3 player-action intent cannot replace an unresolved world commit");
        }
        Snapshot previous = participant.committedSnapshot();
        if (previous != null && !previous.worldId().equals(transaction.worldId())) {
            throw new IllegalStateException("M3 player-action write intent changed the persisted world identity");
        }
        requireReservedRevisionFollowsBaseline(previous, reservedRevision);
        PlayerInventoryTransition inventoryTransition = PlayerInventoryTransition.from(transaction);
        Snapshot snapshot = inventoryTransition == null
                ? Snapshot.create(
                        transaction.worldId(),
                        transaction.epoch(),
                        tickKey,
                        tickSequence,
                        reservedRevision,
                        transaction.dimension(),
                        transaction.x(),
                        transaction.y(),
                        transaction.z(),
                        beforeBlockId,
                        beforeBlockStateId,
                        afterBlockId,
                        afterBlockStateId)
                : Snapshot.createWithPlayerInventoryTransition(
                        transaction.worldId(),
                        transaction.epoch(),
                        tickKey,
                        tickSequence,
                        reservedRevision,
                        transaction.dimension(),
                        transaction.x(),
                        transaction.y(),
                        transaction.z(),
                        beforeBlockId,
                        beforeBlockStateId,
                        afterBlockId,
                        afterBlockStateId,
                        inventoryTransition);
        boolean javaOwnedSameTargetFallback = allowsJavaOwnedSameTargetFallbackContinuity(
                previous,
                snapshot,
                fallbackBreak && !rustAuthorityMutation,
                participant.committedAuthorityOwner.persistedValue,
                participant.encodedWorldAuthorityCheckpoint.isEmpty(),
                !participant.authorityHandoffBlocked);
        requireCommittedMutationState(previous, snapshot, javaOwnedSameTargetFallback);
        if (javaOwnedSameTargetFallback) {
            System.out.printf(
                    "RS_FABRIC_M3_JAVA_OWNER_MUTATION_CONTINUITY_ADMITTED revision=%d "
                            + "candidate_revision=%d position=%d,%d,%d previous_after=%s "
                            + "previous_after_state_id=%d before=%s before_state_id=%d "
                            + "participant_owner=java rust_checkpoint_empty=true same_target=true%n",
                    previous.revision(),
                    snapshot.revision(),
                    snapshot.x(),
                    snapshot.y(),
                    snapshot.z(),
                    previous.afterBlockId(),
                    previous.afterBlockStateId(),
                    snapshot.beforeBlockId(),
                    snapshot.beforeBlockStateId());
        }
        requireSavedBaselineForNewTarget(server, participant, snapshot);

        M3UnsafeWorldSaveGuard.holdChunkSaveUntilAcknowledgement(
                server, world, tickSequence, new ChunkPos(position).toLong());
        // Once Rust accepts the exact world snapshot, immediately replay a full save. Durable
        // player packets remain gated until that save is forced and its receipt is accepted.
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        AuthorityOwner pendingOwner = rustAuthorityMutation ? AuthorityOwner.RUST : AuthorityOwner.JAVA;
        Snapshot staged = stageSnapshot(
                server, snapshot, pendingOwner, javaOwnedSameTargetFallback);
        persistAndVerify(
                server,
                participant,
                participant.encodedCommittedReceipt,
                participant.encodedPendingReceipt,
                "M3 pre-mutation player-action intent");
        participant.forcedIntentReceipt = staged.encode();
        participant.forcedRegionReceipt = "";
        participant.forcedRegionReadbackReceipt = "";
        participant.forcedPlayerDataReadbackReceipt = "";
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_INTENT_PERSISTED sequence=%d revision=%d "
                        + "operation_sequence=%d action_idempotency_key=%s tick_idempotency_key=%s "
                        + "dimension=%s position=%d,%d,%d before=%s "
                        + "before_state_id=%d after=%s after_state_id=%d "
                        + "revision_authority=rust participant_readback=true file_force=true directory_force=true "
                        + "chunk_save_held_until_ack=true before_vanilla_write=true digest=%s%n",
                staged.sequence(),
                staged.revision(),
                transaction.operationSequence(),
                transaction.idempotencyKey(),
                tickKey,
                staged.dimension(),
                staged.x(),
                staged.y(),
                staged.z(),
                staged.beforeBlockId(),
                staged.beforeBlockStateId(),
                staged.afterBlockId(),
                staged.afterBlockStateId(),
                staged.digest());
        return staged;
    }

    static void recordPlayerDataReadback(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            M3PlayerDataFileReadback.Result readback) {
        requireServerThread(server, "record an M3 playerdata readback");
        M3WorldCommitPersistentState participant = state(server);
        Snapshot pending = participant.pendingSnapshot();
        PlayerInventoryTransition expected = pending == null ? null : pending.playerInventoryTransition();
        if (pending == null
                || expected == null
                || transaction == null
                || readback == null
                || pending.sequence() != tickSequence
                || !pending.worldId().equals(transaction.worldId())
                || !pending.epoch().equals(transaction.epoch())
                || pending.revision() <= 0
                || expected.operationSequence() != transaction.operationSequence()
                || !expected.actionIdempotencyKey().equals(transaction.idempotencyKey())
                || expected.sessionGeneration() != transaction.sessionGeneration()
                || !expected.playerUuid().equals(transaction.playerUuid())
                || !expected.equals(PlayerInventoryTransition.from(transaction))
                || readback.byteLength() <= 0
                || readback.byteLength() > M3PlayerDataFileReadback.MAX_PLAYERDATA_BYTES
                || !readback.sha256().matches("[0-9a-f]{64}")) {
            throw new IllegalStateException(
                    "M3 forced playerdata readback does not match the exact pending world-action WAL");
        }
        participant.forcedPlayerDataReadbackReceipt = pending.encode()
                + "|" + readback.byteLength()
                + "|" + readback.sha256();
    }

    static long requireReservedRevisionFollowsBaseline(Snapshot previous, long reservedRevision) {
        if (reservedRevision <= 0) {
            throw new IllegalStateException("M3 Rust world revision reservation must be positive");
        }
        long expectedNextRevision = previous == null ? 1 : Math.addExact(previous.revision(), 1);
        if (reservedRevision != expectedNextRevision) {
            throw new IllegalStateException(
                    "M3 Rust-reserved world revision does not follow the durable Java participant baseline");
        }
        return reservedRevision;
    }

    /** Confirms Rust's applied receipt against the exact pre-forced intent and live block result. */
    static Snapshot stagePlayerActionCommit(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId) {
        return stagePlayerActionCommit(
                server, tickSequence, transaction, beforeBlockId, beforeBlockStateId, afterBlockId, afterBlockStateId, null);
    }

    static Snapshot stagePlayerActionCommit(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId,
            boolean javaFallback) {
        return stagePlayerActionCommit(
                server,
                tickSequence,
                transaction,
                beforeBlockId,
                beforeBlockStateId,
                afterBlockId,
                afterBlockStateId,
                javaFallback
                        ? M3PlayerActionTransaction.JavaFallbackReason.UNSUPPORTED_BLOCK_BASELINE
                        : null);
    }

    static Snapshot stagePlayerActionCommit(
            MinecraftServer server,
            long tickSequence,
            M3PlayerActionTransaction transaction,
            String beforeBlockId,
            int beforeBlockStateId,
            String afterBlockId,
            int afterBlockStateId,
            M3PlayerActionTransaction.JavaFallbackReason javaFallbackReason) {
        requireServerThread(server, "stage an M3 player-action commit");
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || !M3RuntimeProfileAdmission.isRustWorldTimeEnabled()
                || !Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                || !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")
                || tickSequence <= 0
                || transaction == null
                || !M3WorldDimension.isSupported(transaction.dimension())
                || ("minecraft:gold_block".equals(transaction.resultBlock())
                        && !Boolean.getBoolean("rsfabric.m3.playerFabricModMutationProbe"))
                || !validPlayerActionBlockTransition(
                        transaction,
                        beforeBlockId,
                        beforeBlockStateId,
                        afterBlockId,
                        afterBlockStateId,
                        javaFallbackReason)
                || !M3PlayerSessionBridge.hasConsumedDurablePlayerActionWrite(server, transaction)
                || !transaction.worldId().toString().equals(System.getProperty("rsfabric.m3.worldId", ""))
                || !transaction.epoch().toString().equals(System.getProperty("rsfabric.m3.tickEpoch", ""))) {
            throw new IllegalStateException("M3 player-action durable commit has an invalid authority or action identity");
        }
        ServerWorld world = M3WorldDimension.resolve(server, transaction.dimension());
        BlockPos position = new BlockPos(transaction.x(), transaction.y(), transaction.z());
        if (world == null
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)
                || !world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 player-action durable commit has no exact loaded vanilla-dimension target");
        }
        BlockState live = world.getBlockState(position);
        if (!Registries.BLOCK.getId(live.getBlock()).toString().equals(afterBlockId)
                || Block.STATE_IDS.getRawId(live) != afterBlockStateId) {
            throw new IllegalStateException("M3 player-action durable commit does not match its exact live result");
        }
        Chunk targetChunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!isExactWorldChunk(world, targetChunk)) {
            throw new IllegalStateException("M3 player-action durable commit lost its exact live target chunk");
        }
        boolean targetChunkWasDirty = targetChunk.needsSaving();
        targetChunk.setNeedsSaving(true);
        if (!targetChunk.needsSaving()) {
            throw new IllegalStateException("M3 player-action durable commit could not mark its exact target chunk dirty");
        }
        System.out.printf(
                Locale.ROOT,
                "RS_FABRIC_M3_PLAYER_ACTION_CHUNK_DIRTY_ENFORCED dimension=%s position=%d,%d,%d "
                        + "chunk_x=%d chunk_z=%d was_dirty=%s is_dirty=true%n",
                transaction.dimension(),
                position.getX(),
                position.getY(),
                position.getZ(),
                targetChunk.getPos().x,
                targetChunk.getPos().z,
                targetChunkWasDirty);
        String tickIdempotencyKey = M3PlayerSessionBridge.activeTickIdempotencyKey(server, tickSequence);
        UUID tickKey = parseUuid(tickIdempotencyKey, "active tick idempotency key");
        M3WorldCommitPersistentState participant = state(server);
        if (!participant.failedRegionWriteReceipt.isEmpty()) {
            throw new IllegalStateException("M3 world commits are disabled until the failed region write is reconciled on restart");
        }
        Snapshot snapshot = participant.pendingSnapshot();
        if (snapshot == null
                || !snapshot.worldId().equals(transaction.worldId())
                || !snapshot.epoch().equals(transaction.epoch())
                || !snapshot.idempotencyKey().equals(tickKey)
                || snapshot.sequence() != tickSequence
                || !snapshot.dimension().equals(transaction.dimension())
                || snapshot.x() != transaction.x()
                || snapshot.y() != transaction.y()
                || snapshot.z() != transaction.z()
                || !snapshot.beforeBlockId().equals(beforeBlockId)
                || snapshot.beforeBlockStateId() != beforeBlockStateId
                || !snapshot.afterBlockId().equals(afterBlockId)
                || snapshot.afterBlockStateId() != afterBlockStateId
                || !snapshot.encode().equals(participant.forcedIntentReceipt)) {
            throw new IllegalStateException("M3 player-action commit does not match its forced pre-mutation intent");
        }
        boolean accepted = Boolean.TRUE.equals(invokeBridge(
                "recordM3WorldCommitReceipt",
                new Class<?>[] {
                    Object.class,
                    long.class,
                    long.class,
                    String.class,
                    int.class,
                    int.class,
                    int.class,
                    String.class,
                    int.class,
                    String.class,
                    int.class
                },
                server,
                snapshot.sequence(),
                snapshot.revision(),
                snapshot.dimension(),
                snapshot.x(),
                snapshot.y(),
                snapshot.z(),
                snapshot.beforeBlockId(),
                snapshot.beforeBlockStateId(),
                snapshot.afterBlockId(),
                snapshot.afterBlockStateId()));
        if (!accepted) {
            throw new IllegalStateException("Rust rejected the exact M3 player-action world commit receipt");
        }
        System.out.println(String.format(
                Locale.ROOT,
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_STAGED sequence=%d revision=%d "
                        + "operation_sequence=%d action_idempotency_key=%s tick_idempotency_key=%s "
                        + "dimension=%s position=%d,%d,%d before=%s before_state_id=%d after=%s "
                        + "after_state_id=%d rust_accepted=true intent_forced_before_mutation=true "
                        + "chunk_save_held_until_ack=true durable=false digest=%s",
                snapshot.sequence(),
                snapshot.revision(),
                transaction.operationSequence(),
                transaction.idempotencyKey(),
                tickKey,
                snapshot.dimension(),
                snapshot.x(),
                snapshot.y(),
                snapshot.z(),
                snapshot.beforeBlockId(),
                snapshot.beforeBlockStateId(),
                snapshot.afterBlockId(),
                snapshot.afterBlockStateId(),
                snapshot.digest()));
        return snapshot;
    }

    private static Snapshot stageSnapshot(
            MinecraftServer server, Snapshot snapshot, AuthorityOwner pendingOwner) {
        return stageSnapshot(server, snapshot, pendingOwner, false);
    }

    private static Snapshot stageSnapshot(
            MinecraftServer server,
            Snapshot snapshot,
            AuthorityOwner pendingOwner,
            boolean javaOwnedSameTargetFallback) {
        requireServerThread(server, "stage an M3 applied commit");
        M3WorldCommitPersistentState state = state(server);
        if (!state.failedRegionWriteReceipt.isEmpty()) {
            throw new IllegalStateException("M3 world commits are disabled until the failed region write is reconciled on restart");
        }
        Snapshot previous = state.latestSnapshot();
        Snapshot pending = state.pendingSnapshot();
        Snapshot committed = state.committedSnapshot();
        long expectedRevision = previous == null ? 1 : Math.addExact(previous.revision(), 1);
        if ((previous != null && !previous.worldId().equals(snapshot.worldId()))
                || snapshot.revision() != expectedRevision) {
            throw new IllegalStateException("M3 applied commit does not extend the persisted world revision");
        }
        if (pending != null && !sameMutationTarget(pending, snapshot)) {
            throw new IllegalStateException("M3 cannot replace an unflushed mutation with a different target");
        }
        requireCommittedMutationState(previous, snapshot, javaOwnedSameTargetFallback);
        if (pending == null) {
            // Several accepted ticks may coalesce before the first exact chunk save. Preserve
            // the first pending receipt as the exact saved before-state, even when this target
            // continues the previous committed target.
            state.encodedRollbackReceipt = snapshot.encode();
        }
        state.encodedPendingReceipt = snapshot.encode();
        state.pendingAuthorityOwner = pendingOwner;
        state.deferredAsyncRegionSaveReceipt = "";
        state.deferredAsyncRegionSaveGlobalFlush = false;
        state.forcedIntentReceipt = "";
        state.forcedRegionReceipt = "";
        state.forcedRegionReadbackReceipt = "";
        state.forcedReceiptParticipantFile = "";
        state.forcedReceiptRegionFile = "";
        state.pendingReceiptParticipantCandidate = null;
        state.failedRegionWriteReceipt = "";
        state.markDirty();
        return snapshot;
    }

    /**
     * Writes a checksummed intent before the guarded chunk serializer is allowed to run. The
     * persistent-state manager normally saves before chunk serialization, but unload-triggered
     * chunk saves can bypass that world-save boundary.
     */
    public static void persistPendingBeforeChunkSave(MinecraftServer server, ServerWorld world, Chunk chunk) {
        requireServerThread(server, "persist an M3 chunk-save intent");
        if (!isExactWorldChunk(world, chunk)) {
            throw new IllegalStateException("M3 chunk-save intent has no exact live server-world chunk");
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        if (pending == null) {
            return;
        }
        if (!M3WorldDimension.matches(world, pending.dimension())) {
            throw new IllegalStateException("M3 chunk-save intent crossed the pending dimension boundary");
        }
        requireSnapshotChunk(world, chunk, pending);
        persistAndVerify(server, state, state.encodedCommittedReceipt, state.encodedPendingReceipt,
                "M3 write-ahead chunk-save intent");
        state.forcedIntentReceipt = pending.encode();
        state.forcedRegionReceipt = "";
        state.forcedRegionReadbackReceipt = "";
        System.out.printf(
                "RS_FABRIC_M3_WORLD_COMMIT_INTENT_PERSISTED revision=%d chunk_x=%d chunk_z=%d "
                        + "file_force=true directory_force=true digest=%s%n",
                pending.revision(),
                chunk.getPos().x,
                chunk.getPos().z,
                pending.digest());
    }

    /** Starts exact region force and raw NBT readback after the post-save StorageIoWorker barrier. */
    public static CompletableFuture<M3RegionDurabilityIo.Readback> forceCompletedRegionWrite(
            MinecraftServer server, ServerWorld world, Chunk chunk) {
        requireServerThread(server, "force an M3 region write");
        if (!isExactWorldChunk(world, chunk)) {
            throw new IllegalStateException("M3 region force has no exact live server-world chunk");
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        if (pending == null
                || !M3WorldDimension.matches(world, pending.dimension())
                || !isSnapshotChunk(world, chunk, pending)) {
            throw new IllegalStateException("M3 region force does not identify the pending marker chunk");
        }
        requireSnapshotChunk(world, chunk, pending);
        boolean startupRollback = pending.encode().equals(state.startupRollbackReceipt);
        BlockPos position = new BlockPos(pending.x(), pending.y(), pending.z());
        boolean intermediateAirCrash = Boolean.getBoolean(
                        "rsfabric.m3.crashAfterFabricIntermediateAirRegionWrite")
                && "minecraft:glass".equals(pending.beforeBlockId())
                && "minecraft:gold_block".equals(pending.afterBlockId())
                && chunkBlockMatches(chunk, position, "minecraft:air", 0);
        String expectedBlockId = startupRollback
                ? pending.beforeBlockId()
                : intermediateAirCrash ? "minecraft:air" : pending.afterBlockId();
        int expectedBlockStateId = startupRollback
                ? pending.beforeBlockStateId()
                : intermediateAirCrash ? 0 : pending.afterBlockStateId();
        if (!chunkBlockMatches(chunk, position, expectedBlockId, expectedBlockStateId)) {
            throw new IllegalStateException("M3 region force callback chunk differs from the exact pending save state");
        }
        if (!pending.encode().equals(state.forcedIntentReceipt)) {
            throw new IllegalStateException("M3 region write began without its forced write-ahead intent");
        }
        System.out.printf(
                "RS_FABRIC_M3_REGION_DURABILITY_IO_QUEUED revision=%d chunk_x=%d chunk_z=%d "
                        + "region_file=%s force_and_readback_worker=true server_thread_wait=false digest=%s%n",
                pending.revision(), chunk.getPos().x, chunk.getPos().z,
                markerRegionPath(server, world, chunk).getFileName(), pending.digest());
        return M3RegionDurabilityIo.forceAndReadBack(markerRegionPath(server, world, chunk), chunk.getPos());
    }

    /** Validates the worker's forced file result and exact chunk state on Minecraft's server thread. */
    public static void completeForcedRegionWrite(
            MinecraftServer server,
            ServerWorld world,
            Chunk chunk,
            M3RegionDurabilityIo.Readback readback) {
        requireServerThread(server, "complete an M3 region write readback");
        if (!isExactWorldChunk(world, chunk) || readback == null) {
            throw new IllegalStateException("M3 region readback has no exact live server-world chunk");
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        if (pending == null
                || !M3WorldDimension.matches(world, pending.dimension())
                || !isSnapshotChunk(world, chunk, pending)) {
            throw new IllegalStateException("M3 region readback does not identify the pending marker chunk");
        }
        requireSnapshotChunk(world, chunk, pending);
        Path expectedRegionPath = markerRegionPath(server, world, chunk).toAbsolutePath().normalize();
        if (!expectedRegionPath.equals(readback.regionPath())
                || readback.packedChunkPosition() != chunk.getPos().toLong()) {
            throw new IllegalStateException("M3 region readback result changed its exact file or chunk identity");
        }
        boolean startupRollback = pending.encode().equals(state.startupRollbackReceipt);
        BlockPos position = new BlockPos(pending.x(), pending.y(), pending.z());
        boolean intermediateAirCrash = Boolean.getBoolean(
                        "rsfabric.m3.crashAfterFabricIntermediateAirRegionWrite")
                && "minecraft:glass".equals(pending.beforeBlockId())
                && "minecraft:gold_block".equals(pending.afterBlockId())
                && chunkBlockMatches(chunk, position, "minecraft:air", 0);
        String expectedBlockId = startupRollback
                ? pending.beforeBlockId()
                : intermediateAirCrash ? "minecraft:air" : pending.afterBlockId();
        int expectedBlockStateId = startupRollback
                ? pending.beforeBlockStateId()
                : intermediateAirCrash ? 0 : pending.afterBlockStateId();
        if (!chunkBlockMatches(chunk, position, expectedBlockId, expectedBlockStateId)
                || !pending.encode().equals(state.forcedIntentReceipt)) {
            throw new IllegalStateException("M3 live chunk or forced intent changed during region durability I/O");
        }
        try {
            beginSerializerUnloadedMapProbe(world, position);
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    expectedBlockId,
                    expectedBlockStateId,
                    startupRollback ? "startup-rollback" : "pending-commit",
                    readback.chunkNbt());
            state.forcedRegionReadbackReceipt = pending.encode();
            if (startupRollback) {
                M3ChunkSerializerRegionWriteCrashProbe.haltAfterStartupRollbackRegionForce(
                        server, world, chunk, pending);
            }
        } catch (IOException error) {
            throw new IllegalStateException("could not verify the exact forced M3 marker region readback", error);
        } finally {
            endTestSerializerChunkUnloadedMapProbe();
        }
        state.forcedRegionReceipt = pending.encode();
        System.out.printf(
                "RS_FABRIC_M3_REGION_WRITE_FORCED revision=%d chunk_x=%d chunk_z=%d "
                        + "file_force=true directory_force=true exact_chunk_readback=true "
                        + "force_and_readback_worker=true server_thread_wait=false digest=%s%n",
                pending.revision(), chunk.getPos().x, chunk.getPos().z, pending.digest());
        if (intermediateAirCrash) {
            M3ChunkSerializerRegionWriteCrashProbe.haltAfterFabricIntermediateAirRegionForce(
                    server, world, chunk, pending);
        }
    }

    private static void beginSerializerUnloadedMapProbe(WorldView world, BlockPos position) {
        if (!Boolean.getBoolean(SERIALIZER_UNLOADED_MAP_PROBE_PROPERTY)) {
            return;
        }
        if (SERIALIZER_UNLOADED_MAP_PROBE.get() != null) {
            throw new IllegalStateException("M3 serializer unloaded-map probe is already active");
        }
        boolean loadedBefore = world.isChunkLoaded(position);
        SERIALIZER_UNLOADED_MAP_PROBE.set(new SerializerUnloadedMapProbe(world, position.toImmutable()));
        boolean loadedDuringCallback = world.isChunkLoaded(position);
        if (loadedDuringCallback) {
            SERIALIZER_UNLOADED_MAP_PROBE.remove();
            throw new IllegalStateException("M3 serializer unloaded-map failpoint did not hide its exact position");
        }
        System.out.printf(
                "RS_FABRIC_M3_UNLOADED_SERIALIZER_CALLBACK_PROBE position=%d,%d,%d "
                        + "loaded_map_before=%s loaded_map_during=false callback_chunk_retained=true%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                loadedBefore);
    }

    public static boolean isTestSerializerChunkUnloadedMapQuery(WorldView world, BlockPos position) {
        SerializerUnloadedMapProbe probe = SERIALIZER_UNLOADED_MAP_PROBE.get();
        return probe != null && probe.world() == world && probe.position().equals(position);
    }

    public static void endTestSerializerChunkUnloadedMapProbe() {
        SERIALIZER_UNLOADED_MAP_PROBE.remove();
    }

    /** Persists the Vanilla Air intermediate only for a process-crash recovery integration scenario. */
    public static void persistFabricIntermediateAirForCrashTest(
            MinecraftServer server, ServerWorld world, BlockPos position) {
        if (!Boolean.getBoolean("rsfabric.m3.crashAfterFabricIntermediateAirRegionWrite")) {
            return;
        }
        requireServerThread(server, "persist a test-only Fabric intermediate block state");
        if (world == null
                || world.getServer() != server
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                || position == null
                || !world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 intermediate-Air crash probe escaped its exact loaded vanilla dimension");
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        if (pending == null
                || !"minecraft:glass".equals(pending.beforeBlockId())
                || !"minecraft:gold_block".equals(pending.afterBlockId())
                || !M3WorldDimension.matches(world, pending.dimension())
                || !liveBlockMatches(world, position, "minecraft:air", 0)) {
            throw new IllegalStateException("M3 intermediate-Air crash probe has no exact Glass-to-Gold WAL");
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        System.out.printf(
                "RS_FABRIC_M3_FABRIC_INTERMEDIATE_AIR_CRASH_PROBE_READY revision=%d "
                        + "pending_after=minecraft:gold_block live=minecraft:air wal_retained=true%n",
                pending.revision());
        System.out.printf(
                "RS_FABRIC_M3_FABRIC_INTERMEDIATE_AIR_INTENT world_id=%s sequence=%d revision=%d "
                        + "position=%d,%d,%d before=minecraft:glass before_state_id=%d "
                        + "pending_after=minecraft:gold_block pending_after_state_id=%d digest=%s%n",
                pending.worldId(), pending.sequence(), pending.revision(), pending.x(), pending.y(), pending.z(),
                pending.beforeBlockStateId(), pending.afterBlockStateId(), pending.digest());
        boolean saved = M3ChunkSerializerRegionWriteCrashProbe.saveIntermediateAirChunkForCrashProbe(
                server,
                world,
                chunk.getPos().toLong(),
                () -> storage.rsfabric$saveChunkSynchronously(chunk));
        if (saved) {
            throw new IllegalStateException("M3 intermediate-Air crash injection returned without its exact halt");
        }
        throw new IllegalStateException("M3 intermediate-Air crash injection chunk save unexpectedly returned false");
    }

    /** Identifies the exact failed candidate whose WAL must remain unpromoted during shutdown. */
    public static boolean hasLatchedRegionWriteFailure(
            MinecraftServer server, ServerWorld world, Chunk chunk) {
        requireServerThread(server, "inspect a failed M3 region write");
        if (!isExactWorldChunk(world, chunk)) {
            return false;
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        return pending != null
                && M3WorldDimension.matches(world, pending.dimension())
                && pending.encode().equals(state.failedRegionWriteReceipt)
                && isSnapshotChunk(world, chunk, pending);
    }

    /** Latches an exact marker write failure, including an exception joining the storage worker. */
    public static void recordRegionWriteFailure(
            MinecraftServer server, ServerWorld world, Chunk chunk, RuntimeException failure) {
        requireServerThread(server, "record an M3 region write failure");
        if (failure == null || !hasPendingChunkSave(server, world, chunk)) {
            throw new IllegalStateException("M3 region write failure has no exact pending marker", failure);
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        boolean firstFailure = !pending.encode().equals(state.failedRegionWriteReceipt);
        state.failedRegionWriteReceipt = pending.encode();
        state.forcedRegionReceipt = "";
        state.forcedRegionReadbackReceipt = "";
        if (firstFailure) {
            System.err.printf(
                    "RS_FABRIC_M3_REGION_WRITE_FAILURE_LATCHED revision=%d chunk_x=%d chunk_z=%d error=%s%n",
                    pending.revision(), chunk.getPos().x, chunk.getPos().z, failure.getClass().getName());
        }
    }

    /** Identifies the exact queued marker chunk whose storage worker future must complete. */
    public static boolean hasPendingChunkSave(MinecraftServer server, ServerWorld world, Chunk chunk) {
        requireServerThread(server, "inspect a queued M3 chunk save");
        if (!isExactWorldChunk(world, chunk)) {
            return false;
        }
        Snapshot pending = state(server).pendingSnapshot();
        if (pending == null
                || !M3WorldDimension.matches(world, pending.dimension())
                || !isSnapshotChunk(world, chunk, pending)) {
            return false;
        }
        requireSnapshotChunk(world, chunk, pending);
        return true;
    }

    /**
     * Defers the next authoritative world tick from marker-write enqueue through its server-thread
     * completion handling. The server thread remains free to service the worker completion task.
     */
    public static boolean shouldDeferM3TickForDurableCommitIo(MinecraftServer server) {
        requireServerThread(server, "check the M3 durable-commit I/O tick fence");
        M3WorldCommitPersistentState participant = state(server);
        if (!participant.durableCommitIoFence.shouldDeferTick()) {
            participant.durableCommitIoTickDeferralReported = false;
            return false;
        }
        if (!participant.durableCommitIoTickDeferralReported) {
            participant.durableCommitIoTickDeferralReported = true;
            Snapshot pending = participant.pendingSnapshot();
            Snapshot latest = pending == null ? participant.committedSnapshot() : pending;
            System.out.printf(
                    "RS_FABRIC_M3_TICK_DEFERRED reason=durable-commit-io-pending "
                            + "region_write_pending=%s playerdata_readback_pending=%s "
                            + "participant_readback_pending=%s revision=%d%n",
                    participant.durableCommitIoFence.regionWritePending(),
                    participant.durableCommitIoFence.playerDataReadbackPending(),
                    participant.durableCommitIoFence.participantReadbackPending(),
                    latest == null ? 0 : latest.revision());
        }
        return true;
    }

    /** Opens or closes the exact StorageIoWorker pending state and its associated tick fence. */
    public static void setExactRegionWriteFuturePending(MinecraftServer server, boolean pending) {
        requireServerThread(server, "update the M3 exact-region-write tick fence");
        M3WorldCommitPersistentState participant = state(server);
        participant.durableCommitIoFence.setRegionWritePending(pending);
        if (!participant.durableCommitIoFence.shouldDeferTick()) {
            participant.durableCommitIoTickDeferralReported = false;
        }
    }

    /** Marks worker I/O complete while retaining the enclosing server-thread tick fence. */
    public static void markExactRegionWriteFutureCompleted(MinecraftServer server) {
        requireServerThread(server, "complete the M3 exact-region-write future");
        M3WorldCommitPersistentState participant = state(server);
        participant.durableCommitIoFence.markRegionWriteCompleted();
    }

    /** Holds the tick fence across the synchronous post-receipt completion callback. */
    public static void beginExactRegionWriteCompletionHandling(MinecraftServer server) {
        requireServerThread(server, "begin M3 exact-region-write completion handling");
        M3WorldCommitPersistentState participant = state(server);
        participant.durableCommitIoFence.beginRegionWriteCompletionHandling();
    }

    /** Releases the tick fence after all exact-write completion handling has returned. */
    public static void releaseExactRegionWriteTickFence(MinecraftServer server) {
        requireServerThread(server, "release the M3 exact-region-write tick fence");
        M3WorldCommitPersistentState participant = state(server);
        participant.durableCommitIoFence.releaseRegionWriteCompletionHandling();
        if (!participant.durableCommitIoFence.shouldDeferTick()) {
            participant.durableCommitIoTickDeferralReported = false;
        }
    }

    /** Arms a bounded playerdata readback operation before its file force leaves the server thread. */
    public static void beginPlayerDataReadbackIo(MinecraftServer server) {
        requireServerThread(server, "begin M3 playerdata readback I/O");
        state(server).durableCommitIoFence.beginPlayerDataReadback();
    }

    /** Moves completed playerdata I/O into its server-thread receipt handoff without dropping the tick fence. */
    public static void markPlayerDataReadbackIoCompleted(MinecraftServer server) {
        requireServerThread(server, "complete M3 playerdata readback I/O");
        state(server).durableCommitIoFence.markPlayerDataReadbackCompleted();
    }

    /** Releases the playerdata portion of the commit fence after receipt and continuation handling return. */
    public static void releasePlayerDataReadbackIoFence(MinecraftServer server) {
        requireServerThread(server, "release M3 playerdata readback I/O fence");
        M3WorldCommitPersistentState participant = state(server);
        participant.durableCommitIoFence.releasePlayerDataReadbackCompletionHandling();
        if (!participant.durableCommitIoFence.shouldDeferTick()) {
            participant.durableCommitIoTickDeferralReported = false;
        }
    }

    public static boolean isPlayerDataReadbackIoPending(MinecraftServer server) {
        requireServerThread(server, "inspect M3 playerdata readback I/O");
        return state(server).durableCommitIoFence.playerDataReadbackPending();
    }

    public static boolean isPlayerDataReadbackIoActive(MinecraftServer server) {
        requireServerThread(server, "inspect active M3 playerdata readback I/O");
        return state(server).durableCommitIoFence.playerDataReadbackActive();
    }

    public static boolean isPlayerDataReadbackIoCompletionHandling(MinecraftServer server) {
        requireServerThread(server, "inspect M3 playerdata readback completion handling");
        return state(server).durableCommitIoFence.playerDataReadbackCompletionHandling();
    }

    /** Arms the M3 tick fence before participant force/readback leaves the server thread. */
    public static void beginParticipantReadbackIo(MinecraftServer server) {
        requireServerThread(server, "begin M3 participant receipt readback I/O");
        state(server).durableCommitIoFence.beginParticipantReadback();
    }

    /** Retains the tick fence while the exact participant readback is handled on the server thread. */
    public static void markParticipantReadbackIoCompleted(MinecraftServer server) {
        requireServerThread(server, "complete M3 participant receipt readback I/O");
        state(server).durableCommitIoFence.markParticipantReadbackCompleted();
    }

    /** Releases the participant portion of the durable-commit fence after receipt handling returns. */
    public static void releaseParticipantReadbackIoFence(MinecraftServer server) {
        requireServerThread(server, "release M3 participant receipt readback I/O fence");
        M3WorldCommitPersistentState participant = state(server);
        participant.durableCommitIoFence.releaseParticipantReadbackCompletionHandling();
        if (!participant.durableCommitIoFence.shouldDeferTick()) {
            participant.durableCommitIoTickDeferralReported = false;
        }
    }

    /**
     * Advances the in-memory baseline only after Vanilla's region storage worker completed the
     * exact chunk write. Durable commits serialize a final participant candidate but leave the
     * canonical write-ahead receipt untouched until the bounded worker has forced and read it back.
     */
    public static void recordSuccessfulChunkSave(MinecraftServer server, ServerWorld world, Chunk chunk) {
        requireServerThread(server, "record an M3 chunk save");
        if (!isExactWorldChunk(world, chunk)) {
            return;
        }
        M3WorldCommitPersistentState state = state(server);
        Snapshot pending = state.pendingSnapshot();
        if (pending == null
                || !M3WorldDimension.matches(world, pending.dimension())
                || !isSnapshotChunk(world, chunk, pending)) {
            return;
        }
        requireSnapshotChunk(world, chunk, pending);
        if (!pending.encode().equals(state.forcedIntentReceipt)
                || !pending.encode().equals(state.forcedRegionReceipt)
                || !pending.encode().equals(state.forcedRegionReadbackReceipt)) {
            throw new IllegalStateException(
                    "M3 marker chunk cannot commit without matching intent, region-force, and region-readback proofs");
        }
        if (chunk.needsSaving()) {
            throw new IllegalStateException("M3 marker chunk remained dirty after its successful serializer");
        }
        if (pending.encode().equals(state.startupRollbackReceipt)) {
            if (!pending.encode().equals(state.forcedRegionReadbackReceipt)
                    || !chunkBlockMatches(
                            chunk,
                            new BlockPos(pending.x(), pending.y(), pending.z()),
                            pending.beforeBlockId(),
                            pending.beforeBlockStateId())) {
                throw new IllegalStateException("M3 startup rollback lacks exact saved-region readback proof");
            }
            state.encodedPendingReceipt = "";
            state.encodedRollbackReceipt = "";
            state.pendingAuthorityOwner = AuthorityOwner.UNKNOWN;
            state.startupRollbackReceipt = "";
            state.forcedRegionReadbackReceipt = "";
            state.forcedIntentReceipt = "";
            state.forcedRegionReceipt = "";
            persistAndVerify(
                    server,
                    state,
                    state.encodedCommittedReceipt,
                    "",
                    "M3 startup rollback WAL clear after exact region readback");
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_ROLLBACK_CHUNK_SAVED revision=%d chunk_x=%d chunk_z=%d "
                            + "region_worker_complete=true region_file_force=true region_readback=true "
                            + "participant_wal_clear=true digest=%s%n",
                    pending.revision(), chunk.getPos().x, chunk.getPos().z, pending.digest());
            return;
        }
        if (!chunkBlockMatches(
                chunk,
                new BlockPos(pending.x(), pending.y(), pending.z()),
                pending.afterBlockId(),
                pending.afterBlockStateId())) {
            throw new IllegalStateException("M3 completed serializer callback chunk differs from its pending receipt");
        }

        AuthorityOwner committedOwner = state.pendingAuthorityOwner;
        state.encodedCommittedReceipt = state.encodedPendingReceipt;
        state.encodedPendingReceipt = "";
        state.encodedRollbackReceipt = "";
        state.committedAuthorityOwner = committedOwner;
        state.pendingAuthorityOwner = AuthorityOwner.UNKNOWN;
        if (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                && committedOwner == AuthorityOwner.RUST) {
            Object checkpoint = invokeBridge(
                    "encodeM3WorldAuthorityCheckpoint",
                    new Class<?>[] {Object.class, String.class},
                    server,
                    pending.toRustWorldCommitReceipt().encode());
            if (!(checkpoint instanceof String encodedCheckpoint)
                    || !validWorldAuthorityCheckpoint(encodedCheckpoint)) {
                throw new IllegalStateException(
                        "Rust did not return a bounded checkpoint for the durable player-action receipt");
            }
            state.setWorldAuthorityCheckpoint(server, encodedCheckpoint);
        } else {
            // Java-owned writes deliberately drop Rust ownership for this bounded authority.
            // The write-intent guard persisted this downgrade before the setter was allowed.
            state.setWorldAuthorityCheckpoint(server, "");
        }
        // The checkpoint above is published, so the committed cell is covered without its in-flight entry.
        state.endCommittedRustWorldCellFlight(pending.idempotencyKey());
        if (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            // The canonical participant file still contains the forced WAL. Publish the final
            // committed receipt only after a worker has forced and verified its separate candidate.
            state.setDirty(false);
            state.pendingReceiptParticipantCandidate = encodeParticipantCandidate(state);
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_CANDIDATE_PREPARED revision=%d chunk_x=%d chunk_z=%d "
                            + "region_worker_complete=true region_file_force=true region_directory_force=true "
                            + "candidate_serialized=true candidate_wal_cleared=true "
                            + "canonical_wal_preserved=true participant_file_force_pending=true digest=%s%n",
                    pending.revision(),
                    chunk.getPos().x,
                    chunk.getPos().z,
                    pending.digest());
        } else {
            persistAndVerify(
                    server,
                    state,
                    state.encodedCommittedReceipt,
                    "",
                    "M3 committed receipt after exact region readback");
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=%d chunk_x=%d chunk_z=%d "
                            + "region_worker_complete=true region_file_force=true region_directory_force=true "
                            + "participant_file_force=true participant_directory_force=true participant_readback=true "
                            + "pending_wal_cleared=true digest=%s%n",
                    pending.revision(),
                    chunk.getPos().x,
                    chunk.getPos().z,
                    pending.digest());
        }
    }

    /** Restores a monotonic baseline only after reconciling any write-ahead intent with the live chunk. */
    static void restoreBaseline(MinecraftServer server, BlockPos expectedMarkerPosition) {
        restoreBaseline(server, expectedMarkerPosition, false);
    }

    private static void restoreBaseline(
            MinecraftServer server, BlockPos expectedMarkerPosition, boolean javaWorldAuthorityWithoutRustWorldTime) {
        restoreBaseline(server, expectedMarkerPosition, javaWorldAuthorityWithoutRustWorldTime, false);
    }

    private static void restoreBaseline(
            MinecraftServer server,
            BlockPos expectedMarkerPosition,
            boolean javaWorldAuthorityWithoutRustWorldTime,
            boolean nonDurableJavaWorldTimeStartup) {
        restoreBaseline(
                server,
                expectedMarkerPosition,
                javaWorldAuthorityWithoutRustWorldTime,
                nonDurableJavaWorldTimeStartup,
                false);
    }

    private static void restoreBaseline(
            MinecraftServer server,
            BlockPos expectedMarkerPosition,
            boolean javaWorldAuthorityWithoutRustWorldTime,
            boolean nonDurableJavaWorldTimeStartup,
            boolean startupWorldIdentityValidated) {
        requireServerThread(server, "restore an M3 commit baseline");
        if (nonDurableJavaWorldTimeStartup
                && !shouldReconcileNonDurableJavaWorldTimeStartup(
                        Boolean.getBoolean("rsfabric.m3.tickGate"),
                        Boolean.getBoolean("rsfabric.m3.javaWorldAuthority"),
                        M3RuntimeProfileAdmission.isRustWorldTimeEnabled(),
                        Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit"),
                        Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))) {
            throw new IllegalStateException(
                    "M3 non-durable Rust-world-time startup reconciliation is outside its configured mode");
        }
        M3WorldCommitPersistentState state = state(server);
        if (!startupWorldIdentityValidated) {
            requireStartupWorldIdentity(server, state);
        }
        if (nonDurableJavaWorldTimeStartup
                && !Boolean.TRUE.equals(invokeBridge(
                        "canDiscardM3WorldAuthorityCheckpointAtStartup",
                        new Class<?>[] {Object.class},
                        server))) {
            throw new IllegalStateException(
                    "M3 Rust-world-time startup gate is not pristine before participant reconciliation");
        }
        Snapshot committedBeforeRecovery = state.committedSnapshot();
        if (state.hasLaterRustReceiptWithoutCheckpoint(committedBeforeRecovery)) {
            if (!missingCheckpointRecoveryRequested()
                    || !state.canRecoverMissingCheckpointAsJava(committedBeforeRecovery)
                    || !M3RuntimeProfileAdmission.isRustWorldTimeEnabled()) {
                throw new IllegalStateException("M3 missing Rust checkpoint cannot be transferred to Java");
            }
            verifyMissingCheckpointRecoveryBaseline(server, expectedMarkerPosition, committedBeforeRecovery);
            state.quarantineCheckpointAndRestoreJavaOwner(server, committedBeforeRecovery, "incomplete-checkpoint");
            return;
        }
        Snapshot pendingBeforeRecovery = state.pendingSnapshot();
        Snapshot snapshot = state.reconcileStartupChunk(server, expectedMarkerPosition);
        if (pendingBeforeRecovery != null) {
            if (pendingBeforeRecovery.encode().equals(state.startupRollbackReceipt)) {
                M3ChunkSerializerRegionWriteCrashProbe.haltAfterStartupRollbackMemoryRestore(
                        server, expectedMarkerPosition, pendingBeforeRecovery);
                ServerWorld world = M3WorldDimension.resolve(server, pendingBeforeRecovery.dimension());
                if (world == null) {
                    throw new IllegalStateException("M3 startup rollback dimension is unavailable");
                }
                Chunk chunk = world.getChunk(expectedMarkerPosition.getX() >> 4, expectedMarkerPosition.getZ() >> 4);
                M3DeferredChunkUnloadStorage storage =
                        (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
                if (!storage.rsfabric$saveChunkSynchronously(chunk)
                        || pendingBeforeRecovery.encode().equals(state.startupRollbackReceipt)) {
                    throw new IllegalStateException(
                            "M3 startup rollback did not durably save and verify its restored chunk");
                }
                snapshot = state.committedSnapshot();
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=rolled-back-fabric-intermediate "
                                + "revision=%d region_file_force=true region_readback=true participant_wal_clear=true "
                                + "digest=%s%n",
                        pendingBeforeRecovery.revision(), pendingBeforeRecovery.digest());
            } else {
            Path recoveryRegion = markerRegionPath(server, pendingBeforeRecovery);
            boolean regionFileForced;
            // Resolve the exact region bytes before replacing the durable WAL with its reconciled
            // participant state. A missing region is valid only for the unchanged initial state
            // with no prior commit; in that case force the containing directory so the verified
            // absence is durable. Never promote a candidate (or accept a prior commit) without
            // an exact region artifact. If any force or save fails, startup fails closed.
            try {
                regionFileForced = forceStartupRecoveryRegion(
                        recoveryRegion, snapshot != null, !state.encodedCommittedReceipt.isEmpty());
            } catch (IOException error) {
                throw new IllegalStateException(
                        "could not force the M3 region selected by startup WAL reconciliation", error);
            }
            persistAndVerify(
                    server,
                    state,
                    state.encodedCommittedReceipt,
                    state.encodedPendingReceipt,
                    "M3 startup WAL reconciliation");
            String outcome = snapshot != null && snapshot.equals(pendingBeforeRecovery)
                    ? "promoted"
                    : "discarded";
            String block = snapshot == null ? pendingBeforeRecovery.beforeBlockId() : snapshot.afterBlockId();
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_RECOVERY_RESOLVED outcome=%s revision=%d block=%s "
                            + "region_file_force=%s region_directory_force=true participant_readback=true "
                            + "participant_file_force=true participant_directory_force=true region_file_absent=%s "
                            + "digest=%s world_id=%s sequence=%d dimension=%s position=%d,%d,%d "
                            + "before=%s before_state_id=%d after=%s after_state_id=%d%n",
                    outcome,
                    pendingBeforeRecovery.revision(),
                    block,
                    regionFileForced,
                    !regionFileForced,
                    pendingBeforeRecovery.digest(),
                    pendingBeforeRecovery.worldId(),
                    pendingBeforeRecovery.sequence(),
                    pendingBeforeRecovery.dimension(),
                    pendingBeforeRecovery.x(),
                    pendingBeforeRecovery.y(),
                    pendingBeforeRecovery.z(),
                    pendingBeforeRecovery.beforeBlockId(),
                    pendingBeforeRecovery.beforeBlockStateId(),
                    pendingBeforeRecovery.afterBlockId(),
                    pendingBeforeRecovery.afterBlockStateId());
            }
        }
        if (snapshot == null) {
            if (nonDurableJavaWorldTimeStartup) {
                if (!nonDurableStartupWithoutReceiptIsPristine(
                        state.committedAuthorityOwner.persistedValue,
                        state.pendingAuthorityOwner.persistedValue,
                        state.encodedCommittedReceipt,
                        state.encodedPendingReceipt,
                        state.encodedRollbackReceipt,
                        state.encodedWorldAuthorityCheckpoint,
                        state.startupRollbackReceipt,
                        state.failedRegionWriteReceipt,
                        state.forcedIntentReceipt,
                        state.forcedRegionReceipt,
                        state.forcedRegionReadbackReceipt,
                        state.forcedReceiptParticipantFile,
                        state.forcedReceiptRegionFile)) {
                    throw new IllegalStateException(
                            "M3 non-durable Rust-world-time startup has unresolved authority without a receipt");
                }
                System.out.println(
                        "RS_FABRIC_M3_JAVA_WORLD_RUST_TIME_STARTUP_RECONCILED owner=unknown "
                                + "receipt_present=false rust_checkpoint_restored=false rust_map=already-empty");
                return;
            }
            if (state.pendingSnapshot() != null) {
                throw new IllegalStateException("M3 cannot prepare an initial marker baseline with an unresolved WAL");
            }
            persistInitialMarkerBaseline(server, expectedMarkerPosition);
            return;
        }
        boolean durablePlayerActionAuthority = Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit");
        boolean durableCommitRecoveryCapability =
                Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY);
        boolean durableRustAuthorityRestore =
                durablePlayerActionAuthority || durableCommitRecoveryCapability;
        if (nonDurableJavaWorldTimeStartup) {
            if (state.committedAuthorityOwner == AuthorityOwner.RUST) {
                requireLiveWorldMatches(
                        server,
                        new BlockPos(snapshot.x(), snapshot.y(), snapshot.z()),
                        snapshot);
                boolean checkpointMatchesLiveWorld;
                try {
                    checkpointMatchesLiveWorld = authorityCheckpointMatchesLiveWorldAtStartup(
                            server, state.encodedWorldAuthorityCheckpoint, snapshot);
                } catch (RuntimeException | LinkageError invalidCheckpoint) {
                    throw new IllegalStateException(
                            "M3 Rust authority checkpoint could not be verified before non-durable Rust-world-time startup",
                            invalidCheckpoint);
                }
                requireJavaWorldAuthorityStartupCheckpointMatch(checkpointMatchesLiveWorld);
                state.clearAuthorityCheckpointBeforeJavaWrite(
                        server, "non-durable-rust-world-time-startup");
                System.out.printf(
                        "RS_FABRIC_M3_JAVA_WORLD_RUST_TIME_STARTUP_RECONCILED revision=%d "
                                + "owner=java checkpoint_empty=true checkpoint_live_match=true live_receipt_match=true "
                                + "rust_map=discarded baseline_restore=skipped%n",
                        snapshot.revision());
            } else if (state.committedAuthorityOwner == AuthorityOwner.JAVA
                    && state.encodedWorldAuthorityCheckpoint.isEmpty()) {
                requireLiveWorldMatches(
                        server,
                        new BlockPos(snapshot.x(), snapshot.y(), snapshot.z()),
                        snapshot);
                System.out.printf(
                        "RS_FABRIC_M3_JAVA_WORLD_RUST_TIME_STARTUP_RECONCILED revision=%d "
                                + "owner=java checkpoint_empty=true checkpoint_live_match=not-applicable live_receipt_match=true "
                                + "rust_map=already-empty baseline_restore=skipped%n",
                        snapshot.revision());
            } else {
                throw new IllegalStateException(
                        "M3 non-durable Rust-world-time startup has an unsupported receipt owner or retained checkpoint");
            }
            return;
        }
        if (javaWorldAuthorityWithoutRustWorldTime) {
            if (!Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                    || M3RuntimeProfileAdmission.isRustWorldTimeEnabled()
                    || durableRustAuthorityRestore) {
                throw new IllegalStateException(
                        "M3 Java-world startup reconciliation requires Java authority without Rust world time");
            }
            if (state.committedAuthorityOwner == AuthorityOwner.RUST) {
                boolean checkpointMatchesLiveWorld;
                try {
                    checkpointMatchesLiveWorld = authorityCheckpointMatchesLiveWorldAtStartup(
                            server, state.encodedWorldAuthorityCheckpoint, snapshot);
                } catch (RuntimeException | LinkageError invalidCheckpoint) {
                    throw new IllegalStateException(
                            "M3 Rust authority checkpoint could not be decoded before Java-world startup",
                            invalidCheckpoint);
                }
                requireJavaWorldAuthorityStartupCheckpointMatch(checkpointMatchesLiveWorld);
                state.clearAuthorityCheckpointBeforeJavaWrite(
                        server, "java-world-authority-without-rust-time-startup");
                System.out.printf(
                        "RS_FABRIC_M3_JAVA_WORLD_AUTHORITY_STARTUP_RECONCILED revision=%d "
                                + "owner=java checkpoint_empty=true rust_map_invalidated=true "
                                + "checkpoint_live_match=%s baseline_restore=skipped%n",
                        snapshot.revision(),
                        checkpointMatchesLiveWorld);
            } else if (state.committedAuthorityOwner == AuthorityOwner.JAVA
                    && state.encodedWorldAuthorityCheckpoint.isEmpty()) {
                System.out.printf(
                        "RS_FABRIC_M3_JAVA_WORLD_AUTHORITY_STARTUP_RECONCILED revision=%d "
                                + "owner=java checkpoint_empty=true rust_map_invalidated=true "
                                + "checkpoint_live_match=not-applicable baseline_restore=skipped%n",
                        snapshot.revision());
            } else {
                throw new IllegalStateException(
                        "M3 Java-world startup has an unsupported receipt owner or retained Rust checkpoint");
            }
            return;
        }
        if (shouldTransferRustAuthorityToJavaAtStartup(
                durablePlayerActionAuthority,
                durableCommitRecoveryCapability,
                state.committedAuthorityOwner.persistedValue)) {
            if (shouldReconcileDisabledM3AuthorityStartup(
                    Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY),
                    Boolean.getBoolean(M3_TICK_GATE_PROPERTY))) {
                if (state.committedAuthorityOwner != AuthorityOwner.RUST) {
                    throw new IllegalStateException(
                            "M3 ungated Java startup cannot transfer an unknown world authority owner");
                }
                if (state.pendingSnapshot() != null) {
                    throw new IllegalStateException("M3 ungated Java startup cannot discard an unresolved Rust receipt");
                }
                if (state.encodedWorldAuthorityCheckpoint.isEmpty()) {
                    if (snapshot.revision() != 1) {
                        throw new IllegalStateException(
                                "M3 ungated Java startup cannot transfer a later Rust revision without its full checkpoint");
                    }
                } else {
                    boolean checkpointMatchesLiveWorld;
                    try {
                        checkpointMatchesLiveWorld = authorityCheckpointMatchesLiveWorldAtStartup(
                                server, state.encodedWorldAuthorityCheckpoint, snapshot);
                    } catch (RuntimeException | LinkageError invalidCheckpoint) {
                        throw new IllegalStateException(
                                "M3 Rust authority checkpoint could not be compared with the live world before ungated Java startup",
                                invalidCheckpoint);
                    }
                    requireJavaWorldAuthorityStartupCheckpointMatch(checkpointMatchesLiveWorld);
                }
                requireLiveWorldMatches(server, new BlockPos(snapshot.x(), snapshot.y(), snapshot.z()), snapshot);
            }
            state.clearAuthorityCheckpointBeforeJavaWrite(server, "durable-player-action-disabled-at-startup");
        }
        if (state.committedAuthorityOwner == AuthorityOwner.JAVA) {
            if (!state.encodedWorldAuthorityCheckpoint.isEmpty()) {
                throw new IllegalStateException("M3 Java-owned authority retained a Rust world checkpoint");
            }
            if (shouldReconcileDisabledM3AuthorityStartup(
                    Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY),
                    Boolean.getBoolean(M3_TICK_GATE_PROPERTY))) {
                if (state.pendingSnapshot() != null) {
                    throw new IllegalStateException("M3 ungated Java startup retained an unresolved world receipt");
                }
                BlockPos committedPosition = new BlockPos(snapshot.x(), snapshot.y(), snapshot.z());
                requireLiveWorldMatches(server, committedPosition, snapshot);
                System.out.printf(
                        "RS_FABRIC_M3_UNGATED_JAVA_OWNER_BASELINE_VERIFIED revision=%d "
                                + "live_receipt_match=true rust_baseline_restore=skipped tick_gate=false%n",
                        snapshot.revision());
                return;
            }
            boolean javaOwnedRevisionBaseline = shouldRestoreJavaOwnedWorldCommitBaseline(
                    durablePlayerActionAuthority,
                    Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY));
            if (javaOwnedRevisionBaseline) {
                // An earlier startup may have published the Java owner and stopped before its
                // canonical directory force. Make that publication durable before admitting ticks.
                try {
                    M3ParticipantDurabilityIo.forceCanonicalAndVerify(
                            participantPath(server), state.participantReadback());
                } catch (IOException failure) {
                    throw new IllegalStateException("M3 Java-owned startup participant could not be forced", failure);
                }
                System.out.printf(
                        "RS_FABRIC_M3_JAVA_OWNER_PARTICIPANT_VERIFIED revision=%d "
                                + "participant_file_force=true participant_directory_force=true "
                                + "canonical_path_readback=true%n",
                        snapshot.revision());
                restoreJavaOwnedWorldCommitBaseline(server, snapshot);
            } else {
                restoreRustWorldCommitBaseline(server, snapshot);
            }
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_JAVA_OWNER_BASELINE_RESTORED world_id=%s sequence=%d revision=%d "
                            + "dimension=%s position=%d,%d,%d after=%s after_state_id=%d checkpoint_present=false "
                            + "baseline_route=%s digest=%s%n",
                    snapshot.worldId(),
                    snapshot.sequence(),
                    snapshot.revision(),
                    snapshot.dimension(),
                    snapshot.x(),
                    snapshot.y(),
                    snapshot.z(),
                    snapshot.afterBlockId(),
                    snapshot.afterBlockStateId(),
                    javaOwnedRevisionBaseline ? "java-owner-revision" : "rust-world-commit",
                    snapshot.digest());
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=%d "
                            + "revision_baseline_restored=true rust_cells_restored=false "
                            + "rust_map_invalidated=true live_receipt_match_required=false%n",
                    snapshot.revision());
            return;
        }

        String quarantineReason = null;
        if (durableRustAuthorityRestore) {
            if (state.committedAuthorityOwner != AuthorityOwner.RUST) {
                throw new IllegalStateException("M3 durable receipt has no explicit Rust or Java authority owner");
            }
            if (state.encodedWorldAuthorityCheckpoint.isEmpty()) {
                if (snapshot.revision() != 1) {
                    throw new IllegalStateException("M3 later Rust checkpoint is missing after WAL reconciliation");
                }
                // A Rust-owned revision-one receipt can be reconstructed only after the exact
                // durable receipt has been restored into the fresh Rust gate below.
            } else if (!authorityCheckpointAtReceiptRevision(state.encodedWorldAuthorityCheckpoint, snapshot)) {
                quarantineReason = "checkpoint-revision-mismatch";
            } else if (!authorityCheckpointMatchesLiveWorldAtStartup(
                    server, state.encodedWorldAuthorityCheckpoint, snapshot)) {
                quarantineReason = "live-cell-mismatch";
            }
        }
        if (quarantineReason != null) {
            state.quarantineCheckpointAndRestoreJavaOwner(server, snapshot, quarantineReason);
            return;
        }

        BlockPos committedPosition = new BlockPos(snapshot.x(), snapshot.y(), snapshot.z());
        ServerWorld committedWorld = M3WorldDimension.resolve(server, snapshot.dimension());
        if (committedWorld == null) {
            throw new IllegalStateException("M3 committed mutation dimension failed to resolve after recovery");
        }
        committedWorld.getChunk(committedPosition.getX() >> 4, committedPosition.getZ() >> 4);
        if (!committedWorld.isChunkLoaded(committedPosition)) {
            throw new IllegalStateException("M3 committed mutation chunk failed to load after recovery");
        }
        if (state.committedAuthorityOwner == AuthorityOwner.RUST) {
            requireLiveWorldMatches(server, committedPosition, snapshot);
        }
        restoreRustWorldCommitBaseline(server, snapshot);
        if (durableRustAuthorityRestore) {
            if (state.committedAuthorityOwner == AuthorityOwner.RUST) {
                if (state.encodedWorldAuthorityCheckpoint.isEmpty() && snapshot.revision() == 1) {
                    Object reconstructed = invokeBridge(
                            "reconstructInitialM3WorldAuthorityCheckpoint",
                            new Class<?>[] {Object.class, String.class},
                            server,
                            rustWorldCommitBaselineEncoding(snapshot));
                    if (!(reconstructed instanceof String encodedCheckpoint)
                            || !validWorldAuthorityCheckpoint(encodedCheckpoint)
                            || !authorityCheckpointMatchesLiveWorld(server, encodedCheckpoint, null)) {
                        throw new IllegalStateException(
                                "Rust could not reconstruct the exact first-revision world authority checkpoint");
                    }
                    state.setWorldAuthorityCheckpoint(server, encodedCheckpoint);
                    persistAndVerify(
                            server,
                            state,
                            state.encodedCommittedReceipt,
                            state.encodedPendingReceipt,
                            "M3 initial authority checkpoint recovery");
                    System.out.printf(
                            "RS_FABRIC_M3_WORLD_AUTHORITY_INITIAL_CHECKPOINT_PERSISTED revision=1 cells=1 "
                                    + "participant_readback=true%n");
                }
            }
            if (state.committedAuthorityOwner == AuthorityOwner.RUST
                    && !state.encodedWorldAuthorityCheckpoint.isEmpty()) {
                boolean checkpointRestored = Boolean.TRUE.equals(invokeBridge(
                        "restoreM3WorldAuthorityCheckpoint",
                        new Class<?>[] {Object.class, String.class},
                        server,
                        state.encodedWorldAuthorityCheckpoint));
                if (!checkpointRestored) {
                    throw new IllegalStateException(
                            "Rust rejected the persisted M3 world authority checkpoint");
                }
                state.refreshWorldAuthorityCellIndex(server);
            }
        }
        M3DimensionScopedRecoveryProbe.verifyOtherDimensionsAfterRecovery(server, snapshot);
        System.out.printf(
                "RS_FABRIC_M3_WORLD_COMMIT_BASELINE_RESTORED world_id=%s sequence=%d revision=%d "
                        + "dimension=%s position=%d,%d,%d after=%s after_state_id=%d checkpoint_present=%s digest=%s%n",
                snapshot.worldId(),
                snapshot.sequence(),
                snapshot.revision(),
                snapshot.dimension(),
                snapshot.x(),
                snapshot.y(),
                snapshot.z(),
                snapshot.afterBlockId(),
                snapshot.afterBlockStateId(),
                !state.encodedWorldAuthorityCheckpoint.isEmpty(),
                snapshot.digest());
    }

    private void quarantineCheckpointAndRestoreJavaOwner(
            MinecraftServer server, Snapshot snapshot, String reason) {
        if (!encodedPendingReceipt.isEmpty() || !encodedRollbackReceipt.isEmpty()
                || pendingAuthorityOwner != AuthorityOwner.UNKNOWN || !encodedCommittedReceipt.equals(snapshot.encode())) {
            throw new IllegalStateException("M3 cannot quarantine a checkpoint with an unresolved participant");
        }
        M3WorldCommitPersistentState candidate = new M3WorldCommitPersistentState(encodedCommittedReceipt, "", "");
        candidate.committedAuthorityOwner = AuthorityOwner.JAVA;
        // Vanilla must not rewrite the previous cached state during a failed startup's final save.
        setDirty(false);
        try {
            M3ParticipantDurabilityIo.publishCandidateAndReadBackNow(
                    participantPath(server), encodeParticipantCandidate(candidate), candidate.participantReadback(), null);
        } catch (IOException failure) {
            throw new IllegalStateException("M3 Java ownership could not be durably published", failure);
        }
        setWorldAuthorityCheckpoint(server, "");
        committedAuthorityOwner = AuthorityOwner.JAVA;
        System.err.printf(
                "RS_FABRIC_M3_JAVA_OWNER_PARTICIPANT_PUBLISHED revision=%d participant_atomic_publish=true "
                        + "participant_file_force=true participant_directory_force=true participant_readback=true%n",
                snapshot.revision());
        System.err.printf(
                "RS_FABRIC_M3_WORLD_AUTHORITY_CHECKPOINT_QUARANTINED revision=%d reason=%s future_owner=java%n",
                snapshot.revision(),
                reason);
        restoreJavaOwnedWorldCommitBaseline(server, snapshot);
        System.out.printf(
                "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_OWNER_RESTORED revision=%d "
                        + "revision_baseline_restored=true rust_cells_restored=false "
                        + "rust_map_invalidated=true live_receipt_match_required=%s%n",
                snapshot.revision(),
                "incomplete-checkpoint".equals(reason));
    }

    private static void verifyMissingCheckpointRecoveryBaseline(
            MinecraftServer server, BlockPos position, Snapshot snapshot) {
        requireLiveWorldMatches(server, position, snapshot);
        ServerWorld world = M3WorldDimension.resolve(server, snapshot.dimension());
        Path region = M3WorldDimension.regionFile(server, world, new ChunkPos(position));
        try {
            forceCompletedRegionArtifact(region);
            BlockState saved = M3SavedChunkReadback.readBlock(region, position, Registries.BLOCK::containsId);
            if (!snapshot.afterBlockId().equals(Registries.BLOCK.getId(saved.getBlock()).toString())
                    || snapshot.afterBlockStateId() != Block.STATE_IDS.getRawId(saved)) {
                throw new IllegalStateException("M3 missing-checkpoint recovery requires an exact saved receipt cell");
            }
        } catch (IOException failure) {
            throw new IllegalStateException("M3 could not read the saved receipt cell for Java recovery", failure);
        }
        System.out.printf(
                "RS_FABRIC_M3_MISSING_CHECKPOINT_SAVED_RECEIPT_VERIFIED revision=%d dimension=%s "
                        + "position=%d,%d,%d block=%s state_id=%d region_file_force=true "
                        + "region_directory_force=true internal_chunk=true exact_chunk_entry=true%n",
                snapshot.revision(), snapshot.dimension(), snapshot.x(), snapshot.y(), snapshot.z(),
                snapshot.afterBlockId(), snapshot.afterBlockStateId());
    }

    private static void restoreJavaOwnedWorldCommitBaseline(MinecraftServer server, Snapshot snapshot) {
        boolean restored = Boolean.TRUE.equals(invokeBridge(
                "restoreM3JavaOwnedWorldCommitBaseline",
                new Class<?>[] {Object.class, String.class},
                server,
                rustWorldCommitBaselineEncoding(snapshot)));
        if (!restored) {
            throw new IllegalStateException("Rust rejected the revision-only Java-owned M3 baseline");
        }
        M3PlayerSessionBridge.useJavaOwnedRepeatActionsAtStartup();
    }

    private static void restoreRustWorldCommitBaseline(MinecraftServer server, Snapshot snapshot) {
        boolean restored = Boolean.TRUE.equals(invokeBridge(
                "restoreM3WorldCommitBaseline",
                new Class<?>[] {Object.class, String.class},
                server,
                rustWorldCommitBaselineEncoding(snapshot)));
        if (!restored) {
            throw new IllegalStateException("Rust rejected the checksummed M3 world commit baseline");
        }
    }

    static String rustWorldCommitBaselineEncoding(Snapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("M3 Rust baseline restoration requires a committed snapshot");
        }
        return snapshot.toRustWorldCommitReceipt().encode();
    }

    static boolean shouldRestoreJavaOwnedWorldCommitBaseline(
            boolean durablePlayerActionAuthority, boolean durableCommitRecoveryCapability) {
        return durablePlayerActionAuthority || durableCommitRecoveryCapability;
    }

    static boolean forceStartupRecoveryRegion(
            Path region, boolean resolvedToCommit, boolean previousCommitExists) throws IOException {
        if (!Files.notExists(region, LinkOption.NOFOLLOW_LINKS)) {
            M3FileSystemDurability.forceFileAndParent(region, M3FileSystemDurability.Artifact.REGION);
            return true;
        }
        if (resolvedToCommit || previousCommitExists) {
            throw new IOException("M3 WAL resolved to an existing commit without its exact region file");
        }
        M3FileSystemDurability.forceParentDirectory(region, M3FileSystemDurability.Artifact.REGION);
        return false;
    }

    /** Reconciles and restores the participant's persisted player-action position before the first Rust-time tick. */
    static void restorePlayerActionBaseline(MinecraftServer server) {
        restorePlayerActionBaseline(server, false);
    }

    static void reconcileJavaWorldAuthorityStartup(MinecraftServer server) {
        requireServerThread(server, "reconcile M3 Java-world authority startup");
        if (!shouldReconcileJavaWorldAuthorityStartup(
                Boolean.getBoolean("rsfabric.m3.tickGate"),
                Boolean.getBoolean("rsfabric.m3.javaWorldAuthority"),
                M3RuntimeProfileAdmission.isRustWorldTimeEnabled())) {
            throw new IllegalStateException("M3 Java-world authority startup is outside its configured tick mode");
        }
        restorePlayerActionBaseline(server, true);
    }

    /**
     * Transfers any persisted M3 Rust-owned cells to Java before the first ungated Java tick.
     * This is needed when an embedded launch resumes a world without constructing an M3 tick gate.
     */
    static void reconcileDisabledM3AuthorityStartup(MinecraftServer server) {
        requireServerThread(server, "reconcile M3 authority for ungated Java startup");
        if (!shouldReconcileDisabledM3AuthorityStartup(
                Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY),
                Boolean.getBoolean(M3_TICK_GATE_PROPERTY))) {
            throw new IllegalStateException("M3 ungated Java startup reconciliation is outside embedded Java mode");
        }
        if (Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                || M3RuntimeProfileAdmission.isRustWorldTimeEnabled()
                || Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            throw new IllegalStateException("M3 ungated startup test profile must use Java without Rust authority");
        }
        System.out.println(
                "RS_FABRIC_M3_STARTUP_AUTHORITY_PROFILE startup_authority=true tick_gate=false "
                        + "java_world_authority=false rust_world_time=false durable_player_action=false");
        restorePlayerActionBaseline(server, false);
    }

    static void injectLiveAuthorityCheckpointMismatchForTest(MinecraftServer server) {
        requireServerThread(server, "inject an M3 startup live-checkpoint mismatch");
        if (!Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY)
                || Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                || !Boolean.getBoolean(STARTUP_LIVE_CHECKPOINT_MISMATCH_TEST_PROPERTY)) {
            throw new IllegalStateException("M3 live-checkpoint mismatch injection is outside ungated startup");
        }
        BlockPos position = parsePlayerActionCrossTargetPositionForTest();
        M3WorldCommitPersistentState participant = state(server);
        AuthorityCell persistedCell = null;
        for (AuthorityCell cell : describeAuthorityCheckpointCells(
                server, participant.encodedWorldAuthorityCheckpoint)) {
            if (cell.position().equals(position)) {
                persistedCell = cell;
                break;
            }
        }
        if (participant.committedAuthorityOwner != AuthorityOwner.RUST
                || persistedCell == null
                || !"minecraft:overworld".equals(persistedCell.dimension())
                || !"minecraft:air".equals(persistedCell.blockId())) {
            throw new IllegalStateException("M3 live-checkpoint mismatch target is not Rust-owned and persisted");
        }
        ServerWorld world = server.getOverworld();
        if (world == null) {
            throw new IllegalStateException("M3 live-checkpoint mismatch has no loaded Overworld");
        }
        world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 live-checkpoint mismatch target chunk failed to load");
        }
        var chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!world.getBlockState(position).isAir()) {
            throw new IllegalStateException("M3 live-checkpoint mismatch fixture expected a saved Air block");
        }
        chunk.setBlockState(position, Blocks.STONE.getDefaultState(), false);
        chunk.setNeedsSaving(true);
        if (!world.getBlockState(position).isOf(Blocks.STONE)) {
            throw new IllegalStateException("M3 live-checkpoint mismatch fixture could not set live Stone");
        }
        System.out.printf(
                "RS_FABRIC_M3_STARTUP_LIVE_CHECKPOINT_MISMATCH_INJECTED saved_cell=minecraft:air "
                        + "live_cell=minecraft:stone position=%s%n",
                position);
    }

    static boolean shouldReconcileDisabledM3AuthorityStartup(boolean embeddedHostEnabled, boolean tickGateEnabled) {
        return embeddedHostEnabled && !tickGateEnabled;
    }

    static void preflightStartupWorldIdentity(MinecraftServer server) {
        if (server == null) {
            throw new IllegalStateException("M3 startup world identity preflight has no Minecraft server");
        }
        if (!Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY)) {
            throw new IllegalStateException("M3 startup world identity preflight is not enabled");
        }
        Throwable preflightFailure = null;
        boolean identityMatches = false;
        String validatedWorldId = null;
        try {
            Object activeWorldId = invokeBridge("m3StartupWorldId", new Class<?>[] {Object.class}, server);
            Path worldRoot = server.getSavePath(WorldSavePath.ROOT);
            if (activeWorldId instanceof String worldId) {
                M3WorldCommitPersistentState participant = readStartupParticipant(worldRoot);
                identityMatches = startupParticipantMatchesActiveWorld(worldId, participant);
                if (identityMatches) {
                    preflightStartupAuthorityCheckpoint(server, worldId, participant);
                    validatedWorldId = worldId;
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            preflightFailure = failure;
            identityMatches = false;
        }
        if (!identityMatches || preflightFailure != null) {
            synchronized (REJECTED_STARTUP_SERVERS) {
                REJECTED_STARTUP_SERVERS.put(server, Boolean.TRUE);
            }
            logStartupRefusalCause(
                    "preflight",
                    preflightFailure != null
                            ? preflightFailure
                            : new IllegalStateException("participant identity does not match the active world"));
            boolean rejectionRecordedByRuntime = false;
            try {
                rejectionRecordedByRuntime = Boolean.TRUE.equals(invokeBridge(
                        "rejectM3StartupWorldIdentity", new Class<?>[] {Object.class}, server));
            } catch (RuntimeException | LinkageError bridgeFailure) {
                if (preflightFailure == null) {
                    preflightFailure = bridgeFailure;
                } else {
                    preflightFailure.addSuppressed(bridgeFailure);
                }
            }
            if (preflightFailure == null) {
                System.err.printf(
                        "RS_FABRIC_M3_STARTUP_WORLD_IDENTITY_REJECTED before_world_load=true "
                                + "runtime_rejection_recorded=%s%n",
                        rejectionRecordedByRuntime);
            } else {
                System.err.printf(
                        "RS_FABRIC_M3_STARTUP_PREFLIGHT_REJECTED before_world_load=true "
                                + "runtime_rejection_recorded=%s failure=%s%n",
                        rejectionRecordedByRuntime,
                        preflightFailure.getClass().getSimpleName());
            }
            throw new IllegalStateException(
                    "M3 persisted startup identity or authority checkpoint failed pre-world-load validation",
                    preflightFailure);
        }
        System.out.printf(
                "RS_FABRIC_M3_STARTUP_WORLD_IDENTITY_VALIDATED before_world_load=true world_id=%s "
                        + "checkpoint_preflight=true%n",
                validatedWorldId);
    }

    static void observeUngatedStartupAuthorityForTest(MinecraftServer server, ServerPlayerEntity player) {
        requireServerThread(server, "observe ungated M3 startup authority for the protocol client");
        if (player == null
                || player.networkHandler == null
                || !shouldReconcileDisabledM3AuthorityStartup(
                        Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY),
                        Boolean.getBoolean(M3_TICK_GATE_PROPERTY))
                || !Boolean.getBoolean(PLAYER_ACTION_STARTUP_DISABLE_HANDOFF_PROBE_PROPERTY)) {
            throw new IllegalStateException("M3 ungated startup authority client probe is outside its test profile");
        }
        M3WorldCommitPersistentState participant = state(server);
        ServerWorld world = server.getOverworld();
        BlockPos primaryPosition = parseConfiguredPositionForTest(
                PLAYER_ACTION_PERSISTENCE_POSITION_PROPERTY,
                "M3 primary player-action position");
        BlockPos crossTargetPosition = parsePlayerActionCrossTargetPositionForTest();
        if (world == null
                || player.getWorld() != world
                || participant.committedAuthorityOwner != AuthorityOwner.JAVA
                || !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                || hasTrackedWorldAuthorityCellsFast(server)
                || !world.isChunkLoaded(primaryPosition)
                || !world.isChunkLoaded(crossTargetPosition)) {
            throw new IllegalStateException("M3 ungated startup authority lost its Java-owned live client cells");
        }
        BlockState primaryState = world.getBlockState(primaryPosition);
        BlockState crossTargetState = world.getBlockState(crossTargetPosition);
        if (!primaryState.isAir() || !crossTargetState.isOf(Blocks.STONE)) {
            throw new IllegalStateException(
                    "M3 ungated startup authority client cells differ from the persisted Air and handed-off Stone");
        }
        player.networkHandler.sendPacket(new BlockUpdateS2CPacket(primaryPosition, primaryState));
        player.networkHandler.sendPacket(new BlockUpdateS2CPacket(crossTargetPosition, crossTargetState));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_PERSISTENCE_RELOADED position=BlockPos{x=%d, y=%d, z=%d} "
                        + "block=minecraft:air state_id=0 loaded=true write=false view_match=true exact_player=true "
                        + "player_uuid=%s%n",
                primaryPosition.getX(),
                primaryPosition.getY(),
                primaryPosition.getZ(),
                player.getUuid());
        System.out.printf(
                "RS_FABRIC_M3_STARTUP_AUTHORITY_CLIENT_UPDATES revision=2 primary=%s primary_block=minecraft:air "
                        + "primary_state_id=%d cross_target=%s cross_block=minecraft:stone cross_state_id=%d "
                        + "participant_owner=java checkpoint_empty=true rust_cells=0 exact_player=true player_uuid=%s%n",
                primaryPosition.getX() + "," + primaryPosition.getY() + "," + primaryPosition.getZ(),
                Block.STATE_IDS.getRawId(primaryState),
                crossTargetPosition.getX() + "," + crossTargetPosition.getY() + "," + crossTargetPosition.getZ(),
                Block.STATE_IDS.getRawId(crossTargetState),
                player.getUuid());
    }

    /** Clears rejection state only after both vanilla shutdown and the Fabric stop callback complete. */
    public static boolean finishRejectedStartupShutdown(MinecraftServer server) {
        synchronized (REJECTED_STARTUP_SERVERS) {
            if (!REJECTED_STARTUP_SERVERS.containsKey(server)) {
                return false;
            }
            if (!REJECTED_STARTUP_STOP_CALLBACKS.containsKey(server)
                    || !REJECTED_STARTUP_SHUTDOWN_RETURNS.containsKey(server)) {
                return false;
            }
            REJECTED_STARTUP_STOP_CALLBACKS.remove(server);
            REJECTED_STARTUP_SHUTDOWN_RETURNS.remove(server);
            REJECTED_STARTUP_WORLD_LOADED_SERVERS.remove(server);
            REJECTED_STARTUP_SERVERS.remove(server);
            return true;
        }
    }

    /** Records normal completion of MinecraftServer.shutdown after vanilla has released its session. */
    public static boolean rejectedStartupVanillaShutdownReturned(MinecraftServer server) {
        synchronized (REJECTED_STARTUP_SERVERS) {
            if (!REJECTED_STARTUP_SERVERS.containsKey(server)) {
                return false;
            }
            REJECTED_STARTUP_SHUTDOWN_RETURNS.put(server, Boolean.TRUE);
            return REJECTED_STARTUP_STOP_CALLBACKS.containsKey(server);
        }
    }

    /** Records normal completion of the Fabric SERVER_STOPPED callback. */
    static boolean rejectedStartupLifecycleCallbackCompleted(MinecraftServer server) {
        synchronized (REJECTED_STARTUP_SERVERS) {
            if (!REJECTED_STARTUP_SERVERS.containsKey(server)) {
                return false;
            }
            REJECTED_STARTUP_STOP_CALLBACKS.put(server, Boolean.TRUE);
            return REJECTED_STARTUP_SHUTDOWN_RETURNS.containsKey(server);
        }
    }

    public static boolean isRejectedStartupServer(MinecraftServer server) {
        synchronized (REJECTED_STARTUP_SERVERS) {
            return REJECTED_STARTUP_SERVERS.containsKey(server);
        }
    }

    /** Returns whether a rejected M3 startup had already loaded its Minecraft world. */
    public static boolean rejectedStartupWorldWasLoaded(MinecraftServer server) {
        synchronized (REJECTED_STARTUP_WORLD_LOADED_SERVERS) {
            return REJECTED_STARTUP_WORLD_LOADED_SERVERS.containsKey(server);
        }
    }

    static void reconcileNonDurableJavaWorldTimeStartup(MinecraftServer server) {
        requireServerThread(server, "reconcile non-durable M3 Rust-world-time startup");
        if (!shouldReconcileNonDurableJavaWorldTimeStartup(
                Boolean.getBoolean("rsfabric.m3.tickGate"),
                Boolean.getBoolean("rsfabric.m3.javaWorldAuthority"),
                M3RuntimeProfileAdmission.isRustWorldTimeEnabled(),
                Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit"),
                Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY))) {
            throw new IllegalStateException(
                    "M3 non-durable Rust-world-time startup is outside its configured tick mode");
        }
        restorePlayerActionBaseline(server, false, true);
    }

    static boolean shouldReconcileJavaWorldAuthorityStartup(
            boolean tickGateEnabled, boolean javaWorldAuthority, boolean rustWorldTime) {
        return tickGateEnabled && javaWorldAuthority && !rustWorldTime;
    }

    static boolean shouldReconcileNonDurableJavaWorldTimeStartup(
            boolean tickGateEnabled,
            boolean javaWorldAuthority,
            boolean rustWorldTime,
            boolean durablePlayerActionAuthority,
            boolean durableCommitRecoveryCapability) {
        return tickGateEnabled
                && javaWorldAuthority
                && rustWorldTime
                && !durablePlayerActionAuthority
                && !durableCommitRecoveryCapability;
    }

    static void requireJavaWorldAuthorityStartupCheckpointMatch(boolean checkpointMatchesLiveWorld) {
        if (!checkpointMatchesLiveWorld) {
            throw new IllegalStateException(
                    "M3 persisted Rust authority checkpoint does not match the live world before Java startup");
        }
    }

    private static void restorePlayerActionBaseline(
            MinecraftServer server, boolean javaWorldAuthorityWithoutRustWorldTime) {
        restorePlayerActionBaseline(server, javaWorldAuthorityWithoutRustWorldTime, false);
    }

    private static void restorePlayerActionBaseline(
            MinecraftServer server,
            boolean javaWorldAuthorityWithoutRustWorldTime,
            boolean nonDurableJavaWorldTimeStartup) {
        requireServerThread(server, "restore an M3 player-action commit baseline");
        M3WorldCommitPersistentState participant = state(server);
        requireStartupWorldIdentity(server, participant);
        Snapshot latest = participant.latestSnapshot();
        if (latest == null) {
            if (nonDurableJavaWorldTimeStartup) {
                restoreBaseline(server, null, false, true, true);
            }
            return;
        }
        if (!M3WorldDimension.isSupported(latest.dimension()) || latest.worldId() == null) {
            throw new IllegalStateException("M3 player-action baseline has no matching supported saved dimension");
        }
        BlockPos position = new BlockPos(latest.x(), latest.y(), latest.z());
        ServerWorld world = M3WorldDimension.resolve(server, latest.dimension());
        if (world == null) {
            throw new IllegalStateException("M3 player-action baseline dimension is unavailable");
        }
        world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!world.isChunkLoaded(position)) {
            throw new IllegalStateException("M3 player-action baseline chunk failed to load before the first tick");
        }
        boolean startupDisableProbe = Boolean.getBoolean(PLAYER_ACTION_STARTUP_DISABLE_HANDOFF_PROBE_PROPERTY);
        BlockPos startupProbePosition = null;
        if (startupDisableProbe) {
            startupProbePosition = parsePlayerActionCrossTargetPositionForTest();
            if (Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                    || participant.committedAuthorityOwner != AuthorityOwner.RUST
                    || participant.encodedWorldAuthorityCheckpoint.isEmpty()
                    || !participant.hasWorldAuthorityCell(
                            server, M3WorldDimension.OVERWORLD, startupProbePosition)) {
                throw new IllegalStateException(
                        "M3 startup-disable probe requires a persisted Rust-owned cross-target checkpoint");
            }
        }
        restoreBaseline(
                server,
                position,
                javaWorldAuthorityWithoutRustWorldTime,
                nonDurableJavaWorldTimeStartup,
                true);
        if (startupDisableProbe) {
            exerciseStartupDisableJavaOwnershipHandoffForTest(server, world, startupProbePosition, latest);
        }
    }

    /**
     * Logs why startup is refused, with the full cause chain. Refusals used to surface only as a
     * fixed message, so an operator could not tell a torn participant from a missing player file.
     */
    static void logStartupRefusalCause(String site, Throwable failure) {
        StringBuilder chain = new StringBuilder();
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 6; depth++) {
            if (chain.length() > 0) {
                chain.append(" <- ");
            }
            chain.append(current.getClass().getName());
            if (current.getMessage() != null) {
                chain.append(": ").append(current.getMessage().replace('\n', ' '));
            }
            current = current.getCause();
        }
        System.err.printf("RS_FABRIC_M3_STARTUP_REFUSAL_CAUSE site=%s chain=%s%n", site, chain);
    }

    static void rejectStartupAfterWorldLoad(MinecraftServer server, Throwable startupFailure) {
        logStartupRefusalCause("after-world-load", startupFailure);
        synchronized (REJECTED_STARTUP_SERVERS) {
            REJECTED_STARTUP_SERVERS.put(server, Boolean.TRUE);
        }
        synchronized (REJECTED_STARTUP_WORLD_LOADED_SERVERS) {
            REJECTED_STARTUP_WORLD_LOADED_SERVERS.put(server, Boolean.TRUE);
        }
        boolean rejectionRecordedByRuntime = false;
        try {
            rejectionRecordedByRuntime = Boolean.TRUE.equals(invokeBridge(
                    "rejectM3StartupWorldIdentity", new Class<?>[] {Object.class}, server));
        } catch (RuntimeException | LinkageError bridgeFailure) {
            startupFailure.addSuppressed(bridgeFailure);
        }
        System.err.printf(
                "RS_FABRIC_M3_STARTUP_AFTER_WORLD_LOAD_REJECTED after_world_load=true before_first_tick=true "
                        + "world_saves_disabled=true runtime_rejection_recorded=%s failure=%s%n",
                rejectionRecordedByRuntime,
                startupFailure.getClass().getSimpleName());
    }

    private static BlockPos parsePlayerActionCrossTargetPositionForTest() {
        return parseConfiguredPositionForTest(
                PLAYER_ACTION_CROSS_TARGET_POSITION_PROPERTY,
                "M3 startup-disable cross-target position");
    }

    private static BlockPos parseConfiguredPositionForTest(String property, String description) {
        String encoded = System.getProperty(property, "");
        String[] fields = encoded.split(",", -1);
        if (fields.length != 3) {
            throw new IllegalStateException(description + " is not an exact x,y,z triplet");
        }
        try {
            int x = Integer.parseInt(fields[0]);
            int y = Integer.parseInt(fields[1]);
            int z = Integer.parseInt(fields[2]);
            if (!validPosition(x, y, z)) {
                throw new IllegalStateException(description + " is outside world bounds");
            }
            return new BlockPos(x, y, z);
        } catch (NumberFormatException error) {
            throw new IllegalStateException(description + " is malformed", error);
        }
    }

    private static void exerciseStartupDisableJavaOwnershipHandoffForTest(
            MinecraftServer server, ServerWorld world, BlockPos position, Snapshot expected) {
        M3WorldCommitPersistentState participant = state(server);
        boolean ungatedJavaStartup = shouldReconcileDisabledM3AuthorityStartup(
                Boolean.getBoolean(M3_STARTUP_AUTHORITY_PROPERTY),
                Boolean.getBoolean(M3_TICK_GATE_PROPERTY));
        boolean writeGuardInstalled = FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled();
        if (position == null
                || expected == null
                || expected.revision() != 2
                || writeGuardInstalled == ungatedJavaStartup
                || Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || participant.committedAuthorityOwner != AuthorityOwner.JAVA
                || !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                || hasTrackedWorldAuthorityCellsFast(server)
                || rustWorldAuthorityAvailable(server)
                || !world.getBlockState(position).isAir()) {
            throw new IllegalStateException(
                    "M3 startup-disable handoff did not restore a Java-owned Air checkpoint before the setter");
        }

        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        BlockState stone = Blocks.STONE.getDefaultState();
        boolean setterResult = world.setBlockState(position, stone, Block.NOTIFY_ALL);
        M3WorldCommitPersistentState persisted = readPersistedState(server);
        if (!setterResult
                || !world.getBlockState(position).equals(stone)
                || persisted == null
                || !hasExactCommittedReceipt(persisted, expected)
                || persisted.committedAuthorityOwner != AuthorityOwner.JAVA
                || !persisted.encodedWorldAuthorityCheckpoint.isEmpty()) {
            throw new IllegalStateException(
                    "M3 startup-disabled Java setter did not preserve the transferred participant receipt");
        }
        if (ungatedJavaStartup) {
            chunk.setNeedsSaving(true);
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_ACTION_STARTUP_DISABLED_AUTHORITY_HANDOFF revision=2 "
                            + "position=%d,%d,%d block=minecraft:stone state_id=%d durable_property=false "
                            + "guard_installed=false "
                            + "participant_owner=java rust_checkpoint_transferred=true setter_result=true "
                            + "region_force=deferred-to-shutdown region_readback=external-post-shutdown%n",
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    Block.STATE_IDS.getRawId(stone));
            return;
        }
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        chunk.setNeedsSaving(true);
        if (!storage.rsfabric$saveChunkSynchronously(chunk) || chunk.needsSaving()) {
            throw new IllegalStateException("M3 startup-disabled Java-owned Stone chunk did not save cleanly");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:stone",
                    Block.STATE_IDS.getRawId(stone),
                    "startup-runtime-disable-authority-handoff");
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 startup-disabled Java-owned Stone was not forced and read back", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_STARTUP_DISABLE_HANDOFF revision=2 position=%d,%d,%d "
                        + "durable_property=false guard_installed=true participant_owner=java "
                        + "rust_checkpoint_transferred=true setter_result=true region_force=true region_readback=true%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                setterResult);
    }

    /**
     * Called after Vanilla's save loop returns and the post-save storage worker barrier and exact-region
     * force/readback have completed. Durable player-action receipts publish their immutable participant
     * candidate on a bounded worker; ordinary marker receipts revalidate the participant already forced
     * by their exact chunk-save callback.
     */
    public static boolean acknowledgeAfterSuccessfulExactSave(MinecraftServer server, boolean globalFlush) {
        requireServerThread(server, "acknowledge an M3 durable commit");
        M3WorldCommitPersistentState participant = state(server);
        Snapshot expected = participant.committedSnapshot();
        PendingReceiptParticipantIo inFlight = participant.pendingReceiptParticipantIo;
        if (inFlight != null) {
            if (inFlight.server() != server
                    || inFlight.participant() != participant
                    || expected == null
                    || !expected.equals(inFlight.expected())) {
                throw new IllegalStateException("M3 participant I/O no longer identifies the committed receipt");
            }
            return false;
        }
        if (participant.durableCommitIoFence.participantReadbackFailureLatched()) {
            Snapshot failed = participant.committedSnapshot();
            System.err.printf(
                    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_RETRY_BLOCKED revision=%d "
                            + "durable_receipt=false tick_fence_held=true restart_reconciliation_required=true%n",
                    failed == null ? 0 : failed.revision());
            return false;
        }
        if (participant.pendingSnapshot() != null) {
            Snapshot pending = participant.pendingSnapshot();
            participant.deferredAsyncRegionSaveReceipt = pending.encode();
            participant.deferredAsyncRegionSaveGlobalFlush = globalFlush;
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=%d "
                            + "reason=exact-chunk-write-future-pending%n",
                    pending.revision());
            return false;
        }
        if (expected == null) {
            M3PlayerSessionBridge.rejectPendingDurablePlayerActionOutboundWithoutReceipt(
                    server, "player-action-packet-gate-has-no-committed-snapshot");
            return false;
        }
        if (expected.playerInventoryTransition() != null
                && participant.durableCommitIoFence.playerDataReadbackPending()) {
            participant.deferredAsyncRegionSaveReceipt = expected.encode();
            participant.deferredAsyncRegionSaveGlobalFlush = globalFlush;
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=%d "
                            + "reason=playerdata-force-and-readback-pending%n",
                    expected.revision());
            return false;
        }
        if (expected.playerInventoryTransition() != null
                && !participant.forcedPlayerDataReadbackReceipt.startsWith(expected.encode() + "|")) {
            M3PlayerSessionBridge.rejectPendingDurablePlayerActionOutboundWithoutReceipt(
                    server, "player-action-packet-gate-has-no-matching-forced-playerdata-readback");
            return false;
        }
        if (!expected.encode().equals(participant.forcedIntentReceipt)
                || !expected.encode().equals(participant.forcedRegionReceipt)
                || !expected.encode().equals(participant.forcedRegionReadbackReceipt)) {
            M3PlayerSessionBridge.rejectPendingDurablePlayerActionOutboundWithoutReceipt(
                    server, "player-action-packet-gate-has-no-matching-forced-receipt");
            // A restored baseline has already passed startup WAL/chunk reconciliation and was
            // accepted by Rust as durable. Its force proofs belong to the process that committed
            // it, so there is no new candidate for this process to acknowledge.
            return false;
        }
        ServerWorld world = M3WorldDimension.resolve(server, expected.dimension());
        if (world == null) {
            throw new IllegalStateException("M3 commit participant has no matching supported dimension");
        }
        BlockPos position = new BlockPos(expected.x(), expected.y(), expected.z());
        long chunkPos = new ChunkPos(position).toLong();
        if (M3UnsafeWorldSaveGuard.shouldDeferWorldSaveReplay(server, world)
                || M3UnsafeWorldSaveGuard.isAwaitingChunkPersistence(server, world, chunkPos)
                || M3UnsafeWorldSaveGuard.hasFailedChunkPersistence(server, world, chunkPos)) {
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=%d reason=exact-chunk-save-incomplete%n",
                    expected.revision());
            return false;
        }
        // recordSuccessfulChunkSave already validated this exact live chunk after its completed,
        // forced region write. Vanilla may unload it during the surrounding world save, so only
        // repeat the live-state check while the chunk remains resident; never reload an unloaded
        // chunk solely to acknowledge the proof already recorded above.
        if (world.isChunkLoaded(position)) {
            Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
            if (chunk.needsSaving()) {
                System.out.printf(
                        "RS_FABRIC_M3_WORLD_DURABILITY_DEFERRED revision=%d reason=chunk-remains-dirty%n",
                        expected.revision());
                return false;
            }
            requireLiveWorldMatches(server, position, expected);
        }
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            return acceptPersistedMarkerReceiptAfterExactSave(server, participant, expected, globalFlush);
        }
        scheduleReceiptParticipantReadback(server, participant, expected, globalFlush);
        return false;
    }

    private static boolean acceptPersistedMarkerReceiptAfterExactSave(
            MinecraftServer server,
            M3WorldCommitPersistentState participant,
            Snapshot expected,
            boolean globalFlush) {
        M3WorldCommitPersistentState persisted = readPersistedState(server);
        if (!hasExactCommittedReceipt(persisted, expected)
                || !participant.encodedWorldAuthorityCheckpoint.equals(
                        persisted.encodedWorldAuthorityCheckpoint)
                || participant.committedAuthorityOwner != persisted.committedAuthorityOwner
                || participant.pendingAuthorityOwner != persisted.pendingAuthorityOwner) {
            throw new IllegalStateException(
                    "M3 synchronously forced marker participant does not contain the exact receipt/checkpoint/owner");
        }
        participant.forcedReceiptParticipantFile = expected.encode();
        participant.forcedReceiptRegionFile = expected.encode();
        System.out.printf(
                "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision=%d "
                        + "participant_file_force=true participant_directory_force=true "
                        + "region_file_force=true region_directory_force=true "
                        + "region_force_worker_completed=true exact_region_chunk_readback=true digest=%s%n",
                expected.revision(),
                expected.digest());
        acceptDurableReceiptAfterParticipantReadback(server, participant, expected, globalFlush);
        return true;
    }

    private static void scheduleReceiptParticipantReadback(
            MinecraftServer server,
            M3WorldCommitPersistentState participant,
            Snapshot expected,
            boolean globalFlush) {
        Path participantFile = participantPath(server).toAbsolutePath().normalize();
        byte[] candidateNbt = participant.pendingReceiptParticipantCandidate;
        if (candidateNbt == null || candidateNbt.length == 0) {
            throw new IllegalStateException("M3 committed receipt has no immutable participant candidate");
        }
        String expectedCheckpoint = participant.encodedWorldAuthorityCheckpoint;
        AuthorityOwner expectedCommittedAuthorityOwner = participant.committedAuthorityOwner;
        AuthorityOwner expectedPendingAuthorityOwner = participant.pendingAuthorityOwner;
        ParticipantReadback expectedReadback = new ParticipantReadback(
                expected.encode(),
                "",
                "",
                expectedCheckpoint,
                expectedCommittedAuthorityOwner.persistedValue,
                expectedPendingAuthorityOwner.persistedValue,
                "");
        byte[] immutableCandidate = candidateNbt.clone();
        beginParticipantReadbackIo(server);
        System.out.printf(
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IO_QUEUED sequence=%d revision=%d "
                        + "participant_file=%s candidate_bytes=%d candidate_write_force_readback_worker=true "
                        + "atomic_publish_after_candidate_force=true canonical_wal_preserved=true "
                        + "server_thread_wait=false receipt_deferred=true%n",
                expected.sequence(),
                expected.revision(),
                participantFile.getFileName(),
                immutableCandidate.length);
        System.out.flush();
        CompletableFuture<ParticipantReadback> future = M3ParticipantDurabilityIo.publishCandidateAndReadBack(
                participantFile, immutableCandidate, expectedReadback);
        PendingReceiptParticipantIo pending =
                new PendingReceiptParticipantIo(
                        server,
                        participant,
                        expected,
                        expectedCheckpoint,
                        expectedCommittedAuthorityOwner,
                        expectedPendingAuthorityOwner,
                        globalFlush,
                        future);
        participant.pendingReceiptParticipantIo = pending;
        participant.pendingReceiptParticipantCandidate = null;
        participant.forcedReceiptParticipantFile = "";
        participant.forcedReceiptRegionFile = "";
        future.whenComplete((readback, error) -> {
            try {
                server.send(new net.minecraft.server.ServerTask(
                        server.getTicks(),
                        () -> completeReceiptParticipantReadback(pending, readback, error)));
            } catch (RuntimeException queueError) {
                System.err.printf(
                        "RS_FABRIC_M3_PARTICIPANT_DURABILITY_COMPLETION_QUEUE_FAILED revision=%d "
                                + "error=%s durable_receipt=false server_shutdown_requested=true "
                                + "wal_reconciliation_required=true%n",
                        expected.revision(),
                        queueError.getClass().getName());
                server.stop(false);
            }
        });
    }

    private static void completeReceiptParticipantReadback(
            PendingReceiptParticipantIo pending, ParticipantReadback readback, Throwable workerFailure) {
        MinecraftServer server = pending.server();
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("M3 participant readback completion must run on the server thread");
        }
        M3WorldCommitPersistentState participant = state(server);
        if (participant != pending.participant()
                || participant.pendingReceiptParticipantIo != pending
                || pending.future() == null) {
            M3WorldCommitPersistentState failedParticipant = pending.participant();
            failedParticipant.pendingReceiptParticipantIo = null;
            failedParticipant.durableCommitIoFence.latchParticipantReadbackFailure();
            System.err.printf(
                    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_IDENTITY_FAILED revision=%d "
                            + "durable_receipt=false restart_reconciliation_required=true%n",
                    pending.expected().revision());
            server.stop(false);
            return;
        }
        markParticipantReadbackIoCompleted(server);
        boolean receiptAccepted = false;
        try {
            participant.pendingReceiptParticipantIo = null;
            if (workerFailure != null) {
                Throwable cause = workerFailure instanceof java.util.concurrent.CompletionException
                                && workerFailure.getCause() != null
                        ? workerFailure.getCause()
                        : workerFailure;
                throw new IllegalStateException("M3 participant force/readback worker failed", cause);
            }
            Snapshot expected = pending.expected();
            if (readback == null
                    || !expected.equals(participant.committedSnapshot())
                    || participant.pendingSnapshot() != null
                    || !expected.encode().equals(readback.committedReceipt())
                    || !readback.pendingReceipt().isEmpty()
                    || !readback.rollbackReceipt().isEmpty()
                    || !pending.expectedCheckpoint().equals(participant.encodedWorldAuthorityCheckpoint)
                    || !pending.expectedCheckpoint().equals(readback.worldAuthorityCheckpoint())
                    || participant.committedAuthorityOwner != pending.expectedCommittedAuthorityOwner()
                    || participant.pendingAuthorityOwner != pending.expectedPendingAuthorityOwner()
                    || !pending.expectedCommittedAuthorityOwner().persistedValue.equals(
                            readback.committedAuthorityOwner())
                    || !pending.expectedPendingAuthorityOwner().persistedValue.equals(
                            readback.pendingAuthorityOwner())) {
                throw new IllegalStateException(
                        "M3 participant readback does not contain the exact committed receipt/checkpoint/authority owner with a cleared WAL");
            }
            if (!expected.encode().equals(participant.forcedRegionReceipt)
                    || !expected.encode().equals(participant.forcedRegionReadbackReceipt)) {
                throw new IllegalStateException("M3 participant readback lost its exact forced-region proof");
            }
            participant.forcedReceiptParticipantFile = expected.encode();
            participant.forcedReceiptRegionFile = expected.encode();
            System.out.printf(
                    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_READBACK_COMPLETED sequence=%d revision=%d "
                            + "participant_file_force=true participant_directory_force=true "
                            + "persisted_state_readback=true participant_wal_cleared=true "
                            + "candidate_atomic_publish=true canonical_path_readback=true "
                            + "region_file_force=true region_directory_force=true "
                            + "worker_thread=%s%n",
                    expected.sequence(),
                    expected.revision(),
                    readback.workerThreadName());
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_CHUNK_SAVED revision=%d chunk_x=%d chunk_z=%d "
                            + "region_worker_complete=true region_file_force=true region_directory_force=true "
                            + "participant_file_force=true participant_directory_force=true participant_readback=true "
                            + "pending_wal_cleared=true digest=%s%n",
                    expected.revision(),
                    expected.x() >> 4,
                    expected.z() >> 4,
                    expected.digest());
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_RECEIPT_ARTIFACTS_FORCED revision=%d "
                            + "participant_file_force=true participant_directory_force=true "
                            + "region_file_force=true region_directory_force=true "
                            + "region_force_worker_completed=true exact_region_chunk_readback=true digest=%s%n",
                    expected.revision(), expected.digest());
            acceptDurableReceiptAfterParticipantReadback(server, participant, expected, pending.globalFlush());
            receiptAccepted = true;
        } catch (RuntimeException error) {
            participant.durableCommitIoFence.latchParticipantReadbackFailure();
            System.err.printf(
                    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILURE_LATCHED revision=%d "
                            + "tick_fence_held=true receipt_retry_blocked=true restart_reconciliation_required=true%n",
                    pending.expected().revision());
            System.err.printf(
                    "RS_FABRIC_M3_PARTICIPANT_DURABILITY_FAILED revision=%d error=%s message=%s "
                            + "durable_receipt=false restart_reconciliation_required=true%n",
                    pending.expected().revision(),
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
            server.stop(false);
        } finally {
            participant.pendingReceiptParticipantIo = null;
            if (receiptAccepted) {
                releaseParticipantReadbackIoFence(server);
            }
        }
        if (receiptAccepted) {
            try {
                // This continuation previously ran immediately after synchronous receipt acceptance.
                // Keep it behind the same async receipt boundary so test-only ownership handoff and
                // subsequent Java writes cannot run before the participant file is proven durable.
                runRuntimeDisableJavaOwnershipHandoffProbeAfterDurableAck(server);
            } catch (RuntimeException error) {
                System.err.printf(
                        "RS_FABRIC_M3_POST_ACK_HANDOFF_PROBE_FAILED error=%s message=%s%n",
                        error.getClass().getName(),
                        String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
                server.stop(false);
            }
        }
    }

    private static void acceptDurableReceiptAfterParticipantReadback(
            MinecraftServer server,
            M3WorldCommitPersistentState participant,
            Snapshot expected,
            boolean globalFlush) {
        if (!expected.encode().equals(participant.forcedReceiptParticipantFile)
                || !expected.encode().equals(participant.forcedReceiptRegionFile)) {
            throw new IllegalStateException("M3 participant and region lack matching final force proofs");
        }
        String encoded = expected.toRustWorldCommitReceipt().encode();
        Object response = invokeBridge(
                "recordM3WorldDurableReceipt",
                new Class<?>[] {Object.class, String.class},
                server,
                encoded);
        if (("RSFM3ACK|1|replayed|" + encoded).equals(response)) {
            return;
        }
        if (response instanceof String status && status.startsWith("RSFM3ACK|1|refresh|")) {
            throw new IllegalStateException("An already committed M3 revision requires a world snapshot refresh");
        }
        if (!("RSFM3ACK|1|accepted|" + encoded).equals(response)) {
            throw new IllegalStateException("Rust rejected the exact-participant M3 world commit receipt");
        }
        // Rust has durably accepted this exact revision. Consume its process-local force
        // proofs so later ordinary Minecraft saves do not replay the same durable receipt;
        // staging a subsequent revision installs a fresh set of proofs.
        participant.forcedIntentReceipt = "";
        participant.forcedRegionReceipt = "";
        participant.forcedRegionReadbackReceipt = "";
        participant.forcedReceiptParticipantFile = "";
        participant.forcedReceiptRegionFile = "";
        participant.forcedPlayerDataReadbackReceipt = "";
        M3EvidenceLog.printLine(
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT_SCOPE sequence=%d revision=%d "
                        + "receipt_scope=exact_participant_artifacts completion_scope=dimension_storage_io_barrier "
                        + "whole_world_flush_required=false global_flush=%s "
                        + "dimension_storage_io_barrier_completed=true exact_marker_chunk_forced=true "
                        + "participant_and_region_forced=true "
                        + "playerdata_forced_if_transition=true persisted_state_readback=true",
                expected.sequence(),
                expected.revision(),
                globalFlush);
        M3EvidenceLog.printLine(
                "RS_FABRIC_M3_WORLD_DURABLE_RECEIPT world_id=%s sequence=%d revision=%d "
                        + "dimension=%s position=%d,%d,%d after=%s after_state_id=%d "
                        + "global_flush=%s dimension_storage_io_barrier_completed=true "
                        + "exact_marker_chunk_forced=true participant_readback=true "
                        + "participant_wal_cleared=true "
                        + "participant_file_force=true "
                        + "participant_directory_force=true region_file_force=true region_directory_force=true "
                        + "receipt_participant_file_force=true receipt_participant_directory_force=true "
                        + "receipt_region_file_force=true receipt_region_directory_force=true "
                        + "chunk_clean_at_region_save=true digest=%s durable=true",
                expected.worldId(),
                expected.sequence(),
                expected.revision(),
                expected.dimension(),
                expected.x(),
                expected.y(),
                expected.z(),
                expected.afterBlockId(),
                expected.afterBlockStateId(),
                globalFlush,
                expected.digest());
        M3PlayerSessionBridge.releaseDurablePlayerActionOutbound(server, expected);
    }

    /** Finalizes the exact save only after both Vanilla's save return and its worker future complete. */
    public static boolean acknowledgeAfterAsynchronousExactChunkWrite(MinecraftServer server) {
        requireServerThread(server, "acknowledge an asynchronously completed M3 chunk save");
        M3WorldCommitPersistentState participant = state(server);
        String deferredReceipt = participant.deferredAsyncRegionSaveReceipt;
        if (deferredReceipt.isEmpty()
                || participant.pendingSnapshot() != null
                || participant.durableCommitIoFence.playerDataReadbackPending()) {
            return false;
        }
        Snapshot committed = participant.committedSnapshot();
        if (committed == null || !deferredReceipt.equals(committed.encode())) {
            participant.deferredAsyncRegionSaveReceipt = "";
            participant.deferredAsyncRegionSaveGlobalFlush = false;
            return false;
        }
        boolean globalFlush = participant.deferredAsyncRegionSaveGlobalFlush;
        participant.deferredAsyncRegionSaveReceipt = "";
        participant.deferredAsyncRegionSaveGlobalFlush = false;
        return acknowledgeAfterSuccessfulExactSave(server, globalFlush);
    }

    /** Runs the test-only runtime-disable probe after the exact storage future has been released. */
    public static void runRuntimeDisableJavaOwnershipHandoffProbeAfterDurableAck(MinecraftServer server) {
        requireServerThread(server, "run the post-acknowledgement M3 ownership handoff probe");
        M3WorldCommitPersistentState participant = state(server);
        if (participant.durableCommitIoFence.regionWritePending()) {
            throw new IllegalStateException("M3 post-acknowledgement handoff started before exact region I/O completed");
        }
        beginExactRegionWriteCompletionHandling(server);
        try {
            if (!Boolean.getBoolean(PLAYER_ACTION_RUNTIME_DISABLE_HANDOFF_PROBE_PROPERTY)) {
                return;
            }
            Snapshot expected = participant.committedSnapshot();
            if (expected == null || expected.revision() != 2) {
                return;
            }
            ServerWorld world = server.getOverworld();
            if (world == null || !"minecraft:overworld".equals(expected.dimension())) {
                throw new IllegalStateException("M3 runtime-disable handoff probe has no matching overworld");
            }
            exerciseRuntimeDisableJavaOwnershipHandoffForTest(
                    server, world, new BlockPos(expected.x(), expected.y(), expected.z()), expected);
        } finally {
            releaseExactRegionWriteTickFence(server);
        }
    }

    private static void exerciseRuntimeDisableJavaOwnershipHandoffForTest(
            MinecraftServer server, ServerWorld world, BlockPos position, Snapshot expected) {
        if (server == null
                || world == null
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                || expected == null
                || expected.revision() != 2
                || !server.isOnThread()) {
            throw new IllegalStateException("M3 runtime-disable handoff probe has no exact revision-two server target");
        }
        M3WorldCommitPersistentState participant = state(server);
        if (participant.pendingSnapshot() != null
                || participant.committedAuthorityOwner != AuthorityOwner.RUST
                || !participant.hasWorldAuthorityCell(server, expected.dimension(), position)
                || !Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")) {
            throw new IllegalStateException("M3 runtime-disable handoff probe has no settled Rust-owned target");
        }

        System.clearProperty(PLAYER_ACTION_RUNTIME_DISABLE_HANDOFF_PROBE_PROPERTY);
        System.clearProperty("rsfabric.m3.playerActionDurableCommit");
        System.err.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_DURABLE_COMMIT_PROPERTY_CLEARED_AFTER_RUST_DURABLE_ACK "
                        + "revision=%d position=%d,%d,%d property_enabled=false guard_installed=%s "
                        + "exact_write_future_pending=false tick_fence_held=%s%n",
                expected.revision(),
                position.getX(),
                position.getY(),
                position.getZ(),
                FrontendMixinConfigPlugin.m3PlayerActionWorldWriteGuardInstalled(),
                participant.durableCommitIoFence.shouldDeferTick());

        String injectedFailure = System.getProperty(PLAYER_ACTION_HANDOFF_FAILURE_INJECTION_PROPERTY);
        if (injectedFailure != null) {
            exerciseFailedRuntimeDisableHandoffForTest(server, world, position, expected, injectedFailure);
            return;
        }

        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        BlockState stone = Blocks.STONE.getDefaultState();
        boolean setterResult = world.setBlockState(position, stone, Block.NOTIFY_ALL);
        M3WorldCommitPersistentState persisted = readPersistedState(server);
        if (!setterResult
                || !world.getBlockState(position).equals(stone)
                || persisted == null
                || !hasExactCommittedReceipt(persisted, expected)
                || persisted.committedAuthorityOwner != AuthorityOwner.JAVA
                || !persisted.encodedWorldAuthorityCheckpoint.isEmpty()
                || participant.committedAuthorityOwner != AuthorityOwner.JAVA
                || !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                || hasTrackedWorldAuthorityCellsFast(server)
                || rustWorldAuthorityAvailable(server)) {
            throw new IllegalStateException(
                    "M3 runtime-disable Java write did not persist the Rust-to-Java ownership transfer first");
        }

        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        chunk.setNeedsSaving(true);
        if (!storage.rsfabric$saveChunkSynchronously(chunk) || chunk.needsSaving()) {
            throw new IllegalStateException("M3 runtime-disable Java-owned Stone chunk did not save cleanly");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:stone",
                    Block.STATE_IDS.getRawId(stone),
                    "runtime-disable-authority-handoff");
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 runtime-disable Java-owned Stone was not forced and read back", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_AUTHORITY_HANDOFF_AFTER_DISABLE revision=%d "
                        + "position=%d,%d,%d block=minecraft:stone state_id=%d "
                        + "participant_owner=java participant_readback=true checkpoint_empty=true "
                        + "rust_map_invalidated=true setter_result=%s region_force=true region_readback=true "
                        + "tick_fence_held=%s%n",
                expected.revision(),
                position.getX(),
                position.getY(),
                position.getZ(),
                Block.STATE_IDS.getRawId(stone),
                setterResult,
                participant.durableCommitIoFence.shouldDeferTick());
    }

    private static void exerciseFailedRuntimeDisableHandoffForTest(
            MinecraftServer server, ServerWorld world, BlockPos position, Snapshot expected, String failureStage) {
        if (!Set.of("participant-force", "participant-readback", "rust-invalidation").contains(failureStage)
                || !"minecraft:air".equals(expected.afterBlockId())
                || expected.afterBlockStateId() != 0) {
            throw new IllegalStateException("M3 handoff failure probe has an unsupported stage or baseline");
        }
        BlockState stone = Blocks.STONE.getDefaultState();
        boolean[] offThreadSetterResult = {true};
        boolean[] offThreadObservedLatch = {false};
        CountDownLatch offThreadReady = new CountDownLatch(1);
        CountDownLatch permitOffThreadSetter = new CountDownLatch(1);
        Thread offThread = new Thread(() -> {
            offThreadReady.countDown();
            try {
                if (!permitOffThreadSetter.await(5, TimeUnit.SECONDS)) {
                    return;
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return;
            }
            offThreadObservedLatch[0] = hasTrackedWorldAuthorityCellsFast(server);
            offThreadSetterResult[0] = world.setBlockState(position, stone, Block.NOTIFY_ALL);
        }, "rsfabric-m3-handoff-off-thread-probe");
        offThread.start();
        try {
            if (!offThreadReady.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("M3 handoff failure probe did not pre-start its off-thread setter");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("M3 handoff failure probe was interrupted before injection", error);
        }
        boolean firstSetterResult = world.setBlockState(position, stone, Block.NOTIFY_ALL);
        boolean secondSetterResult = world.setBlockState(position, stone, Block.NOTIFY_ALL);
        permitOffThreadSetter.countDown();
        try {
            offThread.join(5_000L);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("M3 handoff failure probe was interrupted", error);
        }
        if (offThread.isAlive()) {
            throw new IllegalStateException("M3 handoff failure probe did not finish its off-thread setter");
        }

        M3WorldCommitPersistentState participant = state(server);
        M3WorldCommitPersistentState persisted = readPersistedState(server);
        boolean airPreserved = world.getBlockState(position).isAir();
        if (firstSetterResult
                || secondSetterResult
                || offThreadSetterResult[0]
                || !offThreadObservedLatch[0]
                || !airPreserved
                || persisted == null
                || !hasExactCommittedReceipt(persisted, expected)
                || persisted.committedAuthorityOwner != AuthorityOwner.JAVA
                || !persisted.encodedWorldAuthorityCheckpoint.isEmpty()
                || participant.committedAuthorityOwner != AuthorityOwner.JAVA
                || !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                || !participant.authorityHandoffBlocked
                || !hasTrackedWorldAuthorityCellsFast(server)
                || rustWorldAuthorityAvailable(server)) {
            throw new IllegalStateException(
                    "M3 failed handoff did not fence repeated and off-thread Java writes while preserving Air");
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_RETRY_BLOCKED revision=2 "
                        + "position=%d,%d,%d failure_stage=%s server_setter_attempts=2 "
                        + "server_setter_results=false,false off_thread_attempts=1 off_thread_result=false "
                        + "off_thread_latch_observed=true participant_owner=java checkpoint_empty=true "
                        + "handoff_latched=true rust_authority_available=false world_after=minecraft:air "
                        + "tick_fence_held=%s%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                failureStage,
                participant.durableCommitIoFence.shouldDeferTick());
    }

    static Snapshot decodeSnapshot(String encoded) {
        return Snapshot.decode(encoded);
    }

    static boolean hasExactCommittedReceipt(M3WorldCommitPersistentState persisted, Snapshot expected) {
        return persisted != null
                && expected != null
                && expected.equals(persisted.committedSnapshot())
                && persisted.pendingSnapshot() == null
                && persisted.rollbackSnapshot() == null;
    }

    static boolean hasExactCommittedReceipt(ParticipantReadback persisted, Snapshot expected) {
        return persisted != null
                && expected != null
                && expected.encode().equals(persisted.committedReceipt())
                && persisted.pendingReceipt().isEmpty()
                && persisted.rollbackReceipt().isEmpty();
    }

    public static boolean hasSnapshot(MinecraftServer server) {
        requireServerThread(server, "inspect the M3 commit participant");
        return state(server).latestSnapshot() != null;
    }

    static Snapshot committedSnapshotForTest(MinecraftServer server) {
        requireServerThread(server, "inspect the committed M3 receipt in a test fixture");
        return state(server).committedSnapshot();
    }

    static boolean hasJavaOwnedDurableReceiptForTest(MinecraftServer server, long revision) {
        requireServerThread(server, "verify Java ownership in a test fixture");
        M3WorldCommitPersistentState participant = state(server);
        Snapshot committed = participant.committedSnapshot();
        return committed != null
                && committed.revision() == revision
                && participant.pendingSnapshot() == null
                && participant.committedAuthorityOwner == AuthorityOwner.JAVA
                && participant.pendingAuthorityOwner == AuthorityOwner.UNKNOWN
                && participant.encodedWorldAuthorityCheckpoint.isEmpty()
                && !rustWorldAuthorityAvailable(server);
    }

    /** Forces the initial live-player Glass fixture before its first durable Rust-owned action. */
    static void persistInitialPlayerActionBaselineForTest(
            MinecraftServer server, ServerWorld world, BlockPos position, ServerPlayerEntity player) {
        requireServerThread(server, "persist an initial M3 player-action baseline");
        M3WorldCommitPersistentState participant = state(server);
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || !Boolean.getBoolean("rsfabric.m3.playerActionTransactionProbe")
                || !M3RuntimeProfileAdmission.isRustWorldTimeEnabled()
                || !Boolean.getBoolean("rsfabric.m3.javaWorldAuthority")
                || M3WorldTimeSaveFence.pendingSequence(server) != 0
                || M3WorldTimeSaveFence.isQuarantined(server)
                || world == null
                || world.getServer() != server
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                || position == null
                || player == null
                || !server.isOnThread()
                || player.getWorld() != world
                || player.networkHandler == null
                || server.getPlayerManager().getPlayer(player.getUuid()) != player
                || participant.committedSnapshot() != null
                || participant.pendingSnapshot() != null
                || !participant.failedRegionWriteReceipt.isEmpty()
                || !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)
                || !world.isChunkLoaded(position)
                || !world.getBlockState(position).isOf(Blocks.GLASS)) {
            throw new IllegalStateException(
                    "M3 initial player-action baseline is not the exact live Glass target of a fresh durable session");
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        BlockState glass = Blocks.GLASS.getDefaultState();
        if (!chunkBlockMatches(chunk, position, "minecraft:glass", Block.STATE_IDS.getRawId(glass))) {
            throw new IllegalStateException("M3 initial player-action baseline chunk differs from its Glass target");
        }
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        chunk.setNeedsSaving(true);
        if (!storage.rsfabric$saveChunkSynchronously(chunk) || chunk.needsSaving()) {
            throw new IllegalStateException("M3 initial player-action Glass baseline was not saved cleanly");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:glass",
                    Block.STATE_IDS.getRawId(glass),
                    "initial-player-action-baseline");
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 initial player-action Glass baseline was not forced and read back", error);
        }
        int glassStateId = Block.STATE_IDS.getRawId(glass);
        player.networkHandler.sendPacket(new BlockUpdateS2CPacket(position, glass));
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_CLIENT_UPDATE_SENT position=%d,%d,%d "
                        + "block=minecraft:glass state_id=%d after_region_readback=true "
                        + "exact_player=true player_uuid=%s%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                glassStateId,
                player.getUuid());
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_PREPARED position=%d,%d,%d "
                        + "block=minecraft:glass state_id=%d region_file_force=true "
                        + "region_directory_force=true region_readback=true pre_mutation=true "
                        + "exact_player=true player_uuid=%s%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                glassStateId,
                player.getUuid());
        System.out.printf(
                "RS_FABRIC_M3_PLAYER_ACTION_BASELINE_DIMENSION_BOUND dimension=%s "
                        + "position=%d,%d,%d region_path=%s exact_world=true exact_player=true%n",
                M3WorldDimension.id(world),
                position.getX(),
                position.getY(),
                position.getZ(),
                markerRegionPath(server, world, chunk));
    }

    /** Saves an exact new Glass before-state for the post-recovery Java-owned player-action probe. */
    static void persistJavaOwnedNextActionBaselineForTest(
            MinecraftServer server, ServerWorld world, BlockPos position) {
        requireServerThread(server, "seed a Java-owned M3 player-action test baseline");
        M3WorldCommitPersistentState participant = state(server);
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || world == null
                || world != server.getOverworld()
                || position == null
                || !hasJavaOwnedDurableReceiptForTest(server, 2)
                || !participant.failedRegionWriteReceipt.isEmpty()) {
            throw new IllegalStateException(
                    "M3 Java-owned next-action baseline requires a resolved revision-two Java receipt");
        }
        Snapshot committed = participant.committedSnapshot();
        BlockPos committedPosition = new BlockPos(committed.x(), committed.y(), committed.z());
        if (committedPosition.equals(position)
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)) {
            throw new IllegalStateException("M3 Java-owned next-action baseline is not a distinct legal target");
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        BlockState glass = Blocks.GLASS.getDefaultState();
        if (!world.isChunkLoaded(position)
                || !world.getBlockState(position).isAir()
                || !world.setBlockState(position, glass, 0)
                || !chunkBlockMatches(chunk, position, "minecraft:glass", Block.STATE_IDS.getRawId(glass))) {
            throw new IllegalStateException("M3 Java-owned next-action target could not be staged as exact Glass");
        }
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        chunk.setNeedsSaving(true);
        if (!storage.rsfabric$saveChunkSynchronously(chunk) || chunk.needsSaving()) {
            throw new IllegalStateException("M3 Java-owned next-action Glass baseline was not saved cleanly");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:glass",
                    Block.STATE_IDS.getRawId(glass),
                    "java-owned-next-action-baseline");
        } catch (IOException error) {
            throw new IllegalStateException("M3 Java-owned next-action baseline lacked exact region readback", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_JAVA_OWNER_NEXT_ACTION_BASELINE_SAVED revision=2 position=%d,%d,%d "
                        + "block=minecraft:glass state_id=%d region_force=true region_readback=true%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                Block.STATE_IDS.getRawId(glass));
    }

    static Snapshot pendingCommitSnapshot(MinecraftServer server) {
        requireServerThread(server, "inspect the pending M3 commit snapshot");
        return state(server).pendingSnapshot();
    }

    static BlockPos pendingCommitPosition(MinecraftServer server) {
        Snapshot pending = pendingCommitSnapshot(server);
        return pending == null ? null : new BlockPos(pending.x(), pending.y(), pending.z());
    }

    private static void requireLiveWorldMatches(MinecraftServer server, BlockPos expectedPosition, Snapshot snapshot) {
        requireSnapshotPosition(expectedPosition, snapshot);
        ServerWorld world = M3WorldDimension.resolve(server, snapshot.dimension());
        if (world == null || !world.isChunkLoaded(expectedPosition)) {
            throw new IllegalStateException("M3 persisted commit dimension or chunk is not loaded");
        }
        if (!liveBlockMatches(world, expectedPosition, snapshot.afterBlockId(), snapshot.afterBlockStateId())) {
            throw new IllegalStateException(
                    "M3 persisted commit does not match the live block at its exact marker position");
        }
    }

    private static void requireSnapshotPosition(BlockPos expectedPosition, Snapshot snapshot) {
        if (expectedPosition == null
                || snapshot == null
                || !M3WorldDimension.isSupported(snapshot.dimension())
                || expectedPosition.getX() != snapshot.x()
                || expectedPosition.getY() != snapshot.y()
                || expectedPosition.getZ() != snapshot.z()) {
            throw new IllegalStateException("M3 commit snapshot does not identify the fixture marker position");
        }
    }

    static boolean sameMutationTarget(Snapshot first, Snapshot second) {
        return first != null
                && second != null
                && first.dimension().equals(second.dimension())
                && first.x() == second.x()
                && first.y() == second.y()
                && first.z() == second.z();
    }

    static boolean requiresPersistedBaseline(Snapshot committed, Snapshot pending, Snapshot next) {
        return pending == null && (committed == null || !sameMutationTarget(committed, next));
    }

    /** Keeps the last committed world revision when the newest target reloads at its saved baseline. */
    static Snapshot recoverySnapshot(
            Snapshot committed,
            Snapshot pending,
            boolean matchesCommitted,
            boolean matchesPending,
            boolean matchesSavedBaseline) {
        if (matchesCommitted || matchesSavedBaseline) {
            return committed;
        }
        return matchesPending ? pending : null;
    }

    static void requireCommittedMutationState(Snapshot previous, Snapshot next) {
        requireCommittedMutationState(previous, next, false);
    }

    private static void requireCommittedMutationState(
            Snapshot previous, Snapshot next, boolean javaOwnedSameTargetFallback) {
        if (previous != null
                && sameMutationTarget(previous, next)
                && !javaOwnedSameTargetFallback
                && (!previous.afterBlockId().equals(next.beforeBlockId())
                        || previous.afterBlockStateId() != next.beforeBlockStateId())) {
            throw new IllegalStateException(
                    "M3 candidate does not continue the exact committed block state at its target");
        }
    }

    static boolean allowsJavaOwnedSameTargetFallbackContinuity(
            Snapshot previous,
            Snapshot next,
            boolean javaFallback,
            String committedAuthorityOwner,
            boolean rustCheckpointEmpty,
            boolean authorityHandoffComplete) {
        return previous != null
                && next != null
                && javaFallback
                && AuthorityOwner.JAVA.persistedValue.equals(committedAuthorityOwner)
                && rustCheckpointEmpty
                && authorityHandoffComplete
                && sameMutationTarget(previous, next);
    }

    private static void requireExactPersistedBaseline(
            MinecraftServer server,
            ServerWorld world,
            BlockPos position,
            String expectedBlockId,
            int expectedBlockStateId) {
        requireServerThread(server, "admit a mutation at a different committed-world position");
        if (world == null
                || world.getServer() != server
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))
                || position == null
                || !world.isChunkLoaded(position)
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)) {
            throw new IllegalStateException("M3 new mutation target has no exact loaded supported-dimension baseline");
        }
        try {
            if (!regionChunkMatches(
                    server, world, position, expectedBlockId, expectedBlockStateId)) {
                throw new IllegalStateException(
                        "M3 cannot move its durable receipt to a target without an exact saved before-state");
            }
        } catch (IOException error) {
            throw new IllegalStateException("M3 could not verify the target's saved before-state", error);
        }
    }

    /** Writes and forces a second marker target for the live cross-target crash-recovery probe. */
    static void persistCrossTargetMarkerBaselineForTest(
            MinecraftServer server, ServerWorld world, BlockPos position, Chunk chunk) {
        requireServerThread(server, "seed an M3 cross-target test baseline");
        if (!Boolean.getBoolean("rsfabric.m3.crossTargetMarkerProbe")
                || !Boolean.getBoolean("rsfabric.m3.crossTargetSeedBaseline")
                || world == null
                || world != server.getOverworld()
                || chunk == null
                || position == null
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)
                || (position.getX() >> 4) != chunk.getPos().x
                || (position.getZ() >> 4) != chunk.getPos().z) {
            throw new IllegalStateException("M3 cross-target baseline fixture is not the exact opted-in Overworld target");
        }
        M3WorldCommitPersistentState participant = state(server);
        if (participant.committedSnapshot() == null || participant.pendingSnapshot() != null
                || !participant.failedRegionWriteReceipt.isEmpty()) {
            throw new IllegalStateException("M3 cross-target baseline requires one resolved prior commit");
        }
        BlockState glass = Blocks.GLASS.getDefaultState();
        if (!world.setBlockState(position, glass, 3) || !chunkBlockMatches(
                chunk, position, "minecraft:glass", Block.STATE_IDS.getRawId(glass))) {
            throw new IllegalStateException("M3 cross-target baseline could not install exact Glass in its live chunk");
        }
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        if (!storage.rsfabric$saveChunkSynchronously(chunk)) {
            throw new IllegalStateException("M3 cross-target baseline chunk save did not complete");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:glass",
                    Block.STATE_IDS.getRawId(glass),
                    "cross-target-baseline");
        } catch (IOException error) {
            throw new IllegalStateException("M3 cross-target baseline could not be forced and read back", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_CROSS_TARGET_BASELINE_SAVED position=%d,%d,%d block=minecraft:glass "
                        + "state_id=%d region_force=true region_readback=true prior_revision=%d%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                Block.STATE_IDS.getRawId(glass),
                participant.committedSnapshot().revision());
    }

    /** Forces the Java-owned Gold before-state for the exact fallback-setter crash probe. */
    public static void forceJavaOwnedGoldBaselineForFallbackCrashProbe(
            MinecraftServer server, ServerWorld world, BlockPos position) {
        requireServerThread(server, "force a Java-owned M3 fallback crash baseline");
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || !Boolean.getBoolean("rsfabric.m3.playerActionSameCellJavaFallbackProbe")
                || !Boolean.getBoolean("rsfabric.m3.crashAfterJavaFallbackBreakWrite")
                || world == null
                || world != server.getOverworld()
                || position == null
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)
                || !world.isChunkLoaded(position)
                || M3WorldTimeSaveFence.pendingSequence(server) != 0
                || M3WorldTimeSaveFence.isQuarantined(server)) {
            throw new IllegalStateException(
                    "M3 Java-owned Gold baseline force is valid only for its exact fallback-crash Overworld probe");
        }
        M3WorldCommitPersistentState participant = state(server);
        Snapshot committed = participant.committedSnapshot();
        BlockState gold = Blocks.GOLD_BLOCK.getDefaultState();
        boolean exactCommittedPosition = committed != null
                && isSnapshotPosition(M3WorldDimension.OVERWORLD, position, committed);
        boolean committedAir = committed != null && "minecraft:air".equals(committed.afterBlockId());
        boolean noPendingIntent = participant.pendingSnapshot() == null;
        boolean javaOwner = participant.committedAuthorityOwner == AuthorityOwner.JAVA;
        boolean emptyRustCheckpoint = participant.encodedWorldAuthorityCheckpoint.isEmpty();
        boolean rustAuthorityUnavailable = !rustWorldAuthorityAvailable(server);
        boolean liveGold = world.getBlockState(position).equals(gold);
        if (committed == null
                || committed.revision() != 1
                || !exactCommittedPosition
                || !committedAir
                || !noPendingIntent
                || !javaOwner
                || !emptyRustCheckpoint
                || !rustAuthorityUnavailable
                || !liveGold) {
            throw new IllegalStateException(
                    "M3 Java-owned Gold baseline does not follow the exact committed Air authority handoff: "
                            + "revision=" + (committed == null ? "missing" : committed.revision())
                            + " exact_position=" + exactCommittedPosition
                            + " committed_air=" + committedAir
                            + " no_pending_intent=" + noPendingIntent
                            + " java_owner=" + javaOwner
                            + " checkpoint_empty=" + emptyRustCheckpoint
                            + " rust_authority_unavailable=" + rustAuthorityUnavailable
                            + " live_gold=" + liveGold);
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        chunk.setNeedsSaving(true);
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        if (!storage.rsfabric$saveChunkSynchronously(chunk) || chunk.needsSaving()) {
            throw new IllegalStateException("M3 Java-owned Gold baseline chunk save did not complete cleanly");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:gold_block",
                    Block.STATE_IDS.getRawId(gold),
                    "java-owned-fallback-crash-baseline");
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 Java-owned Gold baseline was not forced and read back", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_JAVA_FALLBACK_CRASH_BASELINE_FORCED world_id=%s revision=%d "
                        + "position=%d,%d,%d block=minecraft:gold_block state_id=%d owner=java "
                        + "rust_checkpoint_empty=true chunk_save_completed=true region_file_force=true "
                        + "region_directory_force=true exact_region_readback=true run_after_tick_ack=true%n",
                committed.worldId(),
                committed.revision(),
                position.getX(),
                position.getY(),
                position.getZ(),
                Block.STATE_IDS.getRawId(gold));
    }

    /** Forces the second Glass target used only by the initial-crash recovery integration probe. */
    static void persistInitialCrashRecoveryTargetBaselineForTest(
            MinecraftServer server, ServerWorld world, BlockPos position) {
        requireServerThread(server, "seed an M3 initial-crash recovery target");
        M3WorldCommitPersistentState participant = state(server);
        Snapshot committed = participant.committedSnapshot();
        if (!"reload-next-rust".equals(System.getProperty(PLAYER_ACTION_PERSISTENCE_PROBE_PROPERTY))
                || world == null
                || world != server.getOverworld()
                || position == null
                || committed == null
                || committed.revision() != 1
                || participant.pendingSnapshot() != null
                || !participant.failedRegionWriteReceipt.isEmpty()
                || !rustWorldAuthorityAvailable(server)
                || participant.hasWorldAuthorityCell(server, M3WorldDimension.OVERWORLD, position)) {
            throw new IllegalStateException(
                    "M3 initial-crash recovery baseline requires the restored revision-one checkpoint and a new target");
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        BlockState glass = Blocks.GLASS.getDefaultState();
        if (!world.isChunkLoaded(position)
                || !chunkBlockMatches(
                        chunk, position, "minecraft:glass", Block.STATE_IDS.getRawId(glass))) {
            throw new IllegalStateException("M3 initial-crash recovery target is not the exact loaded Glass cell");
        }
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        // Flags=0 on the fixture block update suppresses neighbors and listener work. Explicitly
        // dirty this exact chunk so Vanilla's save method serializes the test baseline.
        chunk.setNeedsSaving(true);
        boolean saved = storage.rsfabric$saveChunkSynchronously(chunk);
        if (!saved || chunk.needsSaving()) {
            throw new IllegalStateException(
                    "M3 initial-crash recovery target chunk save did not complete: saved=" + saved
                            + " still_dirty=" + chunk.needsSaving());
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:glass",
                    Block.STATE_IDS.getRawId(glass),
                    "initial-crash-recovery-baseline");
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 initial-crash recovery target baseline could not be forced and read back", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_INITIAL_CRASH_RECOVERY_BASELINE_FORCED position=%d,%d,%d "
                        + "block=minecraft:glass state_id=%d revision=1 region_force=true region_readback=true%n",
                position.getX(),
                position.getY(),
                position.getZ(),
                Block.STATE_IDS.getRawId(glass));
    }

    /** Exercises Java ownership transfer for a tracked cell after the recovered second Rust commit. */
    static void applyInitialCrashJavaFallbackForTest(
            MinecraftServer server, ServerWorld world, BlockPos position) {
        requireServerThread(server, "apply an M3 initial-crash Java fallback");
        if (!Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit")
                || world == null
                || world != server.getOverworld()
                || position == null
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)) {
            throw new IllegalStateException("M3 initial-crash Java fallback is not the exact opted-in target");
        }
        M3WorldCommitPersistentState participant = state(server);
        Snapshot committed = participant.committedSnapshot();
        boolean sameChunkAsLatestReceipt = committed != null
                && (position.getX() >> 4) == (committed.x() >> 4)
                && (position.getZ() >> 4) == (committed.z() >> 4);
        boolean sameRegionAsLatestReceipt = committed != null
                && (position.getX() >> 9) == (committed.x() >> 9)
                && (position.getZ() >> 9) == (committed.z() >> 9);
        boolean quarantinedLatestReceipt = committed != null
                && committed.revision() == 2
                && participant.pendingSnapshot() == null
                && participant.committedAuthorityOwner == AuthorityOwner.JAVA
                && participant.encodedWorldAuthorityCheckpoint.isEmpty()
                && !rustWorldAuthorityAvailable(server)
                && isSnapshotPosition(M3WorldDimension.OVERWORLD, position, committed)
                && liveBlockMatches(
                        world,
                        position,
                        committed.afterBlockId(),
                        committed.afterBlockStateId());
        boolean trackedRustCellHandoff = committed != null
                && committed.revision() == 2
                && participant.pendingSnapshot() == null
                && !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                && rustWorldAuthorityAvailable(server)
                && !sameChunkAsLatestReceipt
                && sameRegionAsLatestReceipt
                && participant.hasWorldAuthorityCell(server, M3WorldDimension.OVERWORLD, position);
        if (committed == null
                || committed.revision() != 2
                || participant.pendingSnapshot() != null
                || (!trackedRustCellHandoff && !quarantinedLatestReceipt)) {
            throw new IllegalStateException(
                    "M3 Java fallback requires either a tracked revision-two Rust cell or its quarantined latest receipt");
        }
        Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
        if (!world.isChunkLoaded(position)
                || (trackedRustCellHandoff && !participant.hasWorldAuthorityCell(
                        server, M3WorldDimension.OVERWORLD, position))) {
            throw new IllegalStateException("M3 Java fallback target is not the exact loaded test cell");
        }
        BlockState before = world.getBlockState(position);
        BlockState stone = Blocks.STONE.getDefaultState();
        if (before.isOf(Blocks.STONE)
                || !world.setBlockState(position, stone, Block.NOTIFY_ALL)
                || !world.getBlockState(position).equals(stone)
                || !participant.encodedWorldAuthorityCheckpoint.isEmpty()
                || rustWorldAuthorityAvailable(server)) {
            throw new IllegalStateException("M3 tracked-cell Java fallback did not invalidate Rust before writing");
        }
        M3DeferredChunkUnloadStorage storage =
                (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
        if (!storage.rsfabric$saveChunkSynchronously(chunk) || chunk.needsSaving()) {
            throw new IllegalStateException("M3 Java fallback target chunk did not synchronously save cleanly");
        }
        try {
            forceCompletedRegionArtifact(markerRegionPath(server, world, chunk));
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    "minecraft:stone",
                    Block.STATE_IDS.getRawId(stone),
                    "initial-crash-java-fallback");
        } catch (IOException error) {
            throw new IllegalStateException("M3 tracked-cell Java fallback was not forced and read back", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_INITIAL_CRASH_JAVA_FALLBACK_APPLIED revision=%d position=%d,%d,%d "
                        + "previous=%s result=minecraft:stone state_id=%d different_chunk=%s "
                        + "participant_checkpoint_empty=true rust_map_invalidated=%s "
                        + "rust_authority_quarantined=%s region_force=true region_readback=true before_write=true%n",
                committed.revision(),
                position.getX(),
                position.getY(),
                position.getZ(),
                Registries.BLOCK.getId(before.getBlock()),
                Block.STATE_IDS.getRawId(stone),
                !quarantinedLatestReceipt,
                true,
                quarantinedLatestReceipt);
    }

    private static void requireSavedBaselineForNewTarget(
            MinecraftServer server, M3WorldCommitPersistentState participant, Snapshot snapshot) {
        Snapshot pending = participant.pendingSnapshot();
        if (pending != null && !sameMutationTarget(pending, snapshot)) {
            throw new IllegalStateException("M3 cannot replace an unflushed mutation with a different target");
        }
        Snapshot committed = participant.committedSnapshot();
        if (!requiresPersistedBaseline(committed, pending, snapshot)) {
            return;
        }
        BlockPos position = new BlockPos(snapshot.x(), snapshot.y(), snapshot.z());
        requireExactPersistedBaseline(
                server,
                M3WorldDimension.resolve(server, snapshot.dimension()),
                position,
                snapshot.beforeBlockId(),
                snapshot.beforeBlockStateId());
    }

    private static boolean regionChunkMatches(
            MinecraftServer server,
            ServerWorld world,
            BlockPos position,
            String expectedBlockId,
            int expectedBlockStateId)
            throws IOException {
        BlockState persistedState = persistedRegionBlockState(server, world, position);
        if (persistedState == null) {
            return false;
        }
        String persistedBlockId = Registries.BLOCK.getId(persistedState.getBlock()).toString();
        int persistedBlockStateId = Block.STATE_IDS.getRawId(persistedState);
        boolean matches = expectedBlockId.equals(persistedBlockId)
                && expectedBlockStateId == persistedBlockStateId;
        if (matches) {
            System.out.printf(
                    "RS_FABRIC_M3_MUTATION_BASELINE_VERIFIED dimension=%s "
                            + "position=%d,%d,%d block=%s state_id=%d chunk_worker_joined=true "
                            + "region_file_force=true region_directory_force=true exact_chunk_entry=true%n",
                    M3WorldDimension.id(world),
                    position.getX(),
                    position.getY(),
                    position.getZ(),
                    persistedBlockId,
                    persistedBlockStateId);
        }
        return matches;
    }

    private static BlockState persistedRegionBlockState(
            MinecraftServer server, ServerWorld world, BlockPos position) throws IOException {
        // Reject pre-existing unsafe paths before allowing queued I/O to run, then recheck below
        // because a valid queued first write may create the region file. The server thread
        // prevents a new save from being queued between these checks.
        Path regionPath = M3WorldDimension.regionFile(server, world, new ChunkPos(position));
        if (!Files.isDirectory(regionPath.getParent(), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 target region directory is not a regular directory");
        }
        if (Files.exists(regionPath, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(regionPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 target region is not a regular file");
        }
        ((ThreadedAnvilChunkStorage) world.getChunkManager().threadedAnvilChunkStorage).completeAll();
        if (Files.notExists(regionPath, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (!Files.isRegularFile(regionPath, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 target region is not a regular file");
        }
        // Force completed bytes before reading the region independently.
        M3FileSystemDurability.forceFileAndParent(regionPath, M3FileSystemDurability.Artifact.REGION);
        ChunkPos chunkPos = new ChunkPos(position);
        try (RegionFile region = new RegionFile(regionPath, regionPath.getParent(), true)) {
            DataInputStream input = region.getChunkInputStream(chunkPos);
            if (input == null) {
                return null;
            }
            NbtCompound chunkNbt;
            try (input) {
                chunkNbt = NbtIo.read(input, new NbtTagSizeTracker(16L * 1024 * 1024));
            }
            ProtoChunk persistedChunk = ChunkSerializer.deserialize(
                    world, world.getPointOfInterestStorage(), chunkPos, chunkNbt);
            return persistedChunk.getBlockState(position);
        }
    }

    private static void persistInitialMarkerBaseline(MinecraftServer server, BlockPos position) {
        ServerWorld world = server.getOverworld();
        if (world == null
                || !world.isChunkLoaded(position)
                || !world.isInBuildLimit(position)
                || !world.getWorldBorder().contains(position)) {
            throw new IllegalStateException("M3 initial marker baseline has no exact loaded Overworld target");
        }
        BlockState liveState = world.getBlockState(position);
        String liveBlockId = Registries.BLOCK.getId(liveState.getBlock()).toString();
        int liveBlockStateId = Block.STATE_IDS.getRawId(liveState);
        try {
            BlockState savedState = persistedRegionBlockState(server, world, position);
            if (savedState != null) {
                if (!liveState.equals(savedState)) {
                    throw new IllegalStateException(
                            "M3 initial marker baseline differs from the saved chunk at " + position);
                }
            } else {
                Chunk chunk = world.getChunk(position.getX() >> 4, position.getZ() >> 4);
                M3DeferredChunkUnloadStorage storage =
                        (M3DeferredChunkUnloadStorage) world.getChunkManager().threadedAnvilChunkStorage;
                if (!storage.rsfabric$saveChunkSynchronously(chunk)) {
                    throw new IllegalStateException("M3 initial marker chunk was not synchronously serialized");
                }
                if (chunk.needsSaving() || !regionChunkMatches(
                        server, world, position, liveBlockId, liveBlockStateId)) {
                    throw new IllegalStateException("M3 initial marker chunk failed exact saved-state verification");
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("M3 could not verify the initial marker's saved before-state", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_INITIAL_MARKER_BASELINE_PERSISTED position=%d,%d,%d block=%s state_id=%d "
                        + "region_worker_joined=true exact_chunk_entry=true region_file_force=true "
                        + "region_directory_force=true live_matches_saved=true%n",
                position.getX(), position.getY(), position.getZ(), liveBlockId, liveBlockStateId);
    }

    private static void requireSnapshotChunk(ServerWorld world, Chunk chunk, Snapshot snapshot) {
        if (!isExactWorldChunk(world, chunk)
                || !M3WorldDimension.matches(world, snapshot.dimension())
                || (snapshot.x() >> 4) != chunk.getPos().x
                || (snapshot.z() >> 4) != chunk.getPos().z) {
            throw new IllegalStateException(String.format(
                    Locale.ROOT,
                    "M3 chunk serializer target mismatch: dimension=%s chunk=%d,%d target=%d,%d,%d",
                    world.getRegistryKey().getValue(),
                    chunk.getPos().x,
                    chunk.getPos().z,
                    snapshot.x(),
                    snapshot.y(),
                    snapshot.z()));
        }
    }

    private static boolean isSnapshotChunk(ServerWorld world, Chunk chunk, Snapshot snapshot) {
        return isExactWorldChunk(world, chunk)
                && M3WorldDimension.matches(world, snapshot.dimension())
                && (snapshot.x() >> 4) == chunk.getPos().x
                && (snapshot.z() >> 4) == chunk.getPos().z;
    }

    private static boolean isExactWorldChunk(ServerWorld world, Chunk chunk) {
        if (world == null || chunk == null || !world.getServer().isOnThread()) {
            return false;
        }
        ChunkPos position = chunk.getPos();
        return world.isChunkLoaded(position.x, position.z)
                && world.getChunk(position.x, position.z) == chunk;
    }

    private static boolean liveBlockMatches(ServerWorld world, BlockPos position, String blockId, int stateId) {
        if (!world.isChunkLoaded(position)) {
            return false;
        }
        var liveState = world.getBlockState(position);
        return blockId.equals(Registries.BLOCK.getId(liveState.getBlock()).toString())
                && stateId == Block.STATE_IDS.getRawId(liveState);
    }

    private static boolean chunkBlockMatches(Chunk chunk, BlockPos position, String blockId, int stateId) {
        if (chunk == null
                || position == null
                || (position.getX() >> 4) != chunk.getPos().x
                || (position.getZ() >> 4) != chunk.getPos().z) {
            return false;
        }
        BlockState callbackState = chunk.getBlockState(position);
        return blockId.equals(Registries.BLOCK.getId(callbackState.getBlock()).toString())
                && stateId == Block.STATE_IDS.getRawId(callbackState);
    }

    /**
     * Revalidates the stopped offline inventory fixture through the same physical save paths
     * before the supervisor may reuse its lease for a Full Java launch.
     */
    static String verifyStoppedInventoryHandoff(MinecraftServer server) throws IOException {
        requireServerThread(server, "verify the stopped M3 inventory fixture");
        Path participantFile = participantPath(server);
        M3FileSystemDurability.forceFileAndParent(
                participantFile, M3FileSystemDurability.Artifact.PARTICIPANT);
        M3WorldCommitPersistentState saved = readPersistedState(participantFile);
        Snapshot receipt = saved.committedSnapshot();
        if (receipt == null || receipt.playerInventoryTransition() == null
                || !saved.encodedPendingReceipt.isEmpty() || !saved.encodedRollbackReceipt.isEmpty()) {
            throw new IOException("M3 stop handoff requires the committed inventory receipt and empty WAL");
        }
        BlockPos position = new BlockPos(receipt.x(), receipt.y(), receipt.z());
        Path region = M3WorldDimension.regionFile(
                server, M3WorldDimension.resolve(server, receipt.dimension()), new ChunkPos(position));
        M3FileSystemDurability.forceFileAndParent(region, M3FileSystemDurability.Artifact.REGION);
        BlockState block = M3SavedChunkReadback.readBlock(region, position, Registries.BLOCK::containsId);
        if (!receipt.afterBlockId().equals(Registries.BLOCK.getId(block.getBlock()).toString())
                || receipt.afterBlockStateId() != Block.STATE_IDS.getRawId(block)) {
            throw new IOException("M3 stop handoff region did not match its committed receipt");
        }
        M3PlayerDataFileReadback.forceAndVerifyTransition(
                server.getSavePath(WorldSavePath.PLAYERDATA), receipt.playerInventoryTransition());
        M3FileSystemDurability.forceFileAndParent(
                server.getSavePath(WorldSavePath.ROOT).resolve("level.dat"),
                M3FileSystemDurability.Artifact.LEVEL_DATA);
        return receipt.toRustWorldCommitReceipt().encode();
    }

    private static M3WorldCommitPersistentState readPersistedState(MinecraftServer server) {
        return readPersistedState(participantPath(server));
    }

    static M3WorldCommitPersistentState readPersistedState(Path statePath) {
        try {
            if (Files.isSymbolicLink(statePath)
                    || !Files.isRegularFile(statePath, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(statePath) > MAX_PARTICIPANT_FILE_BYTES) {
                throw new IllegalStateException("M3 participant file is not a bounded regular file");
            }
            NbtCompound root;
            try (var input = new DataInputStream(new BufferedInputStream(new GZIPInputStream(
                    Files.newInputStream(statePath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))))) {
                root = NbtIo.read(input, new NbtTagSizeTracker(MAX_PARTICIPANT_NBT_BYTES));
                if (input.read() != -1) {
                    throw new IllegalStateException("M3 persisted commit file has trailing compressed NBT data");
                }
            }
            if (!root.contains("data", NbtElement.COMPOUND_TYPE)) {
                throw new IllegalStateException("M3 persisted commit file has no data compound");
            }
            return fromNbt(root.getCompound("data"));
        } catch (IOException error) {
            throw new IllegalStateException("could not read back the M3 commit participant", error);
        }
    }

    static ParticipantReadback readParticipantForReceipt(Path statePath) {
        M3WorldCommitPersistentState persisted = readPersistedState(statePath);
        if (persisted == null) {
            throw new IllegalStateException("M3 participant file has no persisted state");
        }
        return persisted.participantReadback();
    }

    private ParticipantReadback participantReadback() {
        return new ParticipantReadback(
                encodedCommittedReceipt,
                encodedPendingReceipt,
                encodedRollbackReceipt,
                encodedWorldAuthorityCheckpoint,
                committedAuthorityOwner.persistedValue,
                pendingAuthorityOwner.persistedValue,
                Thread.currentThread().getName());
    }

    private static byte[] encodeParticipantCandidate(M3WorldCommitPersistentState state) {
        if (state == null
                || state.encodedCommittedReceipt.isEmpty()
                || !state.encodedPendingReceipt.isEmpty()
                || !state.encodedRollbackReceipt.isEmpty()) {
            throw new IllegalStateException("M3 final participant candidate is not a cleared committed receipt");
        }
        return encodeParticipantState(state);
    }

    /**
     * The compressed NBT of one participant state in the same layout vanilla's SavedData writer used,
     * so an existing canonical file stays readable. Intermediate states (pending intents) are valid here.
     */
    private static byte[] encodeParticipantState(M3WorldCommitPersistentState state) {
        NbtCompound root = new NbtCompound();
        root.put("data", state.writeNbt(new NbtCompound()));
        NbtHelper.putDataVersion(root);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try {
            NbtIo.writeCompressed(root, output);
        } catch (IOException error) {
            throw new IllegalStateException("M3 participant state could not be serialized", error);
        }
        byte[] encoded = output.toByteArray();
        if (encoded.length == 0 || encoded.length > MAX_PARTICIPANT_FILE_BYTES) {
            throw new IllegalStateException("M3 participant state exceeds its bounded file size");
        }
        return encoded;
    }

    private static void persistAndVerify(
            MinecraftServer server,
            M3WorldCommitPersistentState state,
            String expectedCommitted,
            String expectedPending,
            String operation) {
        // The participant file is written only by the M3 atomic publish below. Vanilla's save would
        // rewrite this path in place (truncate, then write), so a failed vanilla save could leave the
        // canonical WAL empty. The state never reports itself dirty to PersistentStateManager.
        writeParticipantFileAtomically(participantPath(server), encodeParticipantState(state));
        try {
            M3FileSystemDurability.forceFileAndParent(
                    participantPath(server),
                    M3FileSystemDurability.Artifact.PARTICIPANT,
                    (artifact, boundary, target) -> {
                        if ("M3 Rust authority downgrade before Java write".equals(operation)
                                && artifact == M3FileSystemDurability.Artifact.PARTICIPANT
                                && boundary == M3FileSystemDurability.Boundary.FILE
                                && "participant-force".equals(System.getProperty(
                                        PLAYER_ACTION_HANDOFF_FAILURE_INJECTION_PROPERTY))) {
                            System.err.println(
                                    "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED stage=participant-force");
                            throw new IOException("injected M3 authority handoff participant force failure");
                        }
                    });
        } catch (IOException error) {
            throw new IllegalStateException(operation + " could not force its participant file and directory", error);
        }
        M3WorldCommitPersistentState persisted = readPersistedState(server);
        boolean injectHandoffReadbackMismatch =
                "M3 Rust authority downgrade before Java write".equals(operation)
                        && "participant-readback-mismatch".equals(System.getProperty(
                                PLAYER_ACTION_HANDOFF_FAILURE_INJECTION_PROPERTY));
        if (injectHandoffReadbackMismatch) {
            System.err.println(
                    "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED "
                            + "stage=participant-readback-mismatch field=encoded-committed-receipt");
            // Exercise the production equality check using the successfully decoded but mismatched readback.
            persisted.encodedCommittedReceipt += "injected-readback-mismatch";
        }
        if (!expectedCommitted.equals(persisted.encodedCommittedReceipt)
                || !expectedPending.equals(persisted.encodedPendingReceipt)
                || !state.encodedRollbackReceipt.equals(persisted.encodedRollbackReceipt)
                || !state.encodedWorldAuthorityCheckpoint.equals(
                        persisted.encodedWorldAuthorityCheckpoint)
                || state.committedAuthorityOwner != persisted.committedAuthorityOwner
                || state.pendingAuthorityOwner != persisted.pendingAuthorityOwner) {
            state.markDirty();
            if (injectHandoffReadbackMismatch) {
                System.err.println(
                        "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_READBACK_MISMATCH_REJECTED "
                                + "field=encoded-committed-receipt");
            }
            throw new IllegalStateException(operation + " failed exact compressed-NBT readback");
        }
    }

    static boolean rustWorldAuthorityAvailable(MinecraftServer server) {
        requireServerThread(server, "check M3 Rust world authority availability");
        M3WorldCommitPersistentState state = state(server);
        if (state.authorityHandoffBlocked) {
            return false;
        }
        if (state.latestSnapshot() == null) {
            return true;
        }
        if (state.committedAuthorityOwner != AuthorityOwner.RUST) {
            return false;
        }
        String encoded = state.encodedWorldAuthorityCheckpoint;
        if (!validWorldAuthorityCheckpoint(encoded)) {
            return false;
        }
        Snapshot committed = state.committedSnapshot();
        if (committed == null || worldAuthorityCheckpointRevision(encoded) != committed.revision()) {
            return false;
        }
        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 8 || !"1".equals(fields[4])) {
            return false;
        }
        state.refreshWorldAuthorityCellIndex(server);
        return true;
    }

    static boolean hasTrackedWorldAuthorityCellsFast(MinecraftServer server) {
        if (server == null) {
            return false;
        }
        M3WorldCommitPersistentState active = ACTIVE_STATES.get(server);
        if (active == null && server.isOnThread()) {
            active = state(server);
        }
        return active != null && hasTrackedWorldAuthorityCells(
                active.committedAuthorityOwner.persistedValue,
                active.encodedWorldAuthorityCheckpoint,
                active.authorityHandoffBlocked);
    }

    static boolean hasTrackedWorldAuthorityCells(String committedOwner, String encodedCheckpoint) {
        return hasTrackedWorldAuthorityCells(committedOwner, encodedCheckpoint, false);
    }

    static boolean hasTrackedWorldAuthorityCells(
            String committedOwner, String encodedCheckpoint, boolean authorityHandoffBlocked) {
        if (authorityHandoffBlocked) {
            return true;
        }
        return AuthorityOwner.RUST.persistedValue.equals(committedOwner)
                && encodedCheckpoint != null
                && !encodedCheckpoint.isEmpty();
    }

    /**
     * Membership check for writes that bypass World.setBlockState, including worldgen on non-server
     * threads. Every thread reads the single published record, so a checkpoint, its index and an
     * in-flight Rust action are always observed together. A non-server thread that finds no registered
     * state throws, which the caller maps to a refusal: registration is not proven for that server yet.
     */
    static boolean isWorldAuthorityCellTrackedFromAnyThread(MinecraftServer server, String dimension, BlockPos position) {
        if (server == null || position == null || !M3WorldDimension.isSupported(dimension)) {
            return false;
        }
        M3WorldCommitPersistentState active = ACTIVE_STATES.get(server);
        if (active == null) {
            if (!server.isOnThread()) {
                // Fresh worlds generate spawn chunks during level creation, before any server-thread
                // registration. A checkpoint exists only in the participant file, and every write to it goes
                // through a registered state, so a missing file proves that no cell is tracked yet.
                if (!participantFileMayExist(participantPath(server))) {
                    return false;
                }
                throw new IllegalStateException(
                        "M3 world-cell state is not registered for an off-thread write");
            }
            active = state(server);
        }
        M3WorldDimension.CellKey cell = M3WorldDimension.cellKey(dimension, position);
        if (server.isOnThread()) {
            active.refreshWorldAuthorityCellIndex(server);
        }
        return active.publishedWorldCells.covers(cell);
    }

    /** Server thread: an admitted Rust action at this exact cell has started and must stay tracked. */
    static void beginRustWorldCellFlight(
            MinecraftServer server, UUID actionKey, String dimension, BlockPos position) {
        requireServerThread(server, "begin an in-flight M3 Rust world cell");
        M3WorldCommitPersistentState active = state(server);
        active.worldAuthorityInFlightCells.put(actionKey, M3WorldDimension.cellKey(dimension, position));
        active.publishWorldCells();
    }

    /** Server thread: this action aborted without a commit; drop only its own in-flight entry. */
    static void abortRustWorldCellFlight(MinecraftServer server, M3PlayerActionTransaction action) {
        if (server == null || action == null) {
            return;
        }
        requireServerThread(server, "abort an in-flight M3 Rust world cell");
        M3WorldCommitPersistentState active = ACTIVE_STATES.get(server);
        if (active != null && active.worldAuthorityInFlightCells.remove(action.idempotencyKey()) != null) {
            active.publishWorldCells();
        }
    }

    /**
     * Teardown only: the bridge dropped every pending Rust action (session reset or clear). With no server,
     * the flights of every registered state are dropped.
     */
    static void abortAllRustWorldCellFlights(MinecraftServer server) {
        if (server != null) {
            requireServerThread(server, "abort all in-flight M3 Rust world cells");
            M3WorldCommitPersistentState active = ACTIVE_STATES.get(server);
            if (active != null && !active.worldAuthorityInFlightCells.isEmpty()) {
                active.worldAuthorityInFlightCells.clear();
                active.publishWorldCells();
            }
            return;
        }
        synchronized (ACTIVE_STATES) {
            for (M3WorldCommitPersistentState active : ACTIVE_STATES.values()) {
                if (!active.worldAuthorityInFlightCells.isEmpty()) {
                    active.worldAuthorityInFlightCells.clear();
                    active.publishWorldCells();
                }
            }
        }
    }

    /**
     * Called only after the checkpoint for a durable commit has been set and published. That checkpoint
     * covers the committed cell, so removing its in-flight entry cannot leave the cell uncovered.
     */
    private void endCommittedRustWorldCellFlight(UUID actionKey) {
        if (worldAuthorityInFlightCells.remove(actionKey) != null) {
            publishWorldCells();
        }
    }

    /**
     * Server thread, before spawn preparation: registers this server's tracked-cell state so that off-thread
     * worldgen writes are judged against the persisted checkpoint instead of hitting the unregistered refusal.
     */
    static void registerBeforeSpawnPreparation(MinecraftServer server) {
        requireServerThread(server, "register M3 world-cell state before spawn preparation");
        state(server);
    }

    /** Live probe support: one committed checkpoint cell on the server thread, or null when none is loaded. */
    static M3WorldDimension.CellKey firstCommittedWorldAuthorityCellForProbe(MinecraftServer server) {
        requireServerThread(server, "read a committed M3 world authority cell");
        M3WorldCommitPersistentState active = state(server);
        active.refreshWorldAuthorityCellIndex(server);
        return active.worldAuthorityCells.stream().findFirst().orElse(null);
    }

    static boolean isWorldAuthorityCellTracked(MinecraftServer server, BlockPos position) {
        return isWorldAuthorityCellTracked(server, M3WorldDimension.OVERWORLD, position);
    }

    static boolean isWorldAuthorityCellTracked(MinecraftServer server, String dimension, BlockPos position) {
        requireServerThread(server, "check whether an M3 authority cell is tracked");
        return position != null && M3WorldDimension.isSupported(dimension)
                && state(server).hasWorldAuthorityCell(server, dimension, position);
    }

    static void requireWorldAuthorityCheckpointMatchesBeforeProjection(
            MinecraftServer server, String dimension, BlockPos position) {
        requireServerThread(server, "verify M3 Rust world authority before projection");
        M3WorldCommitPersistentState participant = state(server);
        Snapshot pending = participant.pendingSnapshot();
        if (pending == null || !isSnapshotPosition(dimension, position, pending)) {
            throw new IllegalStateException("M3 Rust projection has no matching forced participant intent");
        }
        String checkpoint = participant.encodedWorldAuthorityCheckpoint;
        if (checkpoint.isEmpty()) {
            if (participant.committedSnapshot() != null) {
                throw new IllegalStateException(
                        "M3 Rust projection has a committed baseline without a complete authority checkpoint");
            }
            // The first Rust mutation starts from the empty revision-zero world baseline.
            // Rust's write authorization validates the complete candidate map and its byte
            // bound before the setter is allowed to run.
            return;
        }
        String liveMismatch = authorityCheckpointLiveMismatch(server, checkpoint, null, false);
        if (liveMismatch != null) {
            throw new IllegalStateException(
                    "Persisted M3 Rust authority checkpoint differs from live tracked cells before world projection: "
                            + liveMismatch);
        }
    }

    enum JavaOwnedWriteAdmission {
        ADMITTED,
        RETRY_WHEN_IDLE,
        REJECTED
    }

    static JavaOwnedWriteAdmission prepareWorldCellForJavaOwnedWrite(
            MinecraftServer server, String dimension, BlockPos position, BlockState nextState) {
        requireServerThread(server, "prepare a Java-owned M3 world-cell write");
        M3WorldCommitPersistentState participant = state(server);
        ServerWorld world = M3WorldDimension.resolve(server, dimension);
        if (position == null || nextState == null || world == null) {
            return JavaOwnedWriteAdmission.REJECTED;
        }
        if (participant.authorityHandoffBlocked) {
            return JavaOwnedWriteAdmission.REJECTED;
        }
        BlockState currentState = world.getBlockState(position);
        if (currentState.equals(nextState)) {
            return JavaOwnedWriteAdmission.ADMITTED;
        }
        boolean trackedCell = participant.hasWorldAuthorityCell(server, dimension, position);
        boolean playerBlockBreak = M3PlayerSessionBridge.isInPlayerBlockBreak(server);
        boolean repeat = FrontendMixinConfigPlugin.m3RepeatBreakProfileLatched();
        if (M3PlayerSessionBridge.pendingRustWorldMutation(server)
                && (trackedCell || playerBlockBreak)) {
            boolean retry = repeat && trackedCell && !playerBlockBreak
                    && M3PlayerSessionBridge.isOutsidePendingRustMutationCell(server, dimension, position);
            long operationSequence = M3PlayerSessionBridge.pendingRustWorldMutationOperationSequence(server);
            Long lastLoggedOperation = PENDING_MUTATION_WRITE_DENIAL_LOGGED_OPERATIONS.put(
                    server, operationSequence);
            if (operationSequence > 0 && !Long.valueOf(operationSequence).equals(lastLoggedOperation)) {
                System.err.printf(
                        "RS_FABRIC_M3_PENDING_RUST_WORLD_CELL_WRITE_DENIED operation_sequence=%d "
                                + "position=%d,%d,%d "
                                + "current=%s requested=%s pending_rust_mutation=true "
                                + "tracked_cell=%s player_break_scope=%s "
                                + "reason=world-write-would-race-rust-commit%n",
                        operationSequence,
                        position.getX(),
                        position.getY(),
                        position.getZ(),
                        Registries.BLOCK.getId(currentState.getBlock()),
                        Registries.BLOCK.getId(nextState.getBlock()),
                        trackedCell,
                        playerBlockBreak);
            }
            return retry ? JavaOwnedWriteAdmission.RETRY_WHEN_IDLE : JavaOwnedWriteAdmission.REJECTED;
        }
        if (!trackedCell) {
            return JavaOwnedWriteAdmission.ADMITTED;
        }
        if (repeat && !Boolean.TRUE.equals(invokeBridge(
                "beginM3RepeatJavaTransfer", new Class<?>[] {Object.class}, server))) {
            System.out.printf(
                    "RS_FABRIC_M3_REPEAT_JAVA_TRANSFER_DEFERRED position=%d,%d,%d reason=rust-action-active%n",
                    position.getX(), position.getY(), position.getZ());
            return JavaOwnedWriteAdmission.RETRY_WHEN_IDLE;
        }
        try {
            participant.clearAuthorityCheckpointBeforeJavaWrite(server, "tracked-cell-java-write");
        } catch (RuntimeException | LinkageError failure) {
            if (repeat) {
                try {
                    invokeBridge("failM3RepeatJavaTransfer", new Class<?>[] {Object.class}, server);
                } catch (RuntimeException | LinkageError reportingFailure) {
                    failure.addSuppressed(reportingFailure);
                }
            }
            throw failure;
        }
        if (repeat) {
            M3PlayerSessionBridge.useJavaOwnedRepeatActionsAfterHandoff();
        }
        return JavaOwnedWriteAdmission.ADMITTED;
    }

    static void clearAuthorityCheckpointBeforeJavaOwnedPlayerAction(
            MinecraftServer server, String dimension, BlockPos position) {
        requireServerThread(server, "prepare a Java-owned M3 player-action write");
        M3WorldCommitPersistentState participant = state(server);
        Snapshot pending = participant.pendingSnapshot();
        if (pending == null || !isSnapshotPosition(dimension, position, pending)) {
            throw new IllegalStateException("Java-owned M3 action has no exact pending participant receipt");
        }
        participant.clearAuthorityCheckpointBeforeJavaWrite(server, "java-owned-player-action");
    }

    private void clearAuthorityCheckpointBeforeJavaWrite(MinecraftServer server, String reason) {
        if (authorityHandoffBlocked) {
            throw new IllegalStateException("M3 Java ownership handoff is already blocked by an incomplete transfer");
        }
        // Set the latch before mutating either participant state or Rust's checkpoint. If force,
        // readback, or invalidation fails, later setter calls must continue to fail closed even
        // though the active participant may now contain Java ownership and an empty checkpoint.
        authorityHandoffBlocked = true;
        publishWorldCells();
        try {
            setWorldAuthorityCheckpoint(server, "");
            committedAuthorityOwner = AuthorityOwner.decode(
                    committedAuthorityOwnerAfterJavaWrite(committedSnapshot() != null));
            persistAndVerify(
                    server,
                    this,
                    encodedCommittedReceipt,
                    encodedPendingReceipt,
                    "M3 Rust authority downgrade before Java write");
            boolean invalidated;
            if ("rust-invalidation".equals(System.getProperty(PLAYER_ACTION_HANDOFF_FAILURE_INJECTION_PROPERTY))) {
                System.err.println(
                        "RS_FABRIC_M3_PLAYER_ACTION_HANDOFF_FAILURE_INJECTED stage=rust-invalidation");
                invalidated = false;
            } else {
                invalidated = Boolean.TRUE.equals(invokeBridge(
                        "invalidateM3WorldAuthorityCheckpoint", new Class<?>[] {Object.class}, server));
            }
            if (!invalidated) {
                throw new IllegalStateException("Rust rejected the persisted Java ownership transfer");
            }
            authorityHandoffBlocked = false;
            publishWorldCells();
        } catch (RuntimeException | LinkageError failure) {
            authorityHandoffBlocked = true;
            publishWorldCells();
            throw failure;
        }
        System.out.printf(
                "RS_FABRIC_M3_WORLD_AUTHORITY_JAVA_FALLBACK revision=%d reason=%s "
                        + "participant_readback=true rust_map_invalidated=true before_write=true%n",
                committedSnapshot() == null ? 0 : committedSnapshot().revision(),
                reason);
    }

    private boolean hasWorldAuthorityCell(MinecraftServer server, String dimension, BlockPos position) {
        refreshWorldAuthorityCellIndex(server);
        return worldAuthorityCells.contains(M3WorldDimension.cellKey(dimension, position));
    }

    private void setWorldAuthorityCheckpoint(MinecraftServer server, String encoded) {
        if (encoded == null || (!encoded.isEmpty() && !validWorldAuthorityCheckpoint(encoded))) {
            throw new IllegalArgumentException("M3 Rust world authority checkpoint is not bounded ASCII");
        }
        // Publish the new checkpoint with its index still unloaded: a non-empty checkpoint without an
        // exact index counts as tracked, so no reader can pair the new checkpoint with old cells.
        encodedWorldAuthorityCheckpoint = encoded;
        worldAuthorityCells = Set.of();
        worldAuthorityCellIndexLoaded = false;
        publishWorldCells();
        refreshWorldAuthorityCellIndex(server);
    }

    /**
     * Publishes one immutable record of the current tracked-cell state. Called on the server thread after
     * every change; readers on other threads never see the fields themselves.
     */
    void publishWorldCells() {
        publishedWorldCells = new M3WorldChunkCellWriteDecision.PublishedWorldCells(
                authorityHandoffBlocked,
                encodedWorldAuthorityCheckpoint,
                worldAuthorityCellIndexLoaded,
                worldAuthorityCells,
                Set.copyOf(worldAuthorityInFlightCells.values()));
    }

    private void refreshWorldAuthorityCellIndex(MinecraftServer server) {
        if (worldAuthorityCellIndexLoaded) {
            return;
        }
        if (encodedWorldAuthorityCheckpoint.isEmpty()) {
            worldAuthorityCells = Set.of();
            worldAuthorityCellIndexLoaded = true;
            publishWorldCells();
            return;
        }
        Set<M3WorldDimension.CellKey> cells = new HashSet<>();
        for (AuthorityCell cell : describeAuthorityCheckpointCells(server, encodedWorldAuthorityCheckpoint)) {
            if (!M3WorldDimension.isSupported(cell.dimension())
                    || !cells.add(M3WorldDimension.cellKey(cell.dimension(), cell.position()))) {
                throw new IllegalStateException("M3 Rust authority checkpoint has an unsupported or duplicate cell");
            }
        }
        if (cells.isEmpty()) {
            throw new IllegalStateException("M3 complete Rust authority checkpoint has no tracked cells");
        }
        worldAuthorityCells = Set.copyOf(cells);
        worldAuthorityCellIndexLoaded = true;
        publishWorldCells();
    }

    private static java.util.List<AuthorityCell> describeAuthorityCheckpointCells(
            MinecraftServer server, String encodedCheckpoint) {
        return parseAuthorityCheckpointCellRows(describeAuthorityCheckpointCellRows(server, encodedCheckpoint));
    }

    private static String describeAuthorityCheckpointCellRows(MinecraftServer server, String encodedCheckpoint) {
        Object described = invokeBridge(
                "describeM3WorldAuthorityCheckpointCells",
                new Class<?>[] {Object.class, String.class},
                server,
                encodedCheckpoint);
        if (!(described instanceof String rows) || rows.isEmpty()) {
            throw new IllegalStateException("Rust did not decode any complete M3 authority checkpoint cells");
        }
        return rows;
    }

    private static java.util.List<AuthorityCell> parseAuthorityCheckpointCellRows(String rows) {
        if (rows == null || rows.isEmpty()) {
            throw new IllegalStateException("Rust did not decode any complete M3 authority checkpoint cells");
        }
        String[] encodedRows = rows.split("\\n", -1);
        if (encodedRows.length > 512) {
            throw new IllegalStateException("M3 Rust authority checkpoint exceeds its cell count bound");
        }
        java.util.ArrayList<AuthorityCell> cells = new java.util.ArrayList<>(encodedRows.length);
        for (String row : encodedRows) {
            String[] fields = row.split("\\|", -1);
            if (fields.length != 6) {
                throw new IllegalStateException("Rust returned a malformed M3 authority checkpoint cell row");
            }
            int x = parseCanonicalInt(fields[1], "cell x");
            int y = parseCanonicalInt(fields[2], "cell y");
            int z = parseCanonicalInt(fields[3], "cell z");
            int stateId = parseCanonicalInt(fields[5], "cell block state");
            if (!validResourceId(fields[0])
                    || !validResourceId(fields[4])
                    || !validPosition(x, y, z)
                    || !validBlockStateId(stateId)) {
                throw new IllegalStateException("Rust returned an invalid M3 authority checkpoint cell");
            }
            cells.add(new AuthorityCell(fields[0], new BlockPos(x, y, z), fields[4], stateId));
        }
        return java.util.List.copyOf(cells);
    }

    private static void preflightStartupAuthorityCheckpoint(
            MinecraftServer server, String activeWorldId, M3WorldCommitPersistentState participant) {
        String checkpoint = participant.encodedWorldAuthorityCheckpoint;
        String pendingReceipt = participant.encodedPendingReceipt;
        if (checkpoint.isEmpty()) {
            if (missingCheckpointRecoveryRequested()
                    && participant.canRecoverMissingCheckpointAsJava(participant.committedSnapshot())) {
                System.out.println("RS_FABRIC_M3_MISSING_CHECKPOINT_RECOVERY_CANDIDATE "
                        + "requested_owner=java saved_receipt_match=pending");
                return;
            }
            if (!startupAuthorityCheckpointMatchesReceipt(
                    activeWorldId,
                    participant.committedAuthorityOwner.persistedValue,
                    participant.encodedCommittedReceipt,
                    pendingReceipt,
                    checkpoint,
                    "")) {
                throw new IllegalStateException(
                        "M3 Rust-owned startup WAL has no committed authority checkpoint to validate");
            }
            return;
        }
        String rows = describeAuthorityCheckpointCellRows(server, checkpoint);
        if (!startupAuthorityCheckpointMatchesReceipt(
                activeWorldId,
                participant.committedAuthorityOwner.persistedValue,
                participant.encodedCommittedReceipt,
                pendingReceipt,
                checkpoint,
                rows)) {
            throw new IllegalStateException(
                    "M3 persisted Rust authority checkpoint is incomplete or inconsistent with its receipts");
        }
    }

    private static boolean missingCheckpointRecoveryRequested() {
        return Boolean.getBoolean(RECOVER_MISSING_CHECKPOINT_AS_JAVA_PROPERTY)
                && Boolean.getBoolean(M3_TICK_GATE_PROPERTY)
                && Boolean.getBoolean("rsfabric.m3.playerActionRepeat")
                && Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit");
    }

    private boolean hasLaterRustReceiptWithoutCheckpoint(Snapshot committed) {
        return committedAuthorityOwner == AuthorityOwner.RUST
                && encodedWorldAuthorityCheckpoint.isEmpty()
                && committed != null
                && committed.revision() > 1;
    }

    boolean canRecoverMissingCheckpointAsJava(Snapshot committed) {
        return hasLaterRustReceiptWithoutCheckpoint(committed)
                && pendingAuthorityOwner == AuthorityOwner.UNKNOWN
                && encodedPendingReceipt.isEmpty()
                && encodedRollbackReceipt.isEmpty()
                && committed.playerInventoryTransition() == null
                && M3WorldDimension.isSupported(committed.dimension());
    }

    static boolean startupAuthorityCheckpointMatchesReceipt(
            String activeWorldId,
            String committedOwner,
            String encodedCommittedReceipt,
            String encodedPendingReceipt,
            String encodedCheckpoint,
            String describedCells) {
        if (encodedCheckpoint == null || encodedPendingReceipt == null) {
            return false;
        }
        if (encodedCheckpoint.isEmpty()) {
            if (!AuthorityOwner.RUST.persistedValue.equals(committedOwner)) {
                return true;
            }
            if (encodedCommittedReceipt == null
                    || encodedCommittedReceipt.isEmpty()
                    || !encodedPendingReceipt.isEmpty()) {
                return false;
            }
            try {
                Snapshot committed = Snapshot.decode(encodedCommittedReceipt);
                return committed.revision() == 1
                        && committed.worldId().equals(parseUuid(activeWorldId, "active Rust world ID"));
            } catch (IllegalArgumentException invalidReceipt) {
                return false;
            }
        }
        if (!AuthorityOwner.RUST.persistedValue.equals(committedOwner)
                || encodedCommittedReceipt == null
                || encodedCommittedReceipt.isEmpty()
                || !validWorldAuthorityCheckpoint(encodedCheckpoint)
                || describedCells == null
                || describedCells.isEmpty()) {
            return false;
        }
        Snapshot committed;
        Snapshot pending;
        try {
            committed = Snapshot.decode(encodedCommittedReceipt);
            pending = encodedPendingReceipt.isEmpty() ? null : Snapshot.decode(encodedPendingReceipt);
            if (!committed.worldId().equals(parseUuid(activeWorldId, "active Rust world ID"))) {
                return false;
            }
        } catch (IllegalArgumentException invalidReceipt) {
            return false;
        }

        String[] fields = encodedCheckpoint.split("\\|", -1);
        if (fields.length != 8
                || !"1".equals(fields[4])
                || !committed.worldId().toString().equals(fields[2])) {
            return false;
        }
        long checkpointRevision = worldAuthorityCheckpointRevision(encodedCheckpoint);
        long committedRevision = committed.revision();
        if (checkpointRevision < 1
                || checkpointRevision > committedRevision
                || committedRevision - checkpointRevision > 1
                || (pending != null && checkpointRevision != committedRevision)) {
            return false;
        }

        java.util.List<AuthorityCell> cells;
        try {
            cells = parseAuthorityCheckpointCellRows(describedCells);
            int declaredCellCount = parseCanonicalInt(fields[5], "checkpoint cell count");
            if (declaredCellCount <= 0 || declaredCellCount != cells.size()) {
                return false;
            }
        } catch (IllegalStateException malformedRows) {
            return false;
        }

        boolean committedCellFound = false;
        for (AuthorityCell cell : cells) {
            if (!M3WorldDimension.isSupported(cell.dimension())) {
                return false;
            }
            if (!isSnapshotPosition(cell.dimension(), cell.position(), committed)) {
                continue;
            }
            committedCellFound = true;
            String expectedBlock = checkpointRevision == committedRevision
                    ? committed.afterBlockId()
                    : committed.beforeBlockId();
            int expectedStateId = checkpointRevision == committedRevision
                    ? committed.afterBlockStateId()
                    : committed.beforeBlockStateId();
            if (!expectedBlock.equals(cell.blockId()) || expectedStateId != cell.blockStateId()) {
                return false;
            }
        }
        return checkpointRevision < committedRevision || committedCellFound;
    }

    private static int parseCanonicalInt(String value, String field) {
        try {
            int parsed = Integer.parseInt(value);
            if (!Integer.toString(parsed).equals(value)) {
                throw new NumberFormatException("noncanonical integer");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalStateException("Rust returned an invalid M3 authority " + field, error);
        }
    }

    private static boolean authorityCheckpointMatchesLiveWorld(
            MinecraftServer server, String encodedCheckpoint, Snapshot pendingProjection) {
        return authorityCheckpointLiveMismatch(server, encodedCheckpoint, pendingProjection, true) == null;
    }

    private static String authorityCheckpointLiveMismatch(
            MinecraftServer server,
            String encodedCheckpoint,
            Snapshot pendingProjection,
            boolean loadUnloadedCells) {
        java.util.List<AuthorityCell> cells = describeAuthorityCheckpointCells(server, encodedCheckpoint);
        boolean foundProjectionCell = pendingProjection == null;
        for (AuthorityCell cell : cells) {
            if (!M3WorldDimension.isSupported(cell.dimension())) {
                return "unsupported-dimension=" + cell.dimension();
            }
            ServerWorld world = M3WorldDimension.resolve(server, cell.dimension());
            if (world == null) {
                return "dimension-unavailable=" + cell.dimension();
            }
            BlockPos position = cell.position();
            boolean isProjectionCell = pendingProjection != null
                    && isSnapshotPosition(cell.dimension(), position, pendingProjection);
            if (isProjectionCell) {
                foundProjectionCell = true;
                if (!cell.blockId().equals(pendingProjection.afterBlockId())
                        || cell.blockStateId() != pendingProjection.afterBlockStateId()) {
                    return "projected-candidate-mismatch position=" + position
                            + " checkpoint=" + cell.blockId() + "/" + cell.blockStateId()
                            + " receipt_after=" + pendingProjection.afterBlockId() + "/"
                            + pendingProjection.afterBlockStateId();
                }
            }
            if (pendingProjection != null && !isProjectionCell && !world.isChunkLoaded(position)) {
                // Unloaded cells cannot receive a normal World#setBlockState write in this
                // process; every cell is loaded and checked during startup restoration.
                continue;
            }
            if (!world.isChunkLoaded(position) && !loadUnloadedCells) {
                continue;
            }
            if (!world.isChunkLoaded(position)) {
                world.getChunk(position.getX() >> 4, position.getZ() >> 4);
            }
            if (!world.isChunkLoaded(position)) {
                return "tracked-chunk-unavailable position=" + position;
            }
            BlockState actual = world.getBlockState(position);
            String expectedBlock = isProjectionCell ? pendingProjection.beforeBlockId() : cell.blockId();
            int expectedStateId = isProjectionCell
                    ? pendingProjection.beforeBlockStateId()
                    : cell.blockStateId();
            if (!expectedBlock.equals(Registries.BLOCK.getId(actual.getBlock()).toString())
                    || expectedStateId != Block.STATE_IDS.getRawId(actual)) {
                return "live-state-mismatch position=" + position
                        + " live=" + Registries.BLOCK.getId(actual.getBlock()) + "/"
                        + Block.STATE_IDS.getRawId(actual)
                        + " expected=" + expectedBlock + "/" + expectedStateId
                        + " projection_cell=" + isProjectionCell;
            }
        }
        return foundProjectionCell ? null : "projection-cell-missing";
    }

    private static boolean authorityCheckpointMatchesLiveWorldAtStartup(
            MinecraftServer server, String encodedCheckpoint, Snapshot durableReceipt) {
        String[] checkpointFields = encodedCheckpoint.split("\\|", -1);
        if (checkpointFields.length != 8
                || !authorityCheckpointIdentityAndCompletenessMatch(encodedCheckpoint, durableReceipt)) {
            return false;
        }
        long checkpointRevision;
        try {
            checkpointRevision = Long.parseLong(checkpointFields[3]);
            if (!Long.toString(checkpointRevision).equals(checkpointFields[3])) {
                return false;
            }
        } catch (NumberFormatException error) {
            return false;
        }
        boolean oneReceiptAhead = checkpointRevision < durableReceipt.revision();
        if (checkpointRevision != durableReceipt.revision()
                && (!oneReceiptAhead || checkpointRevision + 1 != durableReceipt.revision())) {
            return false;
        }
        String describedCells = describeAuthorityCheckpointCellRows(server, encodedCheckpoint);
        java.util.List<AuthorityCell> cells = parseAuthorityCheckpointCellRows(describedCells);
        Map<M3WorldDimension.CellKey, LiveBlockState> liveStates = new java.util.HashMap<>();
        for (AuthorityCell cell : cells) {
            if (!M3WorldDimension.isSupported(cell.dimension())) {
                return false;
            }
            ServerWorld world = M3WorldDimension.resolve(server, cell.dimension());
            if (world == null) {
                return false;
            }
            BlockPos position = cell.position();
            boolean receiptCell = isSnapshotPosition(cell.dimension(), position, durableReceipt);
            if (receiptCell && oneReceiptAhead) {
                // The one-revision-ahead Rust checkpoint stores this target's before-state;
                // reconcileStartupChunk already verified the durable receipt projection.
                continue;
            }
            if (!world.isChunkLoaded(position)) {
                world.getChunk(position.getX() >> 4, position.getZ() >> 4);
            }
            if (!world.isChunkLoaded(position)) {
                return false;
            }
            BlockState actual = world.getBlockState(position);
            liveStates.put(
                    M3WorldDimension.cellKey(cell.dimension(), position),
                    new LiveBlockState(
                            Registries.BLOCK.getId(actual.getBlock()).toString(),
                            Block.STATE_IDS.getRawId(actual)));
        }
        return authorityCheckpointCellsMatchLiveStates(
                describedCells, durableReceipt, oneReceiptAhead, liveStates);
    }

    static boolean authorityCheckpointCellsMatchLiveStates(
            String describedCells,
            Snapshot durableReceipt,
            boolean oneReceiptAhead,
            Map<M3WorldDimension.CellKey, LiveBlockState> liveStates) {
        if (durableReceipt == null || liveStates == null) {
            return false;
        }
        java.util.List<AuthorityCell> cells;
        try {
            cells = parseAuthorityCheckpointCellRows(describedCells);
        } catch (IllegalStateException malformedCells) {
            return false;
        }
        boolean receiptCellFound = false;
        for (AuthorityCell cell : cells) {
            if (!M3WorldDimension.isSupported(cell.dimension())) {
                return false;
            }
            boolean receiptCell = isSnapshotPosition(cell.dimension(), cell.position(), durableReceipt);
            if (receiptCell) {
                receiptCellFound = true;
                String expectedCheckpointBlock = oneReceiptAhead
                        ? durableReceipt.beforeBlockId()
                        : durableReceipt.afterBlockId();
                int expectedCheckpointState = oneReceiptAhead
                        ? durableReceipt.beforeBlockStateId()
                        : durableReceipt.afterBlockStateId();
                if (!cell.blockId().equals(expectedCheckpointBlock)
                        || cell.blockStateId() != expectedCheckpointState) {
                    return false;
                }
                if (oneReceiptAhead) {
                    continue;
                }
            }
            LiveBlockState actual = liveStates.get(M3WorldDimension.cellKey(cell.dimension(), cell.position()));
            if (actual == null
                    || !cell.blockId().equals(actual.blockId())
                    || cell.blockStateId() != actual.blockStateId()) {
                return false;
            }
        }
        return oneReceiptAhead || receiptCellFound;
    }

    private static boolean isSnapshotPosition(String dimension, BlockPos position, Snapshot snapshot) {
        return position != null
                && snapshot != null
                && dimension != null
                && dimension.equals(snapshot.dimension())
                && position.getX() == snapshot.x()
                && position.getY() == snapshot.y()
                && position.getZ() == snapshot.z();
    }

    private static M3WorldCommitPersistentState state(MinecraftServer server) {
        M3WorldCommitPersistentState active = ACTIVE_STATES.get(server);
        if (active != null) {
            return active;
        }
        preflightParticipantFile(server);
        M3WorldCommitPersistentState loaded = server.getOverworld()
                .getPersistentStateManager()
                .getOrCreate(M3WorldCommitPersistentState::fromNbt, M3WorldCommitPersistentState::new, DATA_ID);
        // Publish before registration becomes visible to off-thread readers. A reader that finds the state
        // must never see the field initializer's empty record.
        loaded.publishWorldCells();
        ACTIVE_STATES.put(server, loaded);
        // Register the exact checkpoint index before any off-thread write can ask about it. A failure here
        // leaves the index unloaded, which counts as tracked; the next server-thread use reports the error.
        try {
            loaded.refreshWorldAuthorityCellIndex(server);
        } catch (RuntimeException | LinkageError failure) {
            loaded.publishWorldCells();
        }
        return loaded;
    }

    private static void preflightParticipantFile(MinecraftServer server) {
        synchronized (PREFLIGHTED_SERVERS) {
            if (PREFLIGHTED_SERVERS.containsKey(server)) {
                return;
            }
            Path dataDirectory = server.getSavePath(WorldSavePath.ROOT).resolve("data");
            Path path = participantPath(server);
            if (Files.isSymbolicLink(dataDirectory)) {
                throw new IllegalStateException("M3 participant data directory must not be a symbolic link");
            }
            if (!Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                // PersistentStateManager 1.20.1 turns read failures into an absent state. Validate
                // any existing participant first so corruption cannot silently reset revision zero.
                readPersistedState(path);
            }
            PREFLIGHTED_SERVERS.put(server, Boolean.TRUE);
        }
    }

    /**
     * Off-thread-safe existence check that fails closed: absence counts only when it is definite
     * (NoSuchFileException). Any other outcome, including an unreadable parent or a dangling symbolic link,
     * counts as possibly present.
     */
    static boolean participantFileMayExist(Path participantFile) {
        try {
            return !Files.notExists(participantFile, LinkOption.NOFOLLOW_LINKS);
        } catch (SecurityException error) {
            return true;
        }
    }

    private static Path participantPath(MinecraftServer server) {
        return server.getSavePath(WorldSavePath.ROOT).resolve("data").resolve(DATA_ID + ".dat");
    }

    /**
     * Publishes the canonical participant file atomically: stage with CREATE_NEW, write, force the
     * staged bytes, rename over the canonical name, then the caller forces the file and directory.
     * A failure before the rename leaves the previous canonical file untouched.
     */
    static void writeParticipantFileAtomically(Path target, byte[] candidate) {
        Path normalized = target.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent == null
                || candidate == null
                || candidate.length == 0
                || candidate.length > MAX_PARTICIPANT_FILE_BYTES) {
            throw new IllegalStateException("M3 participant atomic write requires a bounded candidate and parent");
        }
        Path staging = parent.resolve(normalized.getFileName() + ".pending-" + UUID.randomUUID() + ".tmp");
        boolean staged = false;
        try {
            Files.createDirectories(parent);
            try (FileChannel channel = FileChannel.open(
                    staging,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                staged = true;
                ByteBuffer contents = ByteBuffer.wrap(candidate);
                while (contents.hasRemaining()) {
                    channel.write(contents);
                }
                channel.force(true);
            }
            Files.move(staging, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            staged = false;
        } catch (IOException error) {
            throw new IllegalStateException("M3 participant atomic write failed before publication", error);
        } finally {
            if (staged) {
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException ignored) {
                    // The staging name is unique; a leftover does not affect the canonical file.
                }
            }
        }
    }

    private static Path markerRegionPath(MinecraftServer server, ServerWorld world, Chunk chunk) {
        if (!isExactWorldChunk(world, chunk)
                || !M3WorldDimension.isSupported(M3WorldDimension.id(world))) {
            throw new IllegalArgumentException("M3 region artifact requires an exact live supported-dimension chunk");
        }
        return M3WorldDimension.regionFile(server, world, chunk.getPos());
    }

    private static Path markerRegionPath(MinecraftServer server, Snapshot snapshot) {
        if (snapshot == null) {
            throw new IllegalArgumentException("M3 region artifact requires a durable snapshot");
        }
        ServerWorld world = M3WorldDimension.resolve(server, snapshot.dimension());
        if (world == null) {
            throw new IllegalStateException("M3 region artifact dimension is unavailable: " + snapshot.dimension());
        }
        return M3WorldDimension.regionFile(server, world, new ChunkPos(snapshot.x() >> 4, snapshot.z() >> 4));
    }

    static void forceCompletedRegionArtifact(Path path) throws IOException {
        M3FileSystemDurability.forceFileAndParent(path, M3FileSystemDurability.Artifact.REGION);
    }

    private static void verifyRegionChunkState(
            MinecraftServer server,
            ServerWorld world,
            Chunk chunk,
            BlockPos position,
            String expectedBlockId,
            int expectedBlockStateId,
            String purpose)
            throws IOException {
        Path regionPath = markerRegionPath(server, world, chunk);
        try (RegionFile region = new RegionFile(regionPath, regionPath.getParent(), true)) {
            DataInputStream input = region.getChunkInputStream(chunk.getPos());
            if (input == null) {
                throw new IOException("M3 forced rollback region has no exact chunk entry");
            }
            NbtCompound chunkNbt;
            try (input) {
                chunkNbt = NbtIo.read(input, new NbtTagSizeTracker(16L * 1024 * 1024));
            }
            verifyRegionChunkState(
                    server,
                    world,
                    chunk,
                    position,
                    expectedBlockId,
                    expectedBlockStateId,
                    purpose,
                    chunkNbt);
        }
    }

    private static void verifyRegionChunkState(
            MinecraftServer server,
            ServerWorld world,
            Chunk chunk,
            BlockPos position,
            String expectedBlockId,
            int expectedBlockStateId,
            String purpose,
            NbtCompound chunkNbt)
            throws IOException {
        if (chunkNbt == null) {
            throw new IOException("M3 forced region readback has no exact chunk NBT");
        }
        ProtoChunk persistedChunk = ChunkSerializer.deserialize(
                world, world.getPointOfInterestStorage(), chunk.getPos(), chunkNbt);
        BlockState persistedState = persistedChunk.getBlockState(position);
        String persistedBlockId = Registries.BLOCK.getId(persistedState.getBlock()).toString();
        int persistedBlockStateId = Block.STATE_IDS.getRawId(persistedState);
        if (!expectedBlockId.equals(persistedBlockId) || expectedBlockStateId != persistedBlockStateId) {
            throw new IOException("M3 forced rollback region readback has a different block state");
        }
        String marker = "startup-rollback".equals(purpose)
                ? "RS_FABRIC_M3_ROLLBACK_REGION_READBACK"
                : "RS_FABRIC_M3_REGION_CHUNK_READBACK";
        System.out.printf(
                "%s position=%d,%d,%d block=%s state_id=%d region_file=%s "
                        + "exact_chunk_entry=true purpose=%s%n",
                marker,
                position.getX(),
                position.getY(),
                position.getZ(),
                persistedBlockId,
                persistedBlockStateId,
                markerRegionPath(server, world, chunk).getFileName(),
                purpose);
    }

    private Snapshot committedSnapshot() {
        return encodedCommittedReceipt.isEmpty() ? null : Snapshot.decode(encodedCommittedReceipt);
    }

    private Snapshot pendingSnapshot() {
        return encodedPendingReceipt.isEmpty() ? null : Snapshot.decode(encodedPendingReceipt);
    }

    private Snapshot latestSnapshot() {
        Snapshot pending = pendingSnapshot();
        return pending != null ? pending : committedSnapshot();
    }

    private Snapshot reconcileStartupChunk(MinecraftServer server, BlockPos expectedMarkerPosition) {
        Snapshot committed = committedSnapshot();
        Snapshot pending = pendingSnapshot();
        if (pending == null) {
            if (committed != null) {
                BlockPos committedPosition = new BlockPos(committed.x(), committed.y(), committed.z());
                ServerWorld world = M3WorldDimension.resolve(server, committed.dimension());
                if (world == null) {
                    throw new IllegalStateException("M3 committed receipt dimension is unavailable during recovery");
                }
                world.getChunk(committedPosition.getX() >> 4, committedPosition.getZ() >> 4);
                if (!world.isChunkLoaded(committedPosition)) {
                    throw new IllegalStateException("M3 committed receipt chunk failed to load during recovery");
                }
                if (shouldRestoreRustWorldCommitBaseline(
                        Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit"),
                        Boolean.getBoolean(PLAYER_ACTION_DURABLE_COMMIT_RECOVERY_PROPERTY),
                        committedAuthorityOwner.persistedValue)) {
                    requireLiveWorldMatches(server, committedPosition, committed);
                }
                if (expectedMarkerPosition != null && !expectedMarkerPosition.equals(committedPosition)) {
                    System.out.printf(
                            "RS_FABRIC_M3_WORLD_COMMIT_TARGET_ADVANCED committed_revision=%d "
                                    + "committed_position=%d,%d,%d next_marker_position=%d,%d,%d "
                                    + "prior_receipt_retained=true%n",
                            committed.revision(),
                            committed.x(),
                            committed.y(),
                            committed.z(),
                            expectedMarkerPosition.getX(),
                            expectedMarkerPosition.getY(),
                            expectedMarkerPosition.getZ());
                }
            }
            return committed;
        }

        requireSnapshotPosition(expectedMarkerPosition, pending);
        ServerWorld world = M3WorldDimension.resolve(server, pending.dimension());
        if (world == null || !world.isChunkLoaded(expectedMarkerPosition)) {
            throw new IllegalStateException("M3 pending commit target dimension or chunk is not loaded for recovery");
        }
        boolean matchesCommitted = committed != null
                && sameMutationTarget(committed, pending)
                && liveBlockMatches(
                        world,
                        expectedMarkerPosition,
                        committed.afterBlockId(),
                        committed.afterBlockStateId());
        boolean matchesPending = liveBlockMatches(
                world,
                expectedMarkerPosition,
                pending.afterBlockId(),
                pending.afterBlockStateId());
        Snapshot rollback = rollbackSnapshot();
        Snapshot savedBaseline = rollback == null ? pending : rollback;
        boolean matchesSavedBaseline = liveBlockMatches(
                world,
                expectedMarkerPosition,
                savedBaseline.beforeBlockId(),
                savedBaseline.beforeBlockStateId());
        Snapshot recoveredSnapshot = recoverySnapshot(
                committed, pending, matchesCommitted, matchesPending, matchesSavedBaseline);
        boolean matchesFabricMutationIntermediate = "minecraft:glass".equals(pending.beforeBlockId())
                && "minecraft:gold_block".equals(pending.afterBlockId())
                && liveBlockMatches(world, expectedMarkerPosition, "minecraft:air", 0);

        if (matchesCommitted) {
            reconcilePendingPlayerData(server, pending, false, "discarded");
            // The serializer did not advance the marker beyond its prior known saved state.
            encodedPendingReceipt = "";
            encodedRollbackReceipt = "";
            pendingAuthorityOwner = AuthorityOwner.UNKNOWN;
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=discarded revision=%d "
                            + "live_matches=committed%n",
                    pending.revision());
            return recoveredSnapshot;
        }
        if (matchesPending && !matchesSavedBaseline) {
            reconcilePendingPlayerData(server, pending, true, "promoted");
            // The region write completed before the process ended; finish its participant commit.
            AuthorityOwner recoveredOwner = pendingAuthorityOwner;
            encodedCommittedReceipt = encodedPendingReceipt;
            encodedPendingReceipt = "";
            encodedRollbackReceipt = "";
            committedAuthorityOwner = recoveredOwner;
            pendingAuthorityOwner = AuthorityOwner.UNKNOWN;
            if (recoveredOwner != AuthorityOwner.RUST) {
                encodedWorldAuthorityCheckpoint = "";
                worldAuthorityCellIndexLoaded = false;
                worldAuthorityCells = Set.of();
                publishWorldCells();
            }
            Snapshot recovered = recoveredSnapshot;
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=promoted revision=%d "
                            + "live_matches=pending%n",
                    recovered.revision());
            return recovered;
        }
        if (matchesSavedBaseline) {
            reconcilePendingPlayerData(server, pending, false, "discarded");
            encodedPendingReceipt = "";
            encodedRollbackReceipt = "";
            pendingAuthorityOwner = AuthorityOwner.UNKNOWN;
            String baselineOutcome = committed == null ? "initial-before" : "saved-before";
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=discarded revision=%d "
                            + "live_matches=%s world_id=%s sequence=%d dimension=%s "
                            + "position=%d,%d,%d before=%s before_state_id=%d after=%s "
                            + "after_state_id=%d digest=%s%n",
                    pending.revision(),
                    baselineOutcome,
                    pending.worldId(),
                    pending.sequence(),
                    pending.dimension(),
                    pending.x(),
                    pending.y(),
                    pending.z(),
                    pending.beforeBlockId(),
                    pending.beforeBlockStateId(),
                    pending.afterBlockId(),
                    pending.afterBlockStateId(),
                    pending.digest());
            return recoveredSnapshot;
        }
        if (matchesFabricMutationIntermediate) {
            reconcilePendingPlayerData(server, pending, false, "rollback-save-required");
            BlockState rollbackState = Blocks.GLASS.getDefaultState();
            if (Block.STATE_IDS.getRawId(rollbackState) != pending.beforeBlockStateId()
                    || !world.setBlockState(expectedMarkerPosition, rollbackState, 3)
                    || !liveBlockMatches(
                            world,
                            expectedMarkerPosition,
                            pending.beforeBlockId(),
                            pending.beforeBlockStateId())) {
                throw new IllegalStateException("M3 interrupted Fabric callback could not restore its Glass baseline");
            }
            startupRollbackReceipt = pending.encode();
            forcedRegionReadbackReceipt = "";
            markDirty();
            M3UnsafeWorldSaveGuard.requireChunkPersistence(
                    server, world, new ChunkPos(expectedMarkerPosition).toLong());
            System.out.printf(
                    "RS_FABRIC_M3_WORLD_COMMIT_INTENT_RECOVERED outcome=rollback-save-required "
                            + "revision=%d live_matches=air restored=minecraft:glass state_id=%d "
                            + "wal_retained=true chunk_save_required=true world_id=%s sequence=%d "
                            + "dimension=%s position=%d,%d,%d before=%s before_state_id=%d "
                            + "after=%s after_state_id=%d digest=%s%n",
                    pending.revision(),
                    pending.beforeBlockStateId(),
                    pending.worldId(),
                    pending.sequence(),
                    pending.dimension(),
                    pending.x(),
                    pending.y(),
                    pending.z(),
                    pending.beforeBlockId(),
                    pending.beforeBlockStateId(),
                    pending.afterBlockId(),
                    pending.afterBlockStateId(),
                    pending.digest());
            return committed;
        }
        throw new IllegalStateException(
                "M3 pending commit matches neither its previous saved state nor its candidate chunk state");
    }

    private static void reconcilePendingPlayerData(
            MinecraftServer server, Snapshot pending, boolean commitAfterState, String outcome) {
        PlayerInventoryTransition transition = pending.playerInventoryTransition();
        if (transition == null) {
            return;
        }
        try {
            M3PlayerDataFileReadback.reconcileCallbackTransition(
                    server.getSavePath(WorldSavePath.PLAYERDATA), transition, commitAfterState);
        } catch (IOException error) {
            throw new IllegalStateException(
                    "M3 playerdata WAL could not reconcile its exact callback inventory participant", error);
        }
        System.out.printf(
                "RS_FABRIC_M3_PLAYERDATA_WAL_RECOVERED world_id=%s sequence=%d revision=%d "
                        + "operation_sequence=%d player_uuid=%s outcome=%s inventory_state=%s "
                        + "file_force=true directory_force=true exact_readback=true%n",
                pending.worldId(),
                pending.sequence(),
                pending.revision(),
                transition.operationSequence(),
                transition.playerUuid(),
                outcome,
                commitAfterState
                        ? transition.afterCount() == 0
                                ? "empty"
                                : transition.afterItemId() + "x" + transition.afterCount()
                        : transition.beforeCount() == 0
                                ? "empty"
                                : transition.beforeItemId() + "x" + transition.beforeCount());
    }

    private Snapshot rollbackSnapshot() {
        return encodedRollbackReceipt.isEmpty() ? null : Snapshot.decode(encodedRollbackReceipt);
    }

    static M3WorldCommitPersistentState fromNbt(NbtCompound nbt) {
        if (!nbt.contains(SCHEMA_KEY, NbtElement.INT_TYPE)) {
            throw new IllegalStateException("M3 persisted commit state has an unsupported or incomplete schema");
        }
        int schema = nbt.getInt(SCHEMA_KEY);
        if (schema == LEGACY_SCHEMA_VERSION) {
            if (!nbt.contains(LEGACY_RECEIPT_KEY, NbtElement.STRING_TYPE)) {
                throw new IllegalStateException("M3 legacy commit state has no receipt");
            }
            String legacyReceipt = nbt.getString(LEGACY_RECEIPT_KEY);
            if (!legacyReceipt.isEmpty()) {
                Snapshot.decode(legacyReceipt);
            }
            // Version 1 wrote a candidate before the chunk. Treat it as an intent and reconcile
            // against the live marker on server start rather than trusting its ordering.
            M3WorldCommitPersistentState state =
                    new M3WorldCommitPersistentState("", legacyReceipt, legacyReceipt);
            state.pendingAuthorityOwner = legacyReceipt.isEmpty() ? AuthorityOwner.UNKNOWN : AuthorityOwner.JAVA;
            state.markDirty();
            return state;
        }
        if ((schema != SCHEMA_3_VERSION
                        && schema != PREVIOUS_SCHEMA_VERSION
                        && schema != SCHEMA_5_VERSION
                        && schema != SCHEMA_VERSION)
                || !nbt.contains(COMMITTED_RECEIPT_KEY, NbtElement.STRING_TYPE)
                || !nbt.contains(PENDING_RECEIPT_KEY, NbtElement.STRING_TYPE)
                || !nbt.contains(ROLLBACK_RECEIPT_KEY, NbtElement.STRING_TYPE)
                || (schema >= SCHEMA_5_VERSION
                        && !nbt.contains(WORLD_AUTHORITY_CHECKPOINT_KEY, NbtElement.STRING_TYPE))
                || (schema == SCHEMA_VERSION
                        && (!nbt.contains(COMMITTED_AUTHORITY_OWNER_KEY, NbtElement.STRING_TYPE)
                                || !nbt.contains(PENDING_AUTHORITY_OWNER_KEY, NbtElement.STRING_TYPE)))) {
            throw new IllegalStateException("M3 persisted commit state has an unsupported or incomplete schema");
        }
        String committed = nbt.getString(COMMITTED_RECEIPT_KEY);
        String pending = nbt.getString(PENDING_RECEIPT_KEY);
        String rollback = nbt.getString(ROLLBACK_RECEIPT_KEY);
        M3WorldCommitPersistentState state = new M3WorldCommitPersistentState(committed, pending, rollback);
        Snapshot committedSnapshot = state.committedSnapshot();
        Snapshot pendingSnapshot = state.pendingSnapshot();
        Snapshot rollbackSnapshot = state.rollbackSnapshot();
        boolean committedAndPendingShareEpoch = committedSnapshot != null
                && pendingSnapshot != null
                && committedSnapshot.epoch().equals(pendingSnapshot.epoch());
        boolean committedAndPendingShareTarget = sameMutationTarget(committedSnapshot, pendingSnapshot);
        boolean legacyCommittedPendingOrderInvalid = schema == SCHEMA_3_VERSION
                && committedSnapshot != null
                && pendingSnapshot != null
                && (!committedAndPendingShareTarget
                        || !committedSnapshot.afterBlockId().equals(pendingSnapshot.beforeBlockId())
                        || committedSnapshot.afterBlockStateId() != pendingSnapshot.beforeBlockStateId());
        boolean currentCommittedPendingOrderInvalid = schema >= PREVIOUS_SCHEMA_VERSION
                && committedSnapshot != null
                && pendingSnapshot != null
                && rollbackSnapshot == null;
        boolean committedPendingOrderInvalid = committedSnapshot != null
                && pendingSnapshot != null
                && (!committedSnapshot.worldId().equals(pendingSnapshot.worldId())
                        || committedSnapshot.revision() >= pendingSnapshot.revision()
                        || (committedAndPendingShareEpoch
                                && committedSnapshot.sequence() >= pendingSnapshot.sequence())
                        || legacyCommittedPendingOrderInvalid
                        || currentCommittedPendingOrderInvalid);
        if (committedPendingOrderInvalid) {
            throw new IllegalStateException("M3 persisted commit journal has an invalid committed/pending order");
        }
        boolean javaOwnedFallbackContinuation = schema == SCHEMA_VERSION
                && committedSnapshot != null
                && pendingSnapshot != null
                && rollbackSnapshot != null
                && "java".equals(nbt.getString(COMMITTED_AUTHORITY_OWNER_KEY))
                && "java".equals(nbt.getString(PENDING_AUTHORITY_OWNER_KEY))
                && nbt.getString(WORLD_AUTHORITY_CHECKPOINT_KEY).isEmpty()
                && sameMutationTarget(committedSnapshot, pendingSnapshot)
                && pendingSnapshot.equals(rollbackSnapshot)
                && !"minecraft:air".equals(pendingSnapshot.beforeBlockId())
                && !"minecraft:glass".equals(pendingSnapshot.beforeBlockId())
                && pendingSnapshot.beforeBlockStateId() > 0
                && "minecraft:air".equals(pendingSnapshot.afterBlockId())
                && pendingSnapshot.afterBlockStateId() == 0;
        boolean currentRollbackDoesNotFollowCommit = schema >= PREVIOUS_SCHEMA_VERSION
                && committedSnapshot != null
                && rollbackSnapshot != null
                && (!rollbackSnapshot.worldId().equals(committedSnapshot.worldId())
                        || rollbackSnapshot.revision() <= committedSnapshot.revision()
                        || (rollbackSnapshot.epoch().equals(committedSnapshot.epoch())
                                && rollbackSnapshot.sequence() <= committedSnapshot.sequence())
                        || (committedAndPendingShareTarget
                                && (!sameMutationTarget(committedSnapshot, rollbackSnapshot)
                                        || (!javaOwnedFallbackContinuation
                                                && (!committedSnapshot.afterBlockId()
                                                                .equals(rollbackSnapshot.beforeBlockId())
                                                        || committedSnapshot.afterBlockStateId()
                                                                != rollbackSnapshot.beforeBlockStateId())))));
        if (rollbackSnapshot != null
                && (pendingSnapshot == null
                        || !rollbackSnapshot.worldId().equals(pendingSnapshot.worldId())
                        || rollbackSnapshot.revision() > pendingSnapshot.revision()
                        || (rollbackSnapshot.epoch().equals(pendingSnapshot.epoch())
                                && rollbackSnapshot.sequence() > pendingSnapshot.sequence())
                        || !sameMutationTarget(rollbackSnapshot, pendingSnapshot)
                        || (schema == SCHEMA_3_VERSION && committedSnapshot != null)
                        || currentRollbackDoesNotFollowCommit)) {
            throw new IllegalStateException("M3 persisted commit journal has an invalid rollback baseline");
        }
        if (pendingSnapshot != null && committedSnapshot == null && rollbackSnapshot == null) {
            throw new IllegalStateException("M3 initial pending intent is missing its durable rollback baseline");
        }
        if (schema == SCHEMA_3_VERSION && committedSnapshot != null && pendingSnapshot != null) {
            // Schema 3 allowed only an uncoalesced same-target intent. Its before-state is exactly
            // the committed after-state, so it can safely seed schema 4's rollback receipt.
            state.encodedRollbackReceipt = pending;
        }
        if (schema >= SCHEMA_5_VERSION) {
            state.encodedWorldAuthorityCheckpoint = nbt.getString(WORLD_AUTHORITY_CHECKPOINT_KEY);
            if (!state.encodedWorldAuthorityCheckpoint.isEmpty()
                    && (!validWorldAuthorityCheckpoint(state.encodedWorldAuthorityCheckpoint)
                            || committedSnapshot == null)) {
                throw new IllegalStateException(
                        "M3 persisted world authority checkpoint is invalid or has no committed receipt");
            }
        } else {
            // Receipt-only historical saves cannot prove the full set of Rust-owned cells.
            state.encodedWorldAuthorityCheckpoint = "";
        }
        if (schema == SCHEMA_VERSION) {
            state.committedAuthorityOwner = AuthorityOwner.decode(nbt.getString(COMMITTED_AUTHORITY_OWNER_KEY));
            state.pendingAuthorityOwner = AuthorityOwner.decode(nbt.getString(PENDING_AUTHORITY_OWNER_KEY));
        } else {
            // Older receipts did not record who owned their mutation. A complete checkpoint
            // proves Rust provenance; receipt-only states and unresolved old intents do not.
            state.committedAuthorityOwner = committedSnapshot == null
                    ? AuthorityOwner.UNKNOWN
                    : state.encodedWorldAuthorityCheckpoint.isEmpty() ? AuthorityOwner.JAVA : AuthorityOwner.RUST;
            state.pendingAuthorityOwner = pendingSnapshot == null ? AuthorityOwner.UNKNOWN : AuthorityOwner.JAVA;
            state.markDirty();
        }
        if ((committedSnapshot == null) != (state.committedAuthorityOwner == AuthorityOwner.UNKNOWN)
                || (pendingSnapshot == null) != (state.pendingAuthorityOwner == AuthorityOwner.UNKNOWN)
                || (!state.encodedWorldAuthorityCheckpoint.isEmpty()
                        && state.committedAuthorityOwner != AuthorityOwner.RUST)
                || (state.committedAuthorityOwner == AuthorityOwner.JAVA
                        && state.pendingAuthorityOwner == AuthorityOwner.RUST)) {
            throw new IllegalStateException("M3 persisted authority owner does not match its receipt journal");
        }
        return state;
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        nbt.putInt(SCHEMA_KEY, SCHEMA_VERSION);
        nbt.putString(COMMITTED_RECEIPT_KEY, encodedCommittedReceipt);
        nbt.putString(PENDING_RECEIPT_KEY, encodedPendingReceipt);
        nbt.putString(ROLLBACK_RECEIPT_KEY, encodedRollbackReceipt);
        nbt.putString(WORLD_AUTHORITY_CHECKPOINT_KEY, encodedWorldAuthorityCheckpoint);
        nbt.putString(COMMITTED_AUTHORITY_OWNER_KEY, committedAuthorityOwner.persistedValue);
        nbt.putString(PENDING_AUTHORITY_OWNER_KEY, pendingAuthorityOwner.persistedValue);
        return nbt;
    }

    private static boolean validWorldAuthorityCheckpoint(String encoded) {
        if (encoded == null
                || encoded.isEmpty()
                || encoded.length() > MAX_WORLD_AUTHORITY_CHECKPOINT_BYTES
                || !encoded.startsWith("RSFWA|1|")) {
            return false;
        }
        for (int index = 0; index < encoded.length(); index++) {
            if (encoded.charAt(index) > 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static long worldAuthorityCheckpointRevision(String encoded) {
        if (!validWorldAuthorityCheckpoint(encoded)) {
            return -1;
        }
        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 8) {
            return -1;
        }
        try {
            long revision = Long.parseLong(fields[3]);
            return revision > 0 && Long.toString(revision).equals(fields[3]) ? revision : -1;
        } catch (NumberFormatException error) {
            return -1;
        }
    }

    static boolean authorityCheckpointAtReceiptRevision(String encoded, Snapshot receipt) {
        return receipt != null && worldAuthorityCheckpointRevision(encoded) == receipt.revision();
    }

    public static boolean shouldAcknowledgeDurableReceiptAfterVanillaSave(
            boolean tickGateEnabled, boolean javaWorldAuthorityEnabled, boolean durablePlayerActionEnabled) {
        return tickGateEnabled && (!javaWorldAuthorityEnabled || durablePlayerActionEnabled);
    }

    static boolean shouldRestoreRustWorldCommitBaseline(
            boolean durablePlayerActionAuthority, boolean durableCommitRecoveryCapability, String owner) {
        if (!durablePlayerActionAuthority && !durableCommitRecoveryCapability) {
            return true;
        }
        return switch (owner) {
            case "rust" -> true;
            case "java" -> false;
            default -> throw new IllegalStateException("M3 durable receipt has no explicit authority owner");
        };
    }

    static boolean shouldTransferRustAuthorityToJavaAtStartup(
            boolean durablePlayerActionAuthority, boolean durableCommitRecoveryCapability, String owner) {
        return !durablePlayerActionAuthority
                && !durableCommitRecoveryCapability
                && AuthorityOwner.RUST.persistedValue.equals(owner);
    }

    static String committedAuthorityOwnerAfterJavaWrite(boolean hasCommittedReceipt) {
        return hasCommittedReceipt ? AuthorityOwner.JAVA.persistedValue : AuthorityOwner.UNKNOWN.persistedValue;
    }

    static boolean authorityCheckpointIdentityAndCompletenessMatch(String encoded, Snapshot receipt) {
        if (encoded == null || receipt == null) {
            return false;
        }
        String[] fields = encoded.split("\\|", -1);
        return fields.length == 8
                && receipt.worldId().toString().equals(fields[2])
                && "1".equals(fields[4]);
    }

    static boolean startupStateMatchesActiveWorld(
            String activeWorldId, String encodedCheckpoint, String... encodedReceipts) {
        if (activeWorldId == null) {
            return false;
        }
        UUID active;
        try {
            active = parseUuid(activeWorldId, "active Rust world ID");
        } catch (IllegalArgumentException invalidActiveWorldId) {
            return false;
        }
        if (encodedCheckpoint == null) {
            return false;
        }
        if (!encodedCheckpoint.isEmpty()) {
            if (!validWorldAuthorityCheckpoint(encodedCheckpoint)) {
                return false;
            }
            String[] fields = encodedCheckpoint.split("\\|", -1);
            if (fields.length != 8) {
                return false;
            }
            try {
                if (!active.equals(parseUuid(fields[2], "checkpoint world ID"))) {
                    return false;
                }
            } catch (IllegalArgumentException invalidCheckpointWorldId) {
                return false;
            }
        }
        if (encodedReceipts == null) {
            return false;
        }
        try {
            for (String encodedReceipt : encodedReceipts) {
                if (encodedReceipt == null) {
                    return false;
                }
                if (!encodedReceipt.isEmpty() && !active.equals(Snapshot.decode(encodedReceipt).worldId())) {
                    return false;
                }
            }
        } catch (IllegalArgumentException invalidReceipt) {
            return false;
        }
        return true;
    }

    static boolean startupParticipantMatchesActiveWorld(String activeWorldId, Path worldRoot) {
        M3WorldCommitPersistentState participant = readStartupParticipant(worldRoot);
        return participant != null && startupParticipantMatchesActiveWorld(activeWorldId, participant);
    }

    private static M3WorldCommitPersistentState readStartupParticipant(Path worldRoot) {
        if (worldRoot == null || Files.isSymbolicLink(worldRoot)
                || !Files.isDirectory(worldRoot, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Path dataDirectory = worldRoot.resolve("data");
        if (Files.isSymbolicLink(dataDirectory)
                || (Files.exists(dataDirectory, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isDirectory(dataDirectory, LinkOption.NOFOLLOW_LINKS))) {
            return null;
        }
        Path participantFile = dataDirectory.resolve(DATA_ID + ".dat");
        if (!Files.notExists(participantFile, LinkOption.NOFOLLOW_LINKS)) {
            return readPersistedState(participantFile);
        }
        return new M3WorldCommitPersistentState();
    }

    private static boolean startupParticipantMatchesActiveWorld(
            String activeWorldId, M3WorldCommitPersistentState participant) {
        return startupStateMatchesActiveWorld(
                activeWorldId,
                participant.encodedWorldAuthorityCheckpoint,
                participant.encodedCommittedReceipt,
                participant.encodedPendingReceipt,
                participant.encodedRollbackReceipt,
                participant.startupRollbackReceipt,
                participant.failedRegionWriteReceipt,
                participant.forcedIntentReceipt,
                participant.forcedRegionReceipt,
                participant.forcedRegionReadbackReceipt,
                participant.forcedReceiptParticipantFile,
                participant.forcedReceiptRegionFile);
    }

    static boolean nonDurableStartupWithoutReceiptIsPristine(
            String committedOwner, String pendingOwner, String... participantState) {
        if (!AuthorityOwner.UNKNOWN.persistedValue.equals(committedOwner)
                || !AuthorityOwner.UNKNOWN.persistedValue.equals(pendingOwner)
                || participantState == null) {
            return false;
        }
        for (String encodedState : participantState) {
            if (encodedState == null || !encodedState.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static void requireStartupWorldIdentity(
            MinecraftServer server, M3WorldCommitPersistentState participant) {
        Object activeWorldId = invokeBridge("m3WorldId", new Class<?>[] {Object.class}, server);
        if (!(activeWorldId instanceof String worldId)
                || !startupStateMatchesActiveWorld(
                        worldId,
                        participant.encodedWorldAuthorityCheckpoint,
                        participant.encodedCommittedReceipt,
                        participant.encodedPendingReceipt,
                        participant.encodedRollbackReceipt,
                        participant.startupRollbackReceipt,
                        participant.failedRegionWriteReceipt,
                        participant.forcedIntentReceipt,
                        participant.forcedRegionReceipt,
                        participant.forcedRegionReadbackReceipt,
                        participant.forcedReceiptParticipantFile,
                        participant.forcedReceiptRegionFile)) {
            System.err.println(
                    "RS_FABRIC_M3_STARTUP_WORLD_IDENTITY_REJECTED before_reconciliation=true");
            throw new IllegalStateException(
                    "M3 persisted startup state does not match the active Rust world identity");
        }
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
