package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.util.math.BlockPos;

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
        long maxAgeMillis) {
    static final int MAX_ENCODED_BYTES = 2048;
    private static final String[] HEADER_FIELDS = {"RSFM", "1", "763"};

    static M3PlayerActionTransaction decode(
            String encoded,
            String expectedWorldId,
            String expectedEpoch,
            long expectedGeneration,
            UUID expectedPlayer,
            PlayerActionC2SPacket packet) {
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
        if (fields.length != 20) {
            throw new IllegalArgumentException("M3 player-action permit has an invalid field count");
        }
        for (int index = 0; index < HEADER_FIELDS.length; index++) {
            if (!HEADER_FIELDS[index].equals(fields[index])) {
                throw new IllegalArgumentException("M3 player-action permit has an unsupported header");
            }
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
                || maxAgeMillis != 2000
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
                maxAgeMillis);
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
                && direction.equals(other.direction)
                && startPacketSequence == other.startPacketSequence
                && expectedBlock.equals(other.expectedBlock)
                && resultBlock.equals(other.resultBlock)
                && maxAgeMillis == other.maxAgeMillis;
    }

    BlockPos position() {
        return new BlockPos(x, y, z);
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

    private static int parseNonnegativeInt(String value, String field) {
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
