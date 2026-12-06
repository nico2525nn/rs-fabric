package dev.rsfabric.m3ticktrace;

import java.nio.file.Files;
import java.nio.file.Path;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Registers the M3 tick-callback trace only when the server directory holds the enable file.
 * The file lives in the disposable live fixture, so the pinned RS-Fabric frontend stays byte-identical.
 */
public final class M3TickTraceMod implements ModInitializer {
    @Override
    public void onInitialize() {
        Path gameDirectory = FabricLoader.getInstance().getGameDir();
        boolean enabled = Files.isRegularFile(gameDirectory.resolve(M3TickTrace.ENABLE_FILE));
        boolean scenario = Files.isRegularFile(gameDirectory.resolve(M3TickTrace.SCENARIO_FILE));
        M3TickTrace.configure(enabled, scenario);
        if (!enabled) {
            return;
        }
        ServerTickEvents.START_SERVER_TICK.register(M3TickTrace::startServerTick);
        ServerTickEvents.END_SERVER_TICK.register(M3TickTrace::endServerTick);
        ServerTickEvents.START_WORLD_TICK.register(M3TickTrace::startWorldTick);
        ServerTickEvents.END_WORLD_TICK.register(M3TickTrace::endWorldTick);
        ServerChunkEvents.CHUNK_LOAD.register(M3TickTrace::chunkLoaded);
        ServerChunkEvents.CHUNK_UNLOAD.register(M3TickTrace::chunkUnloaded);
        ServerEntityEvents.ENTITY_LOAD.register(M3TickTrace::entityLoaded);
        ServerEntityEvents.ENTITY_UNLOAD.register(M3TickTrace::entityUnloaded);
        ServerPlayConnectionEvents.JOIN.register(
                (handler, sender, server) -> M3TickTrace.playerJoined(handler.player));
        ServerPlayConnectionEvents.DISCONNECT.register(
                (handler, server) -> M3TickTrace.playerDisconnected(handler.player));
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register(M3TickTrace::playerChangedWorld);
        System.out.println("RS_FABRIC_M3_TICK_TRACE_REGISTERED");
    }
}
