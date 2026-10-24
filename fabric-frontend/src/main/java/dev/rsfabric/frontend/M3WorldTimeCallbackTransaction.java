package dev.rsfabric.frontend;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** One bounded Rust authorization for a Java scheduled-event world-time setter. */
record M3WorldTimeCallbackTransaction(
        UUID worldId,
        UUID epoch,
        UUID idempotencyKey,
        long sequence,
        long operationSequence,
        String dimension,
        String callbackId,
        M3TickTransactionApplier.WorldTimeField field,
        long before,
        long after) {
    private static final int MAX_ENCODED_BYTES = 1024;
    static final String CALLBACK_ID = "rsfabric:m3-world-time-callback-write";

    M3WorldTimeCallbackTransaction {
        if (worldId == null
                || worldId.equals(new UUID(0, 0))
                || epoch == null
                || epoch.equals(new UUID(0, 0))
                || idempotencyKey == null
                || idempotencyKey.equals(new UUID(0, 0))
                || sequence <= 0
                || operationSequence <= 0
                || dimension == null
                || dimension.getBytes(StandardCharsets.US_ASCII).length > 256
                || !dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || !CALLBACK_ID.equals(callbackId)
                || field == null) {
            throw new IllegalArgumentException("M3 world-time callback transaction has invalid fields");
        }
    }

    static M3WorldTimeCallbackTransaction decode(String encoded) {
        if (encoded == null
                || encoded.length() > MAX_ENCODED_BYTES
                || !StandardCharsets.US_ASCII.newEncoder().canEncode(encoded)) {
            throw new IllegalArgumentException("M3 world-time callback transaction exceeds its bound or is non-ASCII");
        }
        String[] fields = encoded.split("\\|", -1);
        if (fields.length != 12 || !"RSFWC".equals(fields[0]) || !"2".equals(fields[1])) {
            throw new IllegalArgumentException("M3 world-time callback transaction has an unsupported header");
        }
        M3WorldTimeCallbackTransaction transaction = new M3WorldTimeCallbackTransaction(
                canonicalUuid(fields[2], "world ID"),
                canonicalUuid(fields[3], "epoch"),
                canonicalUuid(fields[4], "idempotency key"),
                canonicalPositiveLong(fields[5], "tick sequence"),
                canonicalPositiveLong(fields[6], "operation sequence"),
                fields[7],
                fields[8],
                parseField(fields[9]),
                canonicalLong(fields[10], "before value"),
                canonicalLong(fields[11], "after value"));
        if (!transaction.encode().equals(encoded)) {
            throw new IllegalArgumentException("M3 world-time callback transaction is not canonical");
        }
        return transaction;
    }

    String encode() {
        return "RSFWC|2|%s|%s|%s|%d|%d|%s|%s|%s|%d|%d".formatted(
                worldId,
                epoch,
                idempotencyKey,
                sequence,
                operationSequence,
                dimension,
                callbackId,
                field == M3TickTransactionApplier.WorldTimeField.GAME_TIME ? "game" : "day",
                before,
                after);
    }

    private static UUID canonicalUuid(String value, String name) {
        try {
            UUID parsed = UUID.fromString(value);
            if (parsed.equals(new UUID(0, 0)) || !parsed.toString().equals(value)) {
                throw new IllegalArgumentException("M3 world-time callback transaction " + name + " is not canonical");
            }
            return parsed;
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("M3 world-time callback transaction " + name + " is invalid", error);
        }
    }

    private static long canonicalPositiveLong(String value, String name) {
        long parsed = canonicalLong(value, name);
        if (parsed <= 0) {
            throw new IllegalArgumentException("M3 world-time callback transaction " + name + " must be positive");
        }
        return parsed;
    }

    private static long canonicalLong(String value, String name) {
        try {
            long parsed = Long.parseLong(value);
            if (!Long.toString(parsed).equals(value)) {
                throw new IllegalArgumentException("M3 world-time callback transaction " + name + " is not canonical");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 world-time callback transaction " + name + " is invalid", error);
        }
    }

    private static M3TickTransactionApplier.WorldTimeField parseField(String value) {
        return switch (value) {
            case "game" -> M3TickTransactionApplier.WorldTimeField.GAME_TIME;
            case "day" -> M3TickTransactionApplier.WorldTimeField.DAY_TIME;
            default -> throw new IllegalArgumentException("M3 world-time callback transaction has an unknown field");
        };
    }
}
