package dev.rsfabric.frontend;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.PersistentState;

/** World-owned persistent state used to verify the Phase 8 Rust/Java boundary. */
final class Phase4WorldState extends PersistentState {
    static final String DATA_ID = "rsfabric_phase8_world_state";
    static final String MOD_STATE = "phase8-world-state-probe-v1";
    static final String PROMOTION_TOKEN_PROPERTY = "rsfabric.phase8.promotionToken";

    private static final String SCHEMA_KEY = "schema";
    private static final String SEQUENCE_KEY = "rust_event_sequence";
    private static final String MOD_STATE_KEY = "mod_state";
    private static final int SCHEMA_VERSION = 1;

    private long rustEventSequence;
    private String modState;

    private Phase4WorldState() {
        this(0, expectedModState());
    }

    private Phase4WorldState(long rustEventSequence, String modState) {
        this.rustEventSequence = rustEventSequence;
        this.modState = modState;
    }

    static long writeRustEventSequence(MinecraftServer server, long sequence) {
        if (!server.isOnThread()) {
            throw new IllegalStateException("Phase 8 world state must be accessed on the Minecraft server thread");
        }
        Phase4WorldState state = server.getOverworld()
                .getPersistentStateManager()
                .getOrCreate(Phase4WorldState::fromNbt, Phase4WorldState::new, DATA_ID);
        state.rustEventSequence = sequence;
        state.markDirty();
        return state.rustEventSequence;
    }

    static long readRustEventSequence(MinecraftServer server) {
        if (!server.isOnThread()) {
            throw new IllegalStateException("Phase 8 world state must be accessed on the Minecraft server thread");
        }
        Phase4WorldState state = server.getOverworld()
                .getPersistentStateManager()
                .getOrCreate(Phase4WorldState::fromNbt, Phase4WorldState::new, DATA_ID);
        return state.rustEventSequence;
    }

    static String readModState(MinecraftServer server) {
        if (!server.isOnThread()) {
            throw new IllegalStateException("Phase 8 Mod state must be accessed on the Minecraft server thread");
        }
        Phase4WorldState state = server.getOverworld()
                .getPersistentStateManager()
                .getOrCreate(Phase4WorldState::fromNbt, Phase4WorldState::new, DATA_ID);
        return state.modState;
    }

    static Phase4WorldState fromNbt(NbtCompound nbt) {
        if (!nbt.contains(SCHEMA_KEY, NbtElement.INT_TYPE)
                || nbt.getInt(SCHEMA_KEY) != SCHEMA_VERSION
                || !nbt.contains(SEQUENCE_KEY, NbtElement.LONG_TYPE)
                || !nbt.contains(MOD_STATE_KEY, NbtElement.STRING_TYPE)) {
            throw new IllegalStateException("Phase 8 world state has an unsupported or incomplete schema");
        }
        String modState = nbt.getString(MOD_STATE_KEY);
        if (!expectedModState().equals(modState)) {
            throw new IllegalStateException("Phase 8 world state Mod marker changed: " + modState);
        }
        return new Phase4WorldState(nbt.getLong(SEQUENCE_KEY), modState);
    }

    static String expectedModState() {
        String promotionToken = System.getProperty(PROMOTION_TOKEN_PROPERTY);
        return promotionToken == null ? MOD_STATE : "phase8-promotion:" + promotionToken;
    }

    long rustEventSequence() {
        return rustEventSequence;
    }

    String modState() {
        return modState;
    }

    @Override
    public NbtCompound writeNbt(NbtCompound nbt) {
        nbt.putInt(SCHEMA_KEY, SCHEMA_VERSION);
        nbt.putLong(SEQUENCE_KEY, rustEventSequence);
        nbt.putString(MOD_STATE_KEY, modState);
        return nbt;
    }
}
