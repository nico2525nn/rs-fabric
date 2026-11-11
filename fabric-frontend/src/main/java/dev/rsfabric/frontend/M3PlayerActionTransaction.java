package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.network.packet.c2s.play.PlayerInteractBlockC2SPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.hit.BlockHitResult;

/** Strict decoder for one Rust-authorized Protocol 763 block action. */
record M3PlayerActionTransaction(
        UUID worldId,
        UUID epoch,
        long operationSequence,
        UUID idempotencyKey,
        long sessionGeneration,
        UUID playerUuid,
        String dimension,
        int x,
        int y,
        int z,
        String direction,
        int startPacketSequence,
        String phase,
        int packetSequence,
        String expectedBlock,
        String resultBlock,
        long maxAgeMillis,
        long worldReceiptMaxAgeMillis,
        M3PlayerInventoryCallbackPermit inventoryCallbackPermit) {
    enum JavaFallbackReason {
        UNSUPPORTED_BLOCK_BASELINE,
        PLAYER_BLOCK_BREAK_CALLBACK
    }

    static final int WORLD_RECEIPT_VERSION = 1;
    static final int UNSUPPORTED_BLOCK_JAVA_FALLBACK_RECEIPT_VERSION = 3;
    static final int PLAYER_BLOCK_BREAK_CALLBACK_FALLBACK_RECEIPT_VERSION = 4;

    static final int MAX_ENCODED_BYTES = 2048;
    private static final String HEADER = "RSFM";
    private static final String PROTOCOL = "763";
    static final long MAX_ACTION_AGE_MILLIS = 2_000;
    static final long MAX_WORLD_RECEIPT_AGE_MILLIS = 30_000;

    static M3PlayerActionTransaction decode(
            String encoded,
            String expectedWorldId,
            String expectedEpoch,
            long expectedGeneration,
            UUID expectedPlayer,
            PlayerActionC2SPacket packet) {
        return decode(encoded, expectedWorldId, expectedEpoch, expectedGeneration, expectedPlayer, packet, false);
    }

    static M3PlayerActionTransaction decode(
            String encoded,
            String expectedWorldId,
            String expectedEpoch,
            long expectedGeneration,
            UUID expectedPlayer,
            PlayerActionC2SPacket packet,
            boolean inventoryCallbackExpected) {
        if (encoded == null || encoded.isEmpty() || expectedGeneration <= 0 || expectedPlayer == null || packet == null) {
            throw new IllegalArgumentException("M3 player-action permit is missing its identity or packet");
        }
        if (encoded.length() > MAX_ENCODED_BYTES
                || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_ENCODED_BYTES) {
            throw new IllegalArgumentException("M3 player-action permit exceeds its byte bound");
        }
        for (int index = 0; index < encoded.length(); index++) {
            if (encoded.charAt(index) > 0x7f) {
                throw new IllegalArgumentException("M3 player-action permit is not canonical ASCII");
            }
        }
        String[] fields = encoded.split("\\|", -1);
        int expectedFieldCount = inventoryCallbackExpected ? 28 : 21;
        String expectedVersion = inventoryCallbackExpected ? "3" : "2";
        if (fields.length != expectedFieldCount) {
            throw new IllegalArgumentException("M3 player-action permit has an invalid field count");
        }
        if (!HEADER.equals(fields[0]) || !expectedVersion.equals(fields[1]) || !PROTOCOL.equals(fields[2])) {
            throw new IllegalArgumentException("M3 player-action permit has an unsupported header or profile version");
        }

        UUID worldId = requireCanonicalUuid(fields[3], "world ID");
        UUID epoch = requireCanonicalUuid(fields[4], "epoch");
        UUID idempotencyKey = requireCanonicalUuid(fields[6], "idempotency key");
        UUID playerUuid = requireCanonicalUuid(fields[8], "player UUID");
        long operationSequence = parsePositiveLong(fields[5], "operation sequence");
        long sessionGeneration = parsePositiveLong(fields[7], "session generation");
        int x = parseCanonicalInt(fields[10], "x");
        int y = parseCanonicalInt(fields[11], "y");
        int z = parseCanonicalInt(fields[12], "z");
        int startPacketSequence = parseNonnegativeInt(fields[14], "start packet sequence");
        int packetSequence = parseNonnegativeInt(fields[16], "packet sequence");
        long maxAgeMillis = parsePositiveLong(fields[19], "maximum age");
        long worldReceiptMaxAgeMillis = parsePositiveLong(fields[20], "world receipt maximum age");
        M3PlayerInventoryCallbackPermit inventoryCallbackPermit = inventoryCallbackExpected
                ? M3PlayerInventoryCallbackPermit.decode(fields, 1)
                : null;
        String expectedAction = actionName(packet.getAction().name());
        String direction = packet.getDirection().name().toLowerCase(java.util.Locale.ROOT);
        BlockPos packetPosition = packet.getPos();

        if (!worldId.toString().equals(expectedWorldId)
                || !epoch.toString().equals(expectedEpoch)
                || sessionGeneration != expectedGeneration
                || !playerUuid.equals(expectedPlayer)
                || !"minecraft:overworld".equals(fields[9])
                || x != packetPosition.getX()
                || y != packetPosition.getY()
                || z != packetPosition.getZ()
                || !direction.equals(fields[13])
                || !expectedAction.equals(fields[15])
                || packetSequence != packet.getSequence()
                || !"minecraft:glass".equals(fields[17])
                || !("minecraft:air".equals(fields[18]) || "minecraft:gold_block".equals(fields[18]))
                || (inventoryCallbackExpected && !"minecraft:air".equals(fields[18]))
                || maxAgeMillis != MAX_ACTION_AGE_MILLIS
                || (worldReceiptMaxAgeMillis != MAX_ACTION_AGE_MILLIS
                        && worldReceiptMaxAgeMillis != MAX_WORLD_RECEIPT_AGE_MILLIS)
                || ("start".equals(fields[15]) && packetSequence != startPacketSequence)
                || (!"start".equals(fields[15]) && packetSequence <= startPacketSequence)) {
            throw new IllegalArgumentException("M3 player-action permit does not match the exact live packet identity");
        }
        return new M3PlayerActionTransaction(
                worldId,
                epoch,
                operationSequence,
                idempotencyKey,
                sessionGeneration,
                playerUuid,
                fields[9],
                x,
                y,
                z,
                direction,
                startPacketSequence,
                fields[15],
                packetSequence,
                fields[17],
                fields[18],
                maxAgeMillis,
                worldReceiptMaxAgeMillis,
                inventoryCallbackPermit);
    }

    static M3PlayerActionTransaction decodePlacement(
            String encoded,
            String expectedWorldId,
            String expectedEpoch,
            long expectedGeneration,
            UUID expectedPlayer,
            PlayerInteractBlockC2SPacket packet) {
        if (encoded == null || encoded.isEmpty() || expectedGeneration <= 0 || expectedPlayer == null || packet == null) {
            throw new IllegalArgumentException("M3 placement permit is missing its identity or packet");
        }
        if (encoded.length() > MAX_ENCODED_BYTES
                || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_ENCODED_BYTES) {
            throw new IllegalArgumentException("M3 placement permit exceeds its byte bound");
        }
        for (int index = 0; index < encoded.length(); index++) {
            if (encoded.charAt(index) > 0x7f) {
                throw new IllegalArgumentException("M3 placement permit is not canonical ASCII");
            }
        }
        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 28 || !HEADER.equals(fields[0]) || !"4".equals(fields[1])
                || !PROTOCOL.equals(fields[2])) {
            throw new IllegalArgumentException("M3 placement permit has an unsupported header or field count");
        }
        UUID worldId = requireCanonicalUuid(fields[3], "world ID");
        UUID epoch = requireCanonicalUuid(fields[4], "epoch");
        UUID idempotencyKey = requireCanonicalUuid(fields[6], "idempotency key");
        UUID playerUuid = requireCanonicalUuid(fields[8], "player UUID");
        long operationSequence = parsePositiveLong(fields[5], "operation sequence");
        long sessionGeneration = parsePositiveLong(fields[7], "session generation");
        int x = parseCanonicalInt(fields[10], "x");
        int y = parseCanonicalInt(fields[11], "y");
        int z = parseCanonicalInt(fields[12], "z");
        int startPacketSequence = parseNonnegativeInt(fields[14], "start packet sequence");
        int packetSequence = parseNonnegativeInt(fields[16], "packet sequence");
        BlockHitResult hit = packet.getBlockHitResult();
        BlockPos support = hit.getBlockPos();
        Direction face = hit.getSide();
        BlockPos target = support.offset(face);
        M3PlayerInventoryCallbackPermit inventoryCallbackPermit = M3PlayerInventoryCallbackPermit.decode(fields, 2);
        String direction = face.getName();

        if (packet.getHand() != Hand.MAIN_HAND
                || hit.isInsideBlock()
                || !worldId.toString().equals(expectedWorldId)
                || !epoch.toString().equals(expectedEpoch)
                || sessionGeneration != expectedGeneration
                || !playerUuid.equals(expectedPlayer)
                || !"minecraft:overworld".equals(fields[9])
                || x != target.getX()
                || y != target.getY()
                || z != target.getZ()
                || !direction.equals(fields[13])
                || packetSequence != packet.getSequence()
                || !"place".equals(fields[15])
                || packetSequence != startPacketSequence
                || !"minecraft:air".equals(fields[17])
                || !"minecraft:stone".equals(fields[18])
                || parsePositiveLong(fields[19], "maximum age") != MAX_ACTION_AGE_MILLIS
                || parsePositiveLong(fields[20], "world receipt maximum age") != MAX_WORLD_RECEIPT_AGE_MILLIS) {
            throw new IllegalArgumentException("M3 placement permit does not match the exact live packet identity");
        }
        return new M3PlayerActionTransaction(
                worldId,
                epoch,
                operationSequence,
                idempotencyKey,
                sessionGeneration,
                playerUuid,
                fields[9],
                x,
                y,
                z,
                direction,
                startPacketSequence,
                fields[15],
                packetSequence,
                fields[17],
                fields[18],
                MAX_ACTION_AGE_MILLIS,
                MAX_WORLD_RECEIPT_AGE_MILLIS,
                inventoryCallbackPermit);
    }

    boolean sameOperation(M3PlayerActionTransaction other) {
        return other != null
                && worldId.equals(other.worldId)
                && epoch.equals(other.epoch)
                && operationSequence == other.operationSequence
                && idempotencyKey.equals(other.idempotencyKey)
                && sessionGeneration == other.sessionGeneration
                && playerUuid.equals(other.playerUuid)
                && dimension.equals(other.dimension)
                && x == other.x
                && y == other.y
                && z == other.z
                && startPacketSequence == other.startPacketSequence
                && expectedBlock.equals(other.expectedBlock)
                && resultBlock.equals(other.resultBlock)
                && java.util.Objects.equals(inventoryCallbackPermit, other.inventoryCallbackPermit)
                && maxAgeMillis == other.maxAgeMillis
                && worldReceiptMaxAgeMillis == other.worldReceiptMaxAgeMillis;
    }

    boolean canReplanPlayerBreakCallbackFallbackFrom(
            M3PlayerActionTransaction start,
            boolean rustStartObserved,
            boolean javaFallbackSelectedAtStart,
            JavaFallbackReason fallbackReasonAtStart,
            JavaFallbackReason fallbackReasonAtStop,
            String observedBlockId,
            int observedBlockStateId) {
        return start != null
                && "start".equals(start.phase())
                && "stop".equals(phase())
                && start.sameOperation(this)
                && rustStartObserved
                && !javaFallbackSelectedAtStart
                && fallbackReasonAtStart == null
                && fallbackReasonAtStop == JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK
                && supportsJavaFallbackBreak()
                && matchesJavaFallbackBaseline(
                        observedBlockId,
                        observedBlockStateId,
                        JavaFallbackReason.PLAYER_BLOCK_BREAK_CALLBACK);
    }

    boolean supportsJavaFallbackBreak() {
        return "minecraft:glass".equals(expectedBlock)
                && "minecraft:air".equals(resultBlock)
                && inventoryCallbackPermit == null;
    }

    boolean matchesJavaFallbackBaseline(String blockId, int blockStateId) {
        return matchesJavaFallbackBaseline(blockId, blockStateId, JavaFallbackReason.UNSUPPORTED_BLOCK_BASELINE);
    }

    boolean matchesJavaFallbackBaseline(String blockId, int blockStateId, JavaFallbackReason reason) {
        if (!supportsJavaFallbackBreak() || blockId == null || blockStateId <= 0 || reason == null) {
            return false;
        }
        return switch (reason) {
            case UNSUPPORTED_BLOCK_BASELINE ->
                    !"minecraft:air".equals(blockId) && !"minecraft:glass".equals(blockId);
            case PLAYER_BLOCK_BREAK_CALLBACK -> expectedBlock.equals(blockId);
        };
    }

    BlockPos position() {
        return new BlockPos(x, y, z);
    }

    long worldReceiptDeadlineNanos(long receivedAtNanos) {
        return Math.addExact(receivedAtNanos, TimeUnit.MILLISECONDS.toNanos(worldReceiptMaxAgeMillis));
    }

    private static String actionName(String packetAction) {
        return switch (packetAction) {
            case "START_DESTROY_BLOCK" -> "start";
            case "STOP_DESTROY_BLOCK" -> "stop";
            case "ABORT_DESTROY_BLOCK" -> "abort";
            default -> throw new IllegalArgumentException("M3 permit is unsupported for action " + packetAction);
        };
    }

    private static UUID requireCanonicalUuid(String value, String field) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("M3 player-action " + field + " is not canonical");
            }
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("M3 player-action permit has an invalid " + field, error);
        }
    }

    private static long parsePositiveLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0 || !Long.toString(parsed).equals(value)) {
                throw new NumberFormatException("value must be canonical and positive");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 player-action permit has an invalid " + field, error);
        }
    }

    static int parseNonnegativeInt(String value, String field) {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 0 || !Integer.toString(parsed).equals(value)) {
                throw new NumberFormatException("value must be canonical and nonnegative");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 player-action permit has an invalid " + field, error);
        }
    }

    private static int parseCanonicalInt(String value, String field) {
        try {
            int parsed = Integer.parseInt(value);
            if (!Integer.toString(parsed).equals(value)) {
                throw new NumberFormatException("value is not canonical decimal");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 player-action permit has an invalid " + field, error);
        }
    }
}

record M3PlayerInventoryCallbackPermit(
        int version,
        String callbackId,
        String domainId,
        int slot,
        String beforeItemId,
        int beforeCount,
        String afterItemId,
        int afterCount) {
    private static final String DOMAIN_ID = "player_inventory";
    private static final String CALLBACK_ID = "rsfabric_m3_inventory_probe:player_block_break_after";
    private static final String PLACEMENT_ID = "minecraft:vanilla_block_placement";

    M3PlayerInventoryCallbackPermit {
        boolean breakTransition = version == 1
                && CALLBACK_ID.equals(callbackId)
                && "minecraft:air".equals(beforeItemId)
                && beforeCount == 0
                && "minecraft:diamond".equals(afterItemId)
                && afterCount == 1;
        boolean placementTransition = version == 2
                && PLACEMENT_ID.equals(callbackId)
                && "minecraft:stone".equals(beforeItemId)
                && beforeCount == 1
                && "minecraft:air".equals(afterItemId)
                && afterCount == 0;
        if ((!breakTransition && !placementTransition) || !DOMAIN_ID.equals(domainId) || slot != 0) {
            throw new IllegalArgumentException("M3 player-action inventory callback permit is outside its exact allowlist");
        }
    }

    static M3PlayerInventoryCallbackPermit decode(String[] fields, int version) {
        return new M3PlayerInventoryCallbackPermit(
                version,
                fields[21],
                fields[22],
                M3PlayerActionTransaction.parseNonnegativeInt(fields[23], "inventory slot"),
                fields[24],
                M3PlayerActionTransaction.parseNonnegativeInt(fields[25], "inventory before count"),
                fields[26],
                M3PlayerActionTransaction.parseNonnegativeInt(fields[27], "inventory after count"));
    }
}
