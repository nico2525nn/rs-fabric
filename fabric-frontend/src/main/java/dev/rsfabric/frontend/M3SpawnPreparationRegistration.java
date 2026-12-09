package dev.rsfabric.frontend;

/**
 * Decides when the overworld tracked-cell state is registered before spawn worldgen.
 *
 * <p>The LOAD listener exists only in the M3 tick-gated mode, so every other mode never touches the state.
 * Within that mode only the overworld registers, because the participant file it protects is the overworld's.
 */
final class M3SpawnPreparationRegistration {
    private M3SpawnPreparationRegistration() {}

    static boolean registersAtLoad(boolean tickGate) {
        return tickGate;
    }

    static boolean isOverworldLoad(String dimension) {
        return M3WorldDimension.OVERWORLD.equals(dimension);
    }
}
