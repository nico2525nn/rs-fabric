package dev.rsfabric.frontend.mixin;

import dev.rsfabric.bridge.M3RuntimeProfileAdmission;
import dev.rsfabric.frontend.M3AcknowledgedTickPostCommit;
import dev.rsfabric.frontend.M3ChunkSerializerFailureProbe;
import dev.rsfabric.frontend.M3ChunkSerializerQueuedCrashProbe;
import dev.rsfabric.frontend.M3ChunkSerializerRegionWriteCrashProbe;
import dev.rsfabric.frontend.M3DeferredChunkUnloads;
import dev.rsfabric.frontend.M3PlayerSessionBridge;
import dev.rsfabric.frontend.M3SaveTimingProbeContext;
import dev.rsfabric.frontend.M3PlayerManagerSaveInvoker;
import dev.rsfabric.frontend.M3PlayerManagerRemoveInvoker;
import dev.rsfabric.frontend.M3TickTransactionApplier;
import dev.rsfabric.frontend.M3UnsafeWorldSaveGuard;
import dev.rsfabric.frontend.M3WorldCommitPersistentState;
import dev.rsfabric.frontend.M3WorldTimeSaveFence;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Opt-in M3 fixture gate; its priority places RETURN acknowledgement after Fabric's
 * END_SERVER_TICK tail callback, and the mixin plugin excludes it from ordinary launches.
 */
@Mixin(value = MinecraftServer.class, priority = 1001)
public abstract class MinecraftServerTickGateMixin {
    @Unique
    private static final String rsfabric$m3BridgeClass = "dev.rsfabric.bridge.Phase4NativeEventBridge";

    @Shadow
    private int ticks;

    @Shadow
    public abstract void stop(boolean waitForServer);

    @Unique
    private long rsfabric$m3TickSequence;

    @Unique
    private long rsfabric$m3ServerSaveStartedNanos;

    @Unique
    private boolean rsfabric$m3ServerSaveTimingActive;

    @Unique
    private long rsfabric$m3ServerSaveAllStartedNanos;

    @Unique
    private boolean rsfabric$m3ServerSaveAllTimingActive;

    @Unique
    private M3SaveTimingProbeContext.Correlation rsfabric$m3ServerSaveCorrelation =
            M3SaveTimingProbeContext.Correlation.NONE;

    @Unique
    private M3SaveTimingProbeContext.Correlation rsfabric$m3ServerSaveAllCorrelation =
            M3SaveTimingProbeContext.Correlation.NONE;

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$admitM3Tick(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (M3WorldCommitPersistentState.shouldDeferM3TickForDurableCommitIo(server)) {
            M3PlayerSessionBridge.serviceKeepAliveWhileWorldTickDeferred(server);
            callbackInfo.cancel();
            return;
        }
        final String loadedWorldSnapshot;
        try {
            loadedWorldSnapshot = M3TickTransactionApplier.loadedWorldSnapshot(server);
        } catch (RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_OWNER_MAP_CAPTURE_FAILED error=%s%n",
                    error.getClass().getName());
            rsfabric$stopAndCancelM3Tick(callbackInfo, "loaded-world-snapshot-invalid");
            return;
        }
        Object requested = rsfabric$invokeBridge(
                "requestM3Tick",
                new Class<?>[] {Object.class, int.class, String.class, String.class},
                this,
                ticks,
                loadedWorldSnapshot,
                M3RuntimeProfileAdmission.currentTimeTransformEvidence());
        long sequence = requested instanceof Long value ? value : 0;
        Object begun = sequence > 0
                ? rsfabric$invokeBridge("beginM3Tick", new Class<?>[] {Object.class, long.class}, this, sequence)
                : null;
        if (sequence <= 0 || !Boolean.TRUE.equals(begun)) {
            rsfabric$stopAndCancelM3Tick(callbackInfo, sequence <= 0 ? "permit-denied" : "permit-invalid");
            return;
        }
        Object requestedTransaction = rsfabric$invokeBridge(
                "takeM3TickTransaction", new Class<?>[] {Object.class, long.class}, this, sequence);
        if (!(requestedTransaction instanceof String encodedTransaction)
                || !M3TickTransactionApplier.stage(
                        (MinecraftServer) (Object) this, encodedTransaction, sequence, ticks)) {
            rsfabric$stopAndCancelM3Tick(callbackInfo, "transaction-rejected");
            return;
        }
        rsfabric$m3TickSequence = sequence;
        if (!M3PlayerSessionBridge.serverTick(server)) {
            // The permit has been consumed and its transaction is staged. The
            // player bridge closes its failed connection before returning, but
            // cancelling here would leave the admitted tick without its normal
            // Fabric world phase. Stop after that phase so the RETURN injection
            // can acknowledge only the world state that was actually committed.
            System.out.printf(
                    "RS_FABRIC_M3_PLAYER_SESSION_FAILED_TICK_CONTINUES ticks=%d sequence=%d%n",
                    ticks,
                    sequence);
            stop(false);
        }
    }

    @Inject(
            method = "tick(Ljava/util/function/BooleanSupplier;)V",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$acknowledgeM3Tick(BooleanSupplier shouldKeepTicking, CallbackInfo callbackInfo) {
        long sequence = rsfabric$m3TickSequence;
        rsfabric$m3TickSequence = 0;
        if (sequence <= 0) {
            return;
        }
        MinecraftServer server = (MinecraftServer) (Object) this;
        if (!M3TickTransactionApplier.completeServerTick(server)) {
            M3WorldTimeSaveFence.reject(server, sequence, "tick-phase-incomplete");
            rsfabric$replayQuarantinedM3PlayerRemovals(server, sequence);
            System.out.printf("RS_FABRIC_M3_TICK_STOPPED reason=phase-boundary-incomplete ticks=%d%n", ticks);
            stop(false);
            return;
        }
        M3PlayerSessionBridge.afterServerTick((MinecraftServer) (Object) this, sequence);
        if (!M3PlayerSessionBridge.acknowledgeM3Tick(
                (MinecraftServer) (Object) this, sequence, ticks)) {
            M3WorldTimeSaveFence.reject(
                    (MinecraftServer) (Object) this, sequence, "rust-tick-acknowledgement-rejected");
            rsfabric$replayQuarantinedM3PlayerRemovals(server, sequence);
            System.out.printf("RS_FABRIC_M3_TICK_STOPPED reason=acknowledgement-failed ticks=%d%n", ticks);
            stop(false);
            return;
        }
        try {
            M3PlayerSessionBridge.afterM3TickAcknowledged(server, sequence);
        } catch (RuntimeException error) {
            M3WorldTimeSaveFence.reject(server, sequence, "dimension-travel-probe-failed");
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_FAILED sequence=%d error=%s message=%s%n",
                    sequence,
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
            stop(false);
            return;
        }
        // Arm after each Rust ACK so the fixture cannot target startup writes before its required
        // grace ticks. A deferred save invokes the probe from the replay callback; the post-finish
        // call below covers a target chunk without a deferred whole-world save request.
        M3ChunkSerializerRegionWriteCrashProbe.recordAcknowledgedTick(server);
        boolean postCommitAccepted;
        try {
            postCommitAccepted = M3AcknowledgedTickPostCommit.finish(
                    server,
                    sequence,
                    M3PlayerSessionBridge.playerActionWorldReceiptPending(server),
                    () -> M3PlayerSessionBridge.admitM3PostCommitPersistenceRelease(server, sequence),
                    () -> M3PlayerSessionBridge.admitM3DeferredPersistenceReplayStart(server, sequence),
                    () -> {
                        if (M3ChunkSerializerRegionWriteCrashProbe.crashPendingCommitBeforePostCommitSave(server)) {
                            return;
                        }
                        // Replay explicit player saves while their retained objects are available,
                        // then run vanilla removal only after ACK so mounted-player NBT is captured
                        // before remove() dismounts the player and unloads the vehicle tree.
                        var playerManager = server.getPlayerManager();
                        for (Object deferred : M3WorldTimeSaveFence.deferredPlayerSaves(server)) {
                            ServerPlayerEntity player = (ServerPlayerEntity) deferred;
                            if (playerManager.getPlayer(player.getUuid()) == null) {
                                ((M3PlayerManagerSaveInvoker) playerManager)
                                        .rsfabric$invokeSavePlayerData(player);
                                // PlayerManager.remove drops its UUID keyed stats/advancement maps
                                // after the fenced save returns. Replay these still-live player-owned
                                // handlers directly so disconnect cannot discard their final state.
                                player.getStatHandler().save();
                                player.getAdvancementTracker().save();
                                System.err.printf(
                                        "RS_FABRIC_M3_PLAYER_SAVE_REPLAYED_DISCONNECTED sequence=%d uuid=%s%n",
                                        sequence,
                                        player.getUuid());
                            }
                        }
                        for (Object deferred : M3WorldTimeSaveFence.deferredPlayerRemovals(server)) {
                            ServerPlayerEntity player = (ServerPlayerEntity) deferred;
                            UUID playerUuid = player.getUuid();
                            boolean mounted = player.hasVehicle();
                            String vehicleId = mounted
                                    ? net.minecraft.registry.Registries.ENTITY_TYPE
                                            .getId(player.getRootVehicle().getType())
                                            .toString()
                                    : "none";
                            ((M3PlayerManagerRemoveInvoker) playerManager).rsfabric$invokeRemove(player);
                            System.err.printf(
                                    "RS_FABRIC_M3_PLAYER_REMOVAL_REPLAYED sequence=%d uuid=%s mounted=%s vehicle=%s%n",
                                    sequence,
                                    playerUuid,
                                    mounted,
                                    vehicleId);
                        }
                        playerManager.saveAllPlayerData();
                        if (M3PlayerSessionBridge.deferWorldSaveUntilPlayerDataReadback(server)) {
                            return;
                        }
                        if (!server.saveAll(true, false, false)) {
                            System.err.println(
                                    "RS_FABRIC_M3_DEFERRED_WORLD_SAVE_RETRY reason=server-save-returned-false "
                                            + "flush=false scope=normal-world-save");
                        }
                    },
                    () -> M3DeferredChunkUnloads.retryAll(server));
        } catch (RuntimeException error) {
            M3WorldTimeSaveFence.reject(server, sequence, "post-ack-persistence-replay-failed");
            System.err.printf(
                    "RS_FABRIC_M3_POST_ACK_PERSISTENCE_REPLAY_FAILED_CLOSED sequence=%d error=%s message=%s%n",
                    sequence,
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' '));
            stop(false);
            return;
        }
        if (!postCommitAccepted) {
            M3WorldTimeSaveFence.reject(server, sequence, "post-commit-save-fence-rejected");
            rsfabric$replayQuarantinedM3PlayerRemovals(server, sequence);
            System.err.printf(
                    "RS_FABRIC_M3_TICK_STOPPED reason=post-commit-save-fence-rejected sequence=%d%n",
                    sequence);
            stop(false);
            return;
        }
        if (M3ChunkSerializerRegionWriteCrashProbe.crashPendingCommitBeforePostCommitSave(server)) {
            return;
        }
        try {
            M3PlayerSessionBridge.savePendingInventoryCallbackPlayerDataAfterAcknowledgedTick(server);
        } catch (RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_PLAYERDATA_CALLBACK_SAVE_FAILED_CLOSED sequence=%d error=%s message=%s%n",
                    sequence,
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' '));
            stop(false);
            return;
        }
        try {
            M3TickTransactionApplier.afterAcknowledgedServerTick(server);
        } catch (RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_POST_ACKNOWLEDGEMENT_FIXTURE_FAILED sequence=%d error=%s message=%s%n",
                    sequence,
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' '));
            stop(false);
            return;
        }
        try {
            M3PlayerSessionBridge.afterM3TickPostCommit(server, sequence);
        } catch (RuntimeException error) {
            M3WorldTimeSaveFence.reject(server, sequence, "dimension-travel-action-prepare-failed");
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_DIMENSION_TRAVEL_FAILED sequence=%d error=%s message=%s%n",
                    sequence,
                    error.getClass().getName(),
                    String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' '));
            stop(false);
            return;
        }
        M3ChunkSerializerFailureProbe.afterAcknowledgedTick(server);
        M3ChunkSerializerQueuedCrashProbe.afterAcknowledgedTick(server);
    }

    @Unique
    private void rsfabric$replayQuarantinedM3PlayerRemovals(MinecraftServer server, long sequence) {
        List<Object> removals = M3WorldTimeSaveFence.takeQuarantinedPlayerRemovals(server);
        if (removals.isEmpty()) {
            return;
        }
        var playerManager = server.getPlayerManager();
        for (Object deferred : removals) {
            ServerPlayerEntity player = (ServerPlayerEntity) deferred;
            UUID playerUuid = player.getUuid();
            boolean mounted = player.hasVehicle();
            boolean removalInvoked = false;
            boolean removed = playerManager.getPlayer(playerUuid) != player;
            String failure = "none";
            if (!removed) {
                try {
                    ((M3PlayerManagerRemoveInvoker) playerManager).rsfabric$invokeRemove(player);
                    removalInvoked = true;
                    removed = playerManager.getPlayer(playerUuid) != player;
                } catch (RuntimeException | LinkageError error) {
                    failure = error.getClass().getName();
                }
            }
            System.err.printf(
                    "RS_FABRIC_M3_PLAYER_REMOVAL_QUARANTINE_REPLAYED sequence=%d uuid=%s mounted=%s "
                            + "invoked=%s removed=%s failure=%s%n",
                    sequence,
                    playerUuid,
                    mounted,
                    removalInvoked,
                    removed,
                    failure);
        }
    }

    @Inject(
            method = "save(ZZZ)Z",
            at = @At("HEAD"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$deferOrQuarantineUnacknowledgedRustWorldTimeSave(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        M3WorldTimeSaveFence.SaveDecision decision = M3WorldTimeSaveFence.beforeServerSave(server, flush);
        if (decision == M3WorldTimeSaveFence.SaveDecision.ALLOW) {
            return;
        }
        System.err.printf(
                "RS_FABRIC_M3_SERVER_SAVE_%s sequence=%d flush=%s reason=%s%n",
                decision == M3WorldTimeSaveFence.SaveDecision.QUARANTINE ? "QUARANTINED" : "DEFERRED",
                M3WorldTimeSaveFence.pendingSequence(server),
                flush,
                decision == M3WorldTimeSaveFence.SaveDecision.QUARANTINE
                        ? "unacknowledged-world-time"
                        : "rust-tick-unacknowledged");
        callbackInfo.setReturnValue(false);
    }

    @Inject(
            method = "save(ZZZ)Z",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$startM3ServerSaveTiming(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        M3SaveTimingProbeContext.Correlation correlation = M3SaveTimingProbeContext.isEnabledSafely()
                ? M3SaveTimingProbeContext.currentOrNone(server)
                : M3SaveTimingProbeContext.Correlation.NONE;
        rsfabric$m3ServerSaveTimingActive = correlation.isActive();
        rsfabric$m3ServerSaveStartedNanos = rsfabric$m3ServerSaveTimingActive ? System.nanoTime() : 0;
        rsfabric$m3ServerSaveCorrelation = correlation;
    }

    @Inject(
            method = "save(ZZZ)Z",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$recordM3ServerSaveDuration(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        long startedNanos = rsfabric$m3ServerSaveStartedNanos;
        boolean timingActive = rsfabric$m3ServerSaveTimingActive;
        M3SaveTimingProbeContext.Correlation correlation = rsfabric$m3ServerSaveCorrelation;
        rsfabric$m3ServerSaveStartedNanos = 0;
        rsfabric$m3ServerSaveTimingActive = false;
        rsfabric$m3ServerSaveCorrelation = M3SaveTimingProbeContext.Correlation.NONE;
        if (!timingActive || !correlation.isActive()) {
            return;
        }
        M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                "RS_FABRIC_M3_SERVER_SAVE_TIMING flush=%s force=%s returned=%s action_tick_sequence=%d "
                        + "action_operation_sequence=%d elapsed_nanos=%d%n",
                flush,
                force,
                callbackInfo.getReturnValueZ(),
                correlation.actionTickSequence(),
                correlation.actionOperationSequence(),
                System.nanoTime() - startedNanos));
    }

    @Inject(
            method = "saveAll(ZZZ)Z",
            at = @At("HEAD"),
            require = 1,
            expect = 1)
    private void rsfabric$startM3ServerSaveAllTiming(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        MinecraftServer server = (MinecraftServer) (Object) this;
        M3SaveTimingProbeContext.Correlation correlation = M3SaveTimingProbeContext.isEnabledSafely()
                ? M3SaveTimingProbeContext.currentOrNone(server)
                : M3SaveTimingProbeContext.Correlation.NONE;
        rsfabric$m3ServerSaveAllTimingActive = correlation.isActive();
        rsfabric$m3ServerSaveAllStartedNanos = rsfabric$m3ServerSaveAllTimingActive ? System.nanoTime() : 0;
        rsfabric$m3ServerSaveAllCorrelation = correlation;
    }

    @Inject(
            method = "saveAll(ZZZ)Z",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$recordM3ServerSaveAllDuration(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        long startedNanos = rsfabric$m3ServerSaveAllStartedNanos;
        boolean timingActive = rsfabric$m3ServerSaveAllTimingActive;
        M3SaveTimingProbeContext.Correlation correlation = rsfabric$m3ServerSaveAllCorrelation;
        rsfabric$m3ServerSaveAllStartedNanos = 0;
        rsfabric$m3ServerSaveAllTimingActive = false;
        rsfabric$m3ServerSaveAllCorrelation = M3SaveTimingProbeContext.Correlation.NONE;
        if (!timingActive || !correlation.isActive()) {
            return;
        }
        M3SaveTimingProbeContext.runTelemetrySafely(() -> System.err.printf(
                "RS_FABRIC_M3_SERVER_SAVE_ALL_TIMING flush=%s force=%s returned=%s action_tick_sequence=%d "
                        + "action_operation_sequence=%d elapsed_nanos=%d%n",
                flush,
                force,
                callbackInfo.getReturnValueZ(),
                correlation.actionTickSequence(),
                correlation.actionOperationSequence(),
                System.nanoTime() - startedNanos));
    }

    @Inject(
            method = "save(ZZZ)Z",
            at = @At("RETURN"),
            require = 1,
            expect = 1)
    private void rsfabric$completeM3DeferredSavesAfterWorldSave(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        if (callbackInfo.getReturnValueZ()) {
            M3WorldTimeSaveFence.completeDeferredSave((MinecraftServer) (Object) this);
            M3UnsafeWorldSaveGuard.completeDeferredWorldSavesAfterSuccessfulSave((MinecraftServer) (Object) this);
        }
    }

    @Inject(
            method = "save(ZZZ)Z",
            at = @At("RETURN"),
            cancellable = true,
            require = 1,
            expect = 1)
    private void rsfabric$acknowledgeM3DurableCommitAfterExactParticipantSave(
            boolean suppressLogs,
            boolean flush,
            boolean force,
            CallbackInfoReturnable<Boolean> callbackInfo) {
        if (!M3WorldCommitPersistentState.shouldAcknowledgeDurableReceiptAfterVanillaSave(
                Boolean.getBoolean("rsfabric.m3.tickGate"),
                Boolean.getBoolean("rsfabric.m3.javaWorldAuthority"),
                Boolean.getBoolean("rsfabric.m3.playerActionDurableCommit"))) {
            return;
        }
        MinecraftServer server = (MinecraftServer) (Object) this;
        try {
            if (!M3WorldCommitPersistentState.hasSnapshot(server)) {
                return;
            }
            if (!callbackInfo.getReturnValueZ()) {
                System.err.println("RS_FABRIC_M3_WORLD_DURABILITY_FAILED reason=server-save-returned-false");
                server.stop(false);
                return;
            }
            if (M3WorldCommitPersistentState.acknowledgeAfterSuccessfulExactSave(server, flush)) {
                M3WorldCommitPersistentState.runRuntimeDisableJavaOwnershipHandoffProbeAfterDurableAck(server);
            }
        } catch (RuntimeException error) {
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_DURABILITY_FAILED reason=participant-rejected error=%s message=%s%n",
                    error.getClass().getName(),
                    error.getMessage());
            server.stop(false);
            callbackInfo.setReturnValue(false);
        }
    }

    @Unique
    private void rsfabric$stopAndCancelM3Tick(CallbackInfo callbackInfo, String reason) {
        System.out.printf("RS_FABRIC_M3_TICK_CANCELLED reason=%s ticks=%d%n", reason, ticks);
        stop(false);
        callbackInfo.cancel();
    }

    @Unique
    private Object rsfabric$invokeBridge(String methodName, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Class<?> bridge = Class.forName(rsfabric$m3BridgeClass, true, ClassLoader.getSystemClassLoader());
            Method method = bridge.getMethod(methodName, parameterTypes);
            return method.invoke(null, arguments);
        } catch (ReflectiveOperationException | LinkageError error) {
            Throwable cause = error instanceof InvocationTargetException invocation && invocation.getCause() != null
                    ? invocation.getCause()
                    : error;
            System.err.printf(
                    "RS_FABRIC_M3_TICK_BRIDGE_FAILURE method=%s error=%s%n",
                    methodName,
                    cause.getClass().getName());
            return null;
        }
    }
}
