package dev.rsfabric.frontend;

import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;

/**
 * Decides when the overworld tracked-cell state is registered before spawn worldgen.
 *
 * <p>The LOAD listener exists only in the M3 tick-gated mode, so every other mode never touches the state.
 * Within that mode only the overworld registers, because the participant file it protects is the overworld's.
 */
final class M3SpawnPreparationRegistration {
    private M3SpawnPreparationRegistration() {}

    /** Receives a world load. The mod adapts Fabric's LOAD event to this, so the registration is testable. */
    @FunctionalInterface
    interface WorldLoadListener {
        void onWorldLoad(MinecraftServer server, String dimension);
    }

    static boolean registersAtLoad(boolean tickGate) {
        return tickGate;
    }

    static boolean isOverworldLoad(String dimension) {
        return M3WorldDimension.OVERWORLD.equals(dimension);
    }

    /**
     * Registers the overworld's state on the world LOAD event, and only in the tick-gated mode. The event registrar
     * receives the listener; the mod passes {@code ServerWorldEvents.LOAD.register}, adapted to the listener.
     */
    static void registerLoadListener(
            boolean tickGate,
            Consumer<WorldLoadListener> eventRegistrar,
            Consumer<MinecraftServer> stateRegistrar) {
        if (!registersAtLoad(tickGate)) {
            return;
        }
        eventRegistrar.accept((server, dimension) -> {
            if (isOverworldLoad(dimension)) {
                stateRegistrar.accept(server);
            }
        });
    }
}
