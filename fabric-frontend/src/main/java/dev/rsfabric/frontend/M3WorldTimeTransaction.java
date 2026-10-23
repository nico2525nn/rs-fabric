package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Strict bounded decoder for one Rust-computed value at the pinned world-time boundary. */
record M3WorldTimeTransaction(
        UUID worldId,
        UUID epoch,
        UUID idempotencyKey,
        long sequence,
        String dimension,
        Phase phase,
        long before,
        long after) {
    private static final int MAX_ENCODED_BYTES = 1024;
    private static final String[] HEADER = {"RSFWT", "1"};

    enum Phase {
        GAME("game"),
        DAY("day"),
        SKIPPED("skip");

        private final String value;

        Phase(String value) {
            this.value = value;
        }

        String wireValue() {
            return value;
        }

        static Phase parse(String value) {
            for (Phase phase : values()) {
                if (phase.value.equals(value)) {
                    return phase;
                }
            }
            throw new IllegalArgumentException("M3 world-time transaction has an unknown phase");
        }
    }

    M3WorldTimeTransaction {
        if (worldId == null
                || epoch == null
                || idempotencyKey == null
                || worldId.equals(new UUID(0, 0))
                || epoch.equals(new UUID(0, 0))
                || idempotencyKey.equals(new UUID(0, 0))
                || sequence <= 0
                || dimension == null
                || phase == null) {
            throw new IllegalArgumentException("M3 world-time transaction has an invalid identity");
        }
        M3WorldOwnership.requireDimensionId(dimension);
        boolean validTransition = switch (phase) {
            case GAME -> after == before + 1;
            case DAY -> after == before || after == before + 1;
            case SKIPPED -> after == before;
        };
        if (!validTransition) {
            throw new IllegalArgumentException("M3 world-time transaction violates its transition rule");
        }
    }

    static M3WorldTimeTransaction decode(
            String encoded,
            UUID expectedWorld,
            UUID expectedEpoch,
            UUID expectedIdempotencyKey,
            long expectedSequence,
            String expectedDimension,
            Phase expectedPhase,
            long expectedBefore,
            long expectedAfter) {
        if (expectedWorld == null
                || expectedEpoch == null
                || expectedIdempotencyKey == null
                || expectedSequence <= 0
                || expectedDimension == null
                || expectedPhase == null) {
            throw new IllegalArgumentException("M3 world-time transaction expectation is incomplete");
        }
        if (encoded == null
                || encoded.getBytes(StandardCharsets.UTF_8).length > MAX_ENCODED_BYTES
                || encoded.length() > MAX_ENCODED_BYTES
                || encoded.chars().anyMatch(value -> value > 0x7f)) {
            throw new IllegalArgumentException("M3 world-time transaction is oversized or non-ASCII");
        }
        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 10
                || !HEADER[0].equals(fields[0])
                || !HEADER[1].equals(fields[1])) {
            throw new IllegalArgumentException("M3 world-time transaction has an unsupported header or field count");
        }
        UUID worldId = canonicalUuid(fields[2]);
        UUID epoch = canonicalUuid(fields[3]);
        UUID idempotencyKey = canonicalUuid(fields[4]);
        long sequence = positiveLong(fields[5], "sequence");
        Phase phase = Phase.parse(fields[7]);
        long before = canonicalLong(fields[8], "before value");
        long after = canonicalLong(fields[9], "after value");
        M3WorldTimeTransaction transaction = new M3WorldTimeTransaction(
                worldId, epoch, idempotencyKey, sequence, fields[6], phase, before, after);
        if (!worldId.equals(expectedWorld)
                || !epoch.equals(expectedEpoch)
                || !idempotencyKey.equals(expectedIdempotencyKey)
                || sequence != expectedSequence
                || !transaction.dimension().equals(expectedDimension)
                || phase != expectedPhase
                || before != expectedBefore
                || after != expectedAfter
                || !encode(transaction).equals(encoded)) {
            throw new IllegalArgumentException("M3 world-time transaction does not match its active owner permit");
        }
        return transaction;
    }

    static String encode(M3WorldTimeTransaction transaction) {
        return "RSFWT|1|" + transaction.worldId() + "|" + transaction.epoch() + "|"
                + transaction.idempotencyKey() + "|" + transaction.sequence() + "|"
                + transaction.dimension() + "|" + transaction.phase().value + "|"
                + transaction.before() + "|" + transaction.after();
    }

    private static UUID canonicalUuid(String value) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("M3 world-time transaction UUID is not canonical");
            }
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("M3 world-time transaction has an invalid UUID", error);
        }
    }

    private static long positiveLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0 || !Long.toString(parsed).equals(value)) {
                throw new NumberFormatException("value is not canonical and positive");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 world-time transaction has an invalid " + field, error);
        }
    }

    private static long canonicalLong(String value, String field) {
        try {
            long parsed = Long.parseLong(value);
            if (!Long.toString(parsed).equals(value)) {
                throw new NumberFormatException("value is not canonical");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 world-time transaction has an invalid " + field, error);
        }
    }
}
