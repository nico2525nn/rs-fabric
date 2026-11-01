package dev.rsfabric.frontend;

import java.util.List;
import java.util.UUID;

/** Identity-bound zero-operation input and owner map for a Java-owned world tick. */
record M3JavaWorldTickPermit(
        UUID worldId,
        UUID epoch,
        UUID idempotencyKey,
        long sequence,
        int tickCounterBefore,
        M3WorldOwnership worldOwnership) {
    static final int MAX_ENCODED_BYTES = 1024 * 1024;

    static M3JavaWorldTickPermit decode(
            String encoded,
            String expectedWorldId,
            String expectedEpoch,
            String expectedIdempotencyKey,
            long expectedSequence,
            int expectedTickCounterBefore,
            List<String> expectedDimensionIds,
            boolean rustWorldTimeExpected) {
        if (encoded == null || encoded.isEmpty() || expectedSequence <= 0) {
            throw new IllegalArgumentException("M3 Java-world tick permit is missing its payload or sequence");
        }
        if (encoded.length() > MAX_ENCODED_BYTES) {
            throw new IllegalArgumentException("M3 Java-world tick permit exceeds its byte bound");
        }
        int fieldCount = 1;
        for (int index = 0; index < encoded.length(); index++) {
            char current = encoded.charAt(index);
            if (current > 0x7f) {
                throw new IllegalArgumentException("M3 Java-world tick permit is not canonical ASCII");
            }
            if (current == '|' && ++fieldCount > M3WorldOwnership.MAX_PERMIT_FIELDS) {
                throw new IllegalArgumentException("M3 Java-world tick permit exceeds its field-count bound");
            }
        }

        String[] fields = encoded.split("\\|", -1);
        if (fields.length < 13
                || !"RSFT".equals(fields[0])
                || !"5".equals(fields[1])
                || !"763".equals(fields[2])
                || !"0".equals(fields[8])) {
            throw new IllegalArgumentException("M3 Java-world tick permit has an unsupported header or operation count");
        }
        UUID worldId = requireCanonicalUuid(fields[3], "world");
        UUID epoch = requireCanonicalUuid(fields[4], "epoch");
        UUID idempotencyKey = requireCanonicalUuid(fields[6], "idempotency key");
        if (!worldId.toString().equals(expectedWorldId) || !epoch.toString().equals(expectedEpoch)) {
            throw new IllegalArgumentException("M3 Java-world tick permit belongs to another world or epoch");
        }
        if (expectedIdempotencyKey == null || !idempotencyKey.toString().equals(expectedIdempotencyKey)) {
            throw new IllegalArgumentException("M3 Java-world tick permit does not match its active permit");
        }

        long sequence = parsePositiveLong(fields[5], "sequence");
        if (sequence != expectedSequence) {
            throw new IllegalArgumentException("M3 Java-world tick permit sequence does not match its active permit");
        }
        int tickCounterBefore = parseUnsignedInt(fields[7], "tick counter");
        if (tickCounterBefore != expectedTickCounterBefore) {
            throw new IllegalArgumentException("M3 Java-world tick permit counter does not match its active permit");
        }
        int worldCount = parseWorldCount(fields[9]);
        if (fields.length != 10 + (3 * worldCount)) {
            throw new IllegalArgumentException("M3 Java-world tick permit has an invalid owner map length");
        }
        M3WorldOwnership ownership = M3WorldOwnership.decodePermitFields(fields, 10, worldCount);
        ownership.requireExactDimensions(expectedDimensionIds);
        if (rustWorldTimeExpected) {
            ownership.requireRustOverworldTimeDomain();
        } else {
            ownership.requireJavaOwnedDomains();
        }
        return new M3JavaWorldTickPermit(worldId, epoch, idempotencyKey, sequence, tickCounterBefore, ownership);
    }

    private static UUID requireCanonicalUuid(String value, String field) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("M3 Java-world tick permit has a noncanonical " + field);
            }
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("M3 Java-world tick permit has an invalid " + field, error);
        }
    }

    private static long parsePositiveLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0 || !Long.toString(parsed).equals(value)) {
                throw new NumberFormatException("value must be positive and canonical");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 Java-world tick permit has an invalid " + field, error);
        }
    }

    private static int parseUnsignedInt(String value, String field) {
        try {
            int parsed = Integer.parseUnsignedInt(value);
            if (!Integer.toUnsignedString(parsed).equals(value)) {
                throw new NumberFormatException("value is not canonical unsigned decimal");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 Java-world tick permit has an invalid " + field, error);
        }
    }

    private static int parseWorldCount(String value) {
        try {
            int parsed = Integer.parseInt(value);
            if (parsed <= 0
                    || parsed > M3WorldOwnership.MAX_LOADED_WORLDS
                    || !Integer.toString(parsed).equals(value)) {
                throw new NumberFormatException("world count is outside its canonical bound");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 Java-world tick permit has an invalid loaded-world count", error);
        }
    }
}
