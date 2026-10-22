package dev.rsfabric.frontend.mixin;

import dev.rsfabric.frontend.M3TickTransactionApplier;
import dev.rsfabric.frontend.M3UnsafeWorldSaveGuard;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ProgressListener;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.BooleanSupplier;

/** Applies the opt-in M3 transaction after START_SERVER_TICK at the live world-tick boundary. */
@Mixin(ServerWorld.class)
public abstract class ServerWorldTickGateMixin {
    @Inject(
            method = "save(Lnet/minecraft/util/ProgressListener;ZZ)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$recordSaveForReplayAfterM3Acknowledgement(
            ProgressListener progressListener,
            boolean flush,
            boolean savingDisabled,
            CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        MinecraftServer server = world.getServer();
        M3WorldTimeSaveFence.SaveDecision timeSaveDecision = M3WorldTimeSaveFence.beforeWorldSave(server);
        if (timeSaveDecision != M3WorldTimeSaveFence.SaveDecision.ALLOW) {
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_TIME_WORLD_SAVE_%s sequence=%d dimension=%s%n",
                    timeSaveDecision == M3WorldTimeSaveFence.SaveDecision.QUARANTINE
                            ? "QUARANTINED"
                            : "DEFERRED",
                    M3WorldTimeSaveFence.pendingSequence(server),
                    world.getRegistryKey().getValue());
            callbackInfo.cancel();
            return;
        }
        M3UnsafeWorldSaveGuard.beginWorldChunkSavePass(server, world, savingDisabled);
        if (!M3UnsafeWorldSaveGuard.shouldDeferWorldSaveReplay(server, world)) {
            return;
        }
        M3UnsafeWorldSaveGuard.deferWorldSaveUntilAcknowledgement(server, world);
        if (M3UnsafeWorldSaveGuard.shouldReportWorldSaveDeferred(server, world)) {
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_SAVE_DEFERRED reason=rust-tick-unacknowledged dimension=%s%n",
                    world.getRegistryKey().getValue());
        }
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$applyM3TransactionAtWorldTick(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        ServerWorld world = (ServerWorld) (Object) this;
        if (M3TickTransactionApplier.applyAtWorldTick(world)) {
            return;
        }
        MinecraftServer server = world.getServer();
        System.err.printf(
                "RS_FABRIC_M3_TICK_STOPPED reason=world-phase-rejected dimension=%s%n",
                world.getRegistryKey().getValue());
        if (server != null) {
            server.stop(false);
        }
        callbackInfo.cancel();
    }
}
