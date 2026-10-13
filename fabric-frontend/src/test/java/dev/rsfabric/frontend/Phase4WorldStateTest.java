package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import net.minecraft.nbt.NbtCompound;
import org.junit.jupiter.api.Test;

final class Phase4WorldStateTest {
    @Test
    void writeNbtAndFromNbtRoundTripTheRustSequenceAndModMarker() {
        NbtCompound saved = new NbtCompound();
        saved.putInt("schema", 1);
        saved.putLong("rust_event_sequence", 40);
        saved.putString("mod_state", Phase4WorldState.MOD_STATE);

        Phase4WorldState loaded = Phase4WorldState.fromNbt(saved);
        NbtCompound serialized = loaded.writeNbt(new NbtCompound());
        Phase4WorldState restored = Phase4WorldState.fromNbt(serialized);

        assertEquals(40, restored.rustEventSequence());
        assertEquals(Phase4WorldState.MOD_STATE, restored.modState());
        assertEquals(1, serialized.getInt("schema"));
        assertEquals(40, serialized.getLong("rust_event_sequence"));
        assertEquals(Phase4WorldState.MOD_STATE, serialized.getString("mod_state"));
    }

    @Test
    void rejectsUnknownSchemaAndModStateInsteadOfSilentlyAdoptingIt() {
        NbtCompound unknownSchema = validState();
        unknownSchema.putInt("schema", 2);
        assertThrows(IllegalStateException.class, () -> Phase4WorldState.fromNbt(unknownSchema));

        NbtCompound unknownModState = validState();
        unknownModState.putString("mod_state", "foreign-state");
        assertThrows(IllegalStateException.class, () -> Phase4WorldState.fromNbt(unknownModState));
    }

    @Test
    void rejectsIncompleteState() {
        assertThrows(IllegalStateException.class, () -> Phase4WorldState.fromNbt(new NbtCompound()));
    }

    private static NbtCompound validState() {
        NbtCompound nbt = new NbtCompound();
        nbt.putInt("schema", 1);
        nbt.putLong("rust_event_sequence", 40);
        nbt.putString("mod_state", Phase4WorldState.MOD_STATE);
        return nbt;
    }
}
