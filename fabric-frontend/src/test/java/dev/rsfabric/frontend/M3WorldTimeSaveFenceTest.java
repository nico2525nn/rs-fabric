package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

final class M3WorldTimeSaveFenceTest {
    @Test
    void quarantinedPendingChunksDoNotKeepVanillaShutdownDrainingForever() {
        Object server = new Object();
        boolean[] vanillaDecisionEvaluated = {false};

        assertTrue(M3WorldTimeSaveFence.shouldDelayShutdownForPendingChunks(server, () -> true));
        assertFalse(M3WorldTimeSaveFence.shouldDelayShutdownForPendingChunks(server, () -> false));

        M3WorldTimeSaveFence.reject(server, 12, "injected-world-writer-failure");
        assertFalse(M3WorldTimeSaveFence.shouldDelayShutdownForPendingChunks(server, () -> {
            vanillaDecisionEvaluated[0] = true;
            return true;
        }));
        assertFalse(vanillaDecisionEvaluated[0]);
        assertEquals(12, M3WorldTimeSaveFence.pendingSequence(server));
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));

        Object closingServer = new Object();
        assertFalse(M3WorldTimeSaveFence.shouldSkipQuarantinedChunkBatchSave(
                closingServer, true, "minecraft:overworld"));
        M3WorldTimeSaveFence.reject(closingServer, 13, "shutdown-chunk-save-retry");
        assertTrue(M3WorldTimeSaveFence.shouldSkipQuarantinedChunkBatchSave(
                closingServer, true, "minecraft:overworld"));
        assertEquals(13, M3WorldTimeSaveFence.pendingSequence(closingServer));
    }

    @Test
    void defersServerAndWorldSavesUntilTheExactTickIsAcknowledgedThenReplaysOnce() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 12));
        assertTrue(M3WorldTimeSaveFence.begin(server, 12));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforeServerSave(server, false));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforeWorldSave(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforePlayerSave(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforeChunkSave(server));
        assertEquals(12, M3WorldTimeSaveFence.pendingSequence(server));

        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 12));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.ALLOW, M3WorldTimeSaveFence.beforeServerSave(server, true));
        M3WorldTimeSaveFence.completeDeferredSave(server);
        assertEquals(0, M3WorldTimeSaveFence.pendingSequence(server));
        assertFalse(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void bindsLatePostAcknowledgementFailureBackToTheExactTickWithoutOverwritingAnEarlierFailure() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 37));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforeServerSave(server, false));
        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 37));
        assertEquals(0, M3WorldTimeSaveFence.pendingSequence(server));

        M3WorldTimeSaveFence.reject(server, "late-off-thread-callback");
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(0, M3WorldTimeSaveFence.pendingSequence(server));

        M3WorldTimeSaveFence.reject(server, 37, "deferred-replay-start-rejected");
        assertEquals(37, M3WorldTimeSaveFence.pendingSequence(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeServerSave(server, false));

        Object earlierFailureServer = new Object();
        M3WorldTimeSaveFence.reject(earlierFailureServer, 38, "first-rejected-tick");
        M3WorldTimeSaveFence.reject(earlierFailureServer, 39, "later-rejected-tick");
        assertEquals(38, M3WorldTimeSaveFence.pendingSequence(earlierFailureServer));
    }

    @Test
    void defersEntitySerializationUntilTheExactTickIsAcknowledged() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 17));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforeEntityChunkSave(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforeEntityManagerFlush(server));
        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 17));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.ALLOW,
                M3WorldTimeSaveFence.beforeEntityChunkSave(server));
        M3WorldTimeSaveFence.completeDeferredSave(server);
        assertFalse(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void quarantinedEntitySerializationStaysBlockedButWorkerCloseCanComplete() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 18));
        M3WorldTimeSaveFence.reject(server, 18, "injected-entity-state-failure");
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeEntityChunkSave(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeEntityManagerFlush(server));
        M3WorldTimeSaveFence.entityWorkerClosed(server, "minecraft:overworld");
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void directEntityWriterBypassingDeferredUnloadQuarantinesTheActiveTick() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 19));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeDirectEntityChunkWrite(server));
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(19, M3WorldTimeSaveFence.pendingSequence(server));
    }

    @Test
    void carriesDeferredPersistenceAcrossAcknowledgedTicksUntilThePlayerActionReceiptCompletes() {
        Object server = new Object();
        Object disconnectedPlayer = new Object();
        Object removedPlayer = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 31));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforeServerSave(server, false));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerSave(server, disconnectedPlayer));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, removedPlayer));
        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.HELD_FOR_PLAYER_ACTION,
                M3WorldTimeSaveFence.acknowledge(server, 31, true));
        assertEquals(32, M3WorldTimeSaveFence.pendingSequence(server));
        assertTrue(M3WorldTimeSaveFence.deferredPlayerSaves(server).isEmpty());
        assertTrue(M3WorldTimeSaveFence.deferredPlayerRemovals(server).isEmpty());
        assertTrue(M3WorldTimeSaveFence.begin(server, 32));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.DEFER, M3WorldTimeSaveFence.beforeWorldSave(server));

        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 32));
        assertEquals(0, M3WorldTimeSaveFence.pendingSequence(server));
        assertEquals(List.of(disconnectedPlayer), M3WorldTimeSaveFence.deferredPlayerSaves(server));
        assertEquals(List.of(removedPlayer), M3WorldTimeSaveFence.deferredPlayerRemovals(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.ALLOW, M3WorldTimeSaveFence.beforeServerSave(server, true));
        M3WorldTimeSaveFence.completeDeferredSave(server);
        assertFalse(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void exhaustingTickSequenceWhileCarryingTheFenceQuarantinesPersistence() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, Long.MAX_VALUE));
        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REJECTED,
                M3WorldTimeSaveFence.acknowledge(server, Long.MAX_VALUE, true));
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeServerSave(server, false));
    }

    @Test
    void missingFenceCannotReleasePersistenceWhileAPlayerActionReceiptIsPending() {
        Object server = new Object();

        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REJECTED,
                M3WorldTimeSaveFence.acknowledge(server, 33, true));
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeServerSave(server, false));
    }

    @Test
    void unresolvedReceiptWithoutATickSequenceStillQuarantinesServerPersistence() {
        Object server = new Object();

        M3WorldTimeSaveFence.reject(server, "injected-unsequenced-server-stop");

        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeServerSave(server, false));
        assertEquals(M3WorldTimeSaveFence.Acknowledgement.REJECTED, M3WorldTimeSaveFence.acknowledge(server, 1));
    }

    @Test
    void offThreadCallbackFailureCanQuarantinePersistenceBeforeAnyMinecraftStateIsRead() throws InterruptedException {
        Object server = new Object();
        Thread callback = new Thread(
                () -> M3WorldTimeSaveFence.reject(server, "player-inventory-callback-off-thread"),
                "m3-off-thread-callback-test");

        callback.start();
        callback.join(5_000);

        assertFalse(callback.isAlive(), "off-thread rejection must complete within the bounded test wait");
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforePlayerSave(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforeWorldSave(server));
    }

    @Test
    void defersPlayerPersistenceAndReplaysItOnlyAfterTheExactTickIsAcknowledged() {
        Object server = new Object();
        Object disconnectedPlayer = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 13));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerSave(server, disconnectedPlayer));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerSave(server, disconnectedPlayer));
        assertTrue(M3WorldTimeSaveFence.deferredPlayerSaves(server).isEmpty());
        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 13));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.ALLOW, M3WorldTimeSaveFence.beforePlayerSave(server));
        assertEquals(List.of(disconnectedPlayer), M3WorldTimeSaveFence.deferredPlayerSaves(server));
        M3WorldTimeSaveFence.completeDeferredSave(server);
        assertTrue(M3WorldTimeSaveFence.deferredPlayerSaves(server).isEmpty());
        assertFalse(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void defersTheWholePlayerRemovalUntilAcknowledgementAndDeduplicatesRequests() {
        Object server = new Object();
        Object mountedPlayer = new String("mounted player");

        assertTrue(M3WorldTimeSaveFence.begin(server, 15));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, mountedPlayer));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, mountedPlayer));
        assertTrue(M3WorldTimeSaveFence.deferredPlayerRemovals(server).isEmpty());
        assertTrue(M3WorldTimeSaveFence.isPlayerRemovalDeferred(server, mountedPlayer));
        assertFalse(M3WorldTimeSaveFence.isPlayerRemovalDeferred(server, new String("mounted player")));

        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 15));
        assertEquals(List.of(mountedPlayer), M3WorldTimeSaveFence.deferredPlayerRemovals(server));

        M3WorldTimeSaveFence.completeDeferredSave(server);
        assertTrue(M3WorldTimeSaveFence.deferredPlayerRemovals(server).isEmpty());
        assertFalse(M3WorldTimeSaveFence.isPlayerRemovalDeferred(server, mountedPlayer));
        assertFalse(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void quarantineReplaysAlreadyCancelledRemovalAndAllowsLaterRemovalToProceed() {
        Object server = new Object();
        Object mountedPlayer = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 16));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, mountedPlayer));
        M3WorldTimeSaveFence.reject(server, 16, "injected-finish-failure");

        assertTrue(M3WorldTimeSaveFence.deferredPlayerRemovals(server).isEmpty());
        assertFalse(M3WorldTimeSaveFence.isPlayerRemovalDeferred(server, mountedPlayer));
        assertEquals(List.of(mountedPlayer), M3WorldTimeSaveFence.takeQuarantinedPlayerRemovals(server));
        assertTrue(M3WorldTimeSaveFence.takeQuarantinedPlayerRemovals(server).isEmpty());
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, mountedPlayer));
    }

    @Test
    void rejectedTickDiscardsDeferredPlayerReferencesWithoutReplayingThem() {
        Object server = new Object();
        Object disconnectedPlayer = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 14));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerSave(server, disconnectedPlayer));
        M3WorldTimeSaveFence.reject(server, 14, "injected-finish-failure");

        assertTrue(M3WorldTimeSaveFence.deferredPlayerSaves(server).isEmpty());
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforePlayerSave(server, disconnectedPlayer));
    }

    @Test
    void rejectionQuarantinesEverySaveAndCannotBeClearedByALaterAcknowledgement() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 21));
        M3WorldTimeSaveFence.reject(server, 21, "injected-finish-failure");

        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeServerSave(server, true));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeWorldSave(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforePlayerSave(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeChunkSave(server));
        assertEquals(M3WorldTimeSaveFence.Acknowledgement.REJECTED, M3WorldTimeSaveFence.acknowledge(server, 21));
        assertFalse(M3WorldTimeSaveFence.begin(server, 22));
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
    }

    @Test
    void rejectionWithoutAnArmedFenceQuarantinesEveryPersistencePath() {
        Object server = new Object();
        Object player = new Object();

        M3WorldTimeSaveFence.reject(server, 22, "injected-undispatched-action");

        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(22, M3WorldTimeSaveFence.pendingSequence(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeServerSave(server, true));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeWorldSave(server));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforePlayerSave(server));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforePlayerSave(server, player));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.QUARANTINE,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, player));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeChunkSave(server));
        assertEquals(M3WorldTimeSaveFence.Acknowledgement.REJECTED, M3WorldTimeSaveFence.acknowledge(server, 22));
        assertFalse(M3WorldTimeSaveFence.begin(server, 23));
    }

    @Test
    void aFlushRequestedBeforeAcknowledgementPoisonsTheTickInsteadOfClaimingDurability() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 4));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeServerSave(server, true));
        assertTrue(M3WorldTimeSaveFence.isQuarantined(server));
        assertEquals(M3WorldTimeSaveFence.Acknowledgement.REJECTED, M3WorldTimeSaveFence.acknowledge(server, 4));
    }

    @Test
    void anOutOfOrderAcknowledgementPermanentlyQuarantinesTheActiveTick() {
        Object server = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 8));
        assertEquals(M3WorldTimeSaveFence.Acknowledgement.REJECTED, M3WorldTimeSaveFence.acknowledge(server, 7));
        assertEquals(M3WorldTimeSaveFence.SaveDecision.QUARANTINE, M3WorldTimeSaveFence.beforeServerSave(server, false));
    }
}
