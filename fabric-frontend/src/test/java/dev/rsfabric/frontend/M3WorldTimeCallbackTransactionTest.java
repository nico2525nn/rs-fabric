package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;
import org.junit.jupiter.api.Test;

final class M3WorldTimeCallbackTransactionTest {
    @Test
    void preservesTheExactBoundedAuthorityAndSetterIdentity() {
        M3WorldTimeCallbackTransaction transaction = new M3WorldTimeCallbackTransaction(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                UUID.fromString("00000000-0000-0000-0000-000000000003"),
                4,
                1,
                "minecraft:overworld",
                M3WorldTimeCallbackTransaction.CALLBACK_ID,
                M3TickTransactionApplier.WorldTimeField.DAY_TIME,
                7_004,
                -9_223_372_036_854_775_000L);

        assertEquals(transaction, M3WorldTimeCallbackTransaction.decode(transaction.encode()));
    }

    @Test
    void rejectsNoncanonicalOrUnknownTransactionFields() {
        String valid = new M3WorldTimeCallbackTransaction(
                        UUID.fromString("00000000-0000-0000-0000-000000000001"),
                        UUID.fromString("00000000-0000-0000-0000-000000000002"),
                        UUID.fromString("00000000-0000-0000-0000-000000000003"),
                        4,
                        1,
                        "minecraft:overworld",
                        M3WorldTimeCallbackTransaction.CALLBACK_ID,
                        M3TickTransactionApplier.WorldTimeField.DAY_TIME,
                        7_004,
                        7_005)
                .encode();

        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldTimeCallbackTransaction.decode(
                        valid.replace(M3WorldTimeCallbackTransaction.CALLBACK_ID, "rsfabric:unknown")));
        assertThrows(IllegalArgumentException.class, () -> M3WorldTimeCallbackTransaction.decode(valid.replace("|day|", "|unknown|")));
        assertThrows(IllegalArgumentException.class, () -> M3WorldTimeCallbackTransaction.decode(valid.replace("|7004|7005", "|07004|7005")));
        assertThrows(IllegalArgumentException.class, () -> M3WorldTimeCallbackTransaction.decode(valid.replace("minecraft:overworld", "Minecraft:overworld")));
        assertThrows(IllegalArgumentException.class, () -> M3WorldTimeCallbackTransaction.decode(valid + "|extra"));
    }
}
