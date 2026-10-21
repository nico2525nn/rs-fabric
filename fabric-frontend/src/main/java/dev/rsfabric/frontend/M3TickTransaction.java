package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import net.minecraft.util.math.BlockPos;

/** Strict decoder for the bounded, versioned M3 fixture transaction. */
record M3TickTransaction(
        UUID worldId,
        UUID epoch,
        UUID idempotencyKey,
        long sequence,
        long revision,
        int tickCounterBefore,
        String dimension,
        int x,
        int y,
        int z,
        String blockId) {
    static final int MAX_ENCODED_BYTES = 1024 * 1024;
    private static final String[] HEADER_FIELDS = {
        "RSFT", "4", "763"
    };

    static M3TickTransaction decode(
            String encoded,
            String expectedWorldId,
            String expectedEpoch,
            String expectedIdempotencyKey,
            long expectedSequence,
            int expectedTickCounterBefore,
            BlockPos expectedMarkerPosition) {
        if (encoded == null || encoded.isEmpty() || expectedSequence <= 0 || expectedMarkerPosition == null) {
            throw new IllegalArgumentException("M3 transaction is missing its payload or sequence");
        }
        if (encoded.length() > MAX_ENCODED_BYTES
                || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_ENCODED_BYTES) {
            throw new IllegalArgumentException("M3 transaction exceeds its byte bound");
        }
        for (int index = 0; index < encoded.length(); index++) {
            if (encoded.charAt(index) > 0x7f) {
                throw new IllegalArgumentException("M3 transaction is not canonical ASCII");
            }
        }

        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 16) {
            throw new IllegalArgumentException("M3 transaction has an invalid field count");
        }
        for (int index = 0; index < HEADER_FIELDS.length; index++) {
            if (!HEADER_FIELDS[index].equals(fields[index])) {
                throw new IllegalArgumentException("M3 transaction has an unsupported header");
            }
        }
        UUID worldId = requireCanonicalUuid(fields[3]);
        UUID epoch = requireCanonicalUuid(fields[4]);
        UUID idempotencyKey = requireCanonicalUuid(fields[6]);
        if (expectedIdempotencyKey == null
                || !idempotencyKey.toString().equals(expectedIdempotencyKey)) {
            throw new IllegalArgumentException("M3 transaction idempotency key does not match its active permit");
        }
        if (!worldId.toString().equals(expectedWorldId) || !epoch.toString().equals(expectedEpoch)) {
            throw new IllegalArgumentException("M3 transaction belongs to another world authority or tick epoch");
        }

        long sequence = parseLong(fields[5], "sequence");
        if (sequence != expectedSequence) {
            throw new IllegalArgumentException("M3 transaction sequence does not match its permit");
        }
        long revision = parseLong(fields[15], "revision");
        if (revision != sequence) {
            throw new IllegalArgumentException("M3 marker fixture revision does not match its sequence");
        }
        int tickCounterBefore = parseUnsignedInt(fields[7], "tick counter");
        if (tickCounterBefore != expectedTickCounterBefore) {
            throw new IllegalArgumentException("M3 transaction tick counter does not match its permit");
        }
        int x = parseCanonicalInt(fields[11], "x");
        int y = parseCanonicalInt(fields[12], "y");
        int z = parseCanonicalInt(fields[13], "z");
        BlockPos transactionPosition = new BlockPos(x, y, z);
        if (!"1".equals(fields[8])
                || !"SET_BLOCK".equals(fields[9])
                || !"minecraft:overworld".equals(fields[10])
                || !expectedMarkerPosition.equals(transactionPosition)) {
            throw new IllegalArgumentException("M3 fixture transaction contains an unsupported operation");
        }
        String expectedBlock = (sequence & 1L) == 1L ? "minecraft:gold_block" : "minecraft:iron_block";
        if (!expectedBlock.equals(fields[14])) {
            throw new IllegalArgumentException("M3 fixture transaction block does not match its sequence");
        }
        return new M3TickTransaction(
                worldId,
                epoch,
                idempotencyKey,
                sequence,
                revision,
                tickCounterBefore,
                fields[10],
                x,
                y,
                z,
                fields[14]);
    }

    BlockPos position() {
        return new BlockPos(x, y, z);
    }

    private static UUID requireCanonicalUuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("M3 transaction UUID is not canonical");
            }
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("M3 transaction contains an invalid UUID", error);
        }
    }

    private static long parseLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0) {
                throw new NumberFormatException("value must be positive");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 transaction has an invalid " + field, error);
        }
    }

    private static int parseUnsignedInt(String value, String field) {
        try {
            return Integer.parseUnsignedInt(value);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 transaction has an invalid " + field, error);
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
            throw new IllegalArgumentException("M3 transaction has an invalid " + field + " coordinate", error);
        }
    }
}
