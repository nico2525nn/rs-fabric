package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class M3WorldTimeTransactionTest {
    private static final UUID WORLD = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID EPOCH = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID IDEMPOTENCY = UUID.fromString("00000000-0000-0000-0000-000000000003");

    @Test
    void acceptsTheRustComputedValueOnlyForTheExactActiveTimeBoundary() {
        String encoded = "RSFWT|1|" + WORLD + "|" + EPOCH + "|" + IDEMPOTENCY
                + "|7|minecraft:overworld|game|9223372036854775807|-9223372036854775808";
        M3WorldTimeTransaction transaction = M3WorldTimeTransaction.decode(
                encoded,
                WORLD,
                EPOCH,
                IDEMPOTENCY,
                7,
                "minecraft:overworld",
                M3WorldTimeTransaction.Phase.GAME,
                Long.MAX_VALUE,
                Long.MIN_VALUE);
        assertEquals(Long.MIN_VALUE, transaction.after());
        assertEquals(encoded, M3WorldTimeTransaction.encode(transaction));
    }

    @Test
    void rejectsStaleIdentitySequenceDimensionPhaseAndBeforeValue() {
        String encoded = "RSFWT|1|" + WORLD + "|" + EPOCH + "|" + IDEMPOTENCY
                + "|7|minecraft:overworld|day|6000|6001";
        List<Runnable> invalidInputs = List.of(
                () -> M3WorldTimeTransaction.decode(
                        encoded,
                        UUID.fromString("00000000-0000-0000-0000-000000000004"),
                        EPOCH,
                        IDEMPOTENCY,
                        7,
                        "minecraft:overworld",
                        M3WorldTimeTransaction.Phase.DAY,
                        6000,
                        6001),
                () -> M3WorldTimeTransaction.decode(
                        encoded, WORLD, EPOCH, IDEMPOTENCY, 8, "minecraft:overworld", M3WorldTimeTransaction.Phase.DAY, 6000, 6001),
                () -> M3WorldTimeTransaction.decode(
                        encoded, WORLD, EPOCH, IDEMPOTENCY, 7, "minecraft:the_nether", M3WorldTimeTransaction.Phase.DAY, 6000, 6001),
                () -> M3WorldTimeTransaction.decode(
                        encoded, WORLD, EPOCH, IDEMPOTENCY, 7, "minecraft:overworld", M3WorldTimeTransaction.Phase.GAME, 6000, 6001),
                () -> M3WorldTimeTransaction.decode(
                        encoded, WORLD, EPOCH, IDEMPOTENCY, 7, "minecraft:overworld", M3WorldTimeTransaction.Phase.DAY, 6001, 6002),
                () -> M3WorldTimeTransaction.decode(
                        encoded, WORLD, EPOCH, IDEMPOTENCY, 7, "minecraft:overworld", M3WorldTimeTransaction.Phase.DAY, 6000, 6000));
        for (Runnable invalid : invalidInputs) {
            assertThrows(IllegalArgumentException.class, invalid::run);
        }
    }

    @Test
    void rejectsMalformedAndImpossibleTransitionsBeforeTheLiveWorldIsWritten() {
        String valid = "RSFWT|1|" + WORLD + "|" + EPOCH + "|" + IDEMPOTENCY
                + "|7|minecraft:overworld|day|6000|6001";
        for (String invalid : List.of(
                valid.replace("|6000|6001", "|06000|6001"),
                valid.replace("|6001", "|6002"),
                valid.replace("|day|", "|unsupported|"),
                valid.replace("minecraft:overworld", "Minecraft:overworld"),
                valid + "|extra",
                "RSFWT|1|||||minecraft:overworld|game|0|1")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> M3WorldTimeTransaction.decode(
                            invalid,
                            WORLD,
                            EPOCH,
                            IDEMPOTENCY,
                            7,
                            "minecraft:overworld",
                            M3WorldTimeTransaction.Phase.DAY,
                            6000,
                            6001),
                    invalid);
        }
    }
}
