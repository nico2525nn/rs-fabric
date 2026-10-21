package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.UUID;

import net.minecraft.nbt.NbtCompound;
import org.junit.jupiter.api.Test;

final class M3WorldCommitPersistentStateTest {
    private static M3WorldCommitPersistentState.Snapshot snapshot() {
        return M3WorldCommitPersistentState.Snapshot.create(
                UUID.fromString("00000000-0000-0000-0000-000000000001"),
                UUID.fromString("00000000-0000-0000-0000-000000000002"),
                UUID.fromString("00000000-0000-0000-0000-000000000003"),
                4,
                19,
                "minecraft:overworld",
                -16,
                72,
                32,
                "minecraft:glass",
                519,
                "minecraft:gold_block",
                2091);
    }

    @Test
    void persistentStateRoundTripsTheCanonicalChecksummedReceipt() {
        M3WorldCommitPersistentState.Snapshot expected = snapshot();
        M3WorldCommitPersistentState loaded = M3WorldCommitPersistentState.fromNbt(nbt(expected.encode()));
        NbtCompound serialized = loaded.writeNbt(new NbtCompound());

        assertEquals(expected.encode(), serialized.getString("receipt"));
        assertEquals(expected, M3WorldCommitPersistentState.decodeSnapshot(serialized.getString("receipt")));
    }

    @Test
    void persistentStateRejectsChangedPayloadChecksumAndUnknownSchema() {
        String encoded = snapshot().encode();
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(encoded.replace("|19|", "|20|")));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(encoded + "|extra"));

        NbtCompound unknownSchema = nbt(encoded);
        unknownSchema.putInt("schema", 2);
        assertThrows(IllegalStateException.class, () -> M3WorldCommitPersistentState.fromNbt(unknownSchema));
    }

    @Test
    void persistentStateRejectsMalformedIdentityBoundsAndIncompleteNbt() {
        String encoded = snapshot().encode();
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(encoded.replace(
                        "00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000000")));
        assertThrows(
                IllegalArgumentException.class,
                () -> M3WorldCommitPersistentState.decodeSnapshot(
                        "x".repeat(4097)));
        assertThrows(
                IllegalStateException.class,
                () -> M3WorldCommitPersistentState.fromNbt(new NbtCompound()));
    }

    private static NbtCompound nbt(String receipt) {
        NbtCompound nbt = new NbtCompound();
        nbt.putInt("schema", 1);
        nbt.putString("receipt", receipt);
        return nbt;
    }
}
