package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Strict decoder for the bounded, versioned M3 fixture transaction. */
record M3TickTransaction(
        long sequence,
        int tickCounterBefore,
        String dimension,
        int x,
        int y,
        int z,
        String blockId) {
    static final int MAX_ENCODED_BYTES = 1024 * 1024;
    private static final String[] HEADER_FIELDS = {
        "RSFT", "2", "763"
    };

    static M3TickTransaction decode(String encoded, long expectedSequence, int expectedTickCounterBefore) {
        if (encoded == null || encoded.isEmpty() || expectedSequence <= 0) {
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
        if (fields.length != 15) {
            throw new IllegalArgumentException("M3 transaction has an invalid field count");
        }
        for (int index = 0; index < HEADER_FIELDS.length; index++) {
            if (!HEADER_FIELDS[index].equals(fields[index])) {
                throw new IllegalArgumentException("M3 transaction has an unsupported header");
            }
        }
        requireCanonicalUuid(fields[3]);
        requireCanonicalUuid(fields[4]);
        requireCanonicalUuid(fields[6]);

        long sequence = parseLong(fields[5], "sequence");
        if (sequence != expectedSequence) {
            throw new IllegalArgumentException("M3 transaction sequence does not match its permit");
        }
        int tickCounterBefore = parseUnsignedInt(fields[7], "tick counter");
        if (tickCounterBefore != expectedTickCounterBefore) {
            throw new IllegalArgumentException("M3 transaction tick counter does not match its permit");
        }
        if (!"1".equals(fields[8])
                || !"SET_BLOCK".equals(fields[9])
                || !"minecraft:overworld".equals(fields[10])
                || !"0".equals(fields[11])
                || !"80".equals(fields[12])
                || !"0".equals(fields[13])) {
            throw new IllegalArgumentException("M3 fixture transaction contains an unsupported operation");
        }
        String expectedBlock = (sequence & 1L) == 1L ? "minecraft:gold_block" : "minecraft:iron_block";
        if (!expectedBlock.equals(fields[14])) {
            throw new IllegalArgumentException("M3 fixture transaction block does not match its sequence");
        }
        return new M3TickTransaction(
                sequence,
                tickCounterBefore,
                fields[10],
                0,
                80,
                0,
                fields[14]);
    }

    private static void requireCanonicalUuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("M3 transaction UUID is not canonical");
            }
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
}
