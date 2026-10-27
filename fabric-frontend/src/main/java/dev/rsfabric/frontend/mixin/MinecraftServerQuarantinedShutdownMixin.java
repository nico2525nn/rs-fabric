package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import dev.rsfabric.frontend.Phase4EventProbeMod;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.world.level.storage.LevelStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.file.Files;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Skips persistence for a rejected M3 startup, then lets vanilla close it normally. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerQuarantinedShutdownMixin {
    private static final String SESSION_REACQUISITION_PROBE_PROPERTY =
            "rsfabric.m3.rejectedStartupSessionReacquisitionProbe";

    @Shadow @Final protected LevelStorage.Session session;

    @Redirect(
            method = "shutdown()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/PlayerManager;saveAllPlayerData()V"),
            require = 1,
            expect = 1)
    private void rsfabric$skipRejectedStartupPlayerSave(PlayerManager playerManager) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            System.err.println("RS_FABRIC_M3_STARTUP_REJECTED_PLAYER_SAVE_SKIPPED "
                    + startupWorldLoadState(server));
            return;
        }
        playerManager.saveAllPlayerData();
    }

    @Redirect(
            method = "shutdown()V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/MinecraftServer;save(ZZZ)Z"),
            require = 1,
            expect = 1)
    private boolean rsfabric$skipRejectedStartupWorldSave(
            MinecraftServer server, boolean suppressLogs, boolean flush, boolean force) {
        if (M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            System.err.println("RS_FABRIC_M3_STARTUP_REJECTED_WORLD_SAVE_SKIPPED "
                    + startupWorldLoadState(server));
            return false;
        }
        return server.save(suppressLogs, flush, force);
    }

    @Redirect(
            method = "shutdown()V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/stream/Stream;anyMatch(Ljava/util/function/Predicate;)Z"),
            require = 1,
            expect = 1)
    private boolean rsfabric$skipRejectedStartupChunkDrain(
            Stream<ServerWorld> worlds, Predicate<? super ServerWorld> shouldDelayShutdown) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            System.err.println("RS_FABRIC_M3_STARTUP_REJECTED_CHUNK_DRAIN_SKIPPED "
                    + startupWorldLoadState(server));
            return false;
        }
        return M3WorldTimeSaveFence.shouldDelayShutdownForPendingChunks(
                server,
                () -> worlds.anyMatch(shouldDelayShutdown));
    }

    @Inject(method = "shutdown()V", at = @At("RETURN"), require = 1, expect = 1)
    private void rsfabric$verifyRejectedStartupAfterVanillaCleanup(CallbackInfo callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (!M3WorldCommitPersistentState.isRejectedStartupServer(server)) {
            return;
        }
        boolean stopCallbackComplete =
                M3WorldCommitPersistentState.rejectedStartupVanillaShutdownReturned(server);
        if (!stopCallbackComplete) {
            System.err.println(
                    "RS_FABRIC_M3_STARTUP_REJECTED_STOP_CALLBACK_DEFERRED until_fabric_server_stopped=true");
        }
        if (Boolean.getBoolean(SESSION_REACQUISITION_PROBE_PROPERTY)) {
            rsfabric$verifyRejectedStartupSessionWasReleased(server);
        }
        System.err.println(
                "RS_FABRIC_M3_STARTUP_REJECTED_SHUTDOWN worlds_unloaded=true world_saves_skipped=true "
                        + "vanilla_cleanup_completed=true session_closed=true stop_callback_complete="
                        + stopCallbackComplete);
        if (stopCallbackComplete) {
            Phase4EventProbeMod.finishRejectedStartupLifecycle(server);
        }
    }

    private void rsfabric$verifyRejectedStartupSessionWasReleased(MinecraftServer server) {
        try {
            var worldDirectory = session.getDirectory(WorldSavePath.ROOT).toAbsolutePath().normalize();
            LevelStorage storage = LevelStorage.create(worldDirectory.getParent());
            try (LevelStorage.Session reacquired = storage.createSession(session.getDirectoryName())) {
                var reacquiredWorldDirectory =
                        reacquired.getDirectory(WorldSavePath.ROOT).toAbsolutePath().normalize();
                if (!Files.isSameFile(reacquiredWorldDirectory, worldDirectory)) {
                    throw new IllegalStateException(
                            "reacquired M3 startup session points at a different world: "
                                    + reacquiredWorldDirectory + " != " + worldDirectory);
                }
                System.out.println(
                        "RS_FABRIC_M3_REJECTED_STARTUP_SESSION_REACQUIRED same_jvm=true same_world=true "
                                + "previous_session_closed=true");
            }
        } catch (Exception error) {
            throw new IllegalStateException(
                    "vanilla rejected-startup shutdown did not release the world session lock", error);
        }
    }

    private static String startupWorldLoadState(MinecraftServer server) {
        boolean worldLoaded = M3WorldCommitPersistentState.rejectedStartupWorldWasLoaded(server);
        return "unloaded_world=" + !worldLoaded + " world_loaded=" + worldLoaded;
    }
}
