package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

final class M3WorldTimeSaveFenceTest {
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
        Object mountedPlayer = new Object();

        assertTrue(M3WorldTimeSaveFence.begin(server, 15));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, mountedPlayer));
        assertEquals(
                M3WorldTimeSaveFence.SaveDecision.DEFER,
                M3WorldTimeSaveFence.beforePlayerRemoval(server, mountedPlayer));
        assertTrue(M3WorldTimeSaveFence.deferredPlayerRemovals(server).isEmpty());

        assertEquals(
                M3WorldTimeSaveFence.Acknowledgement.REPLAY_DEFERRED_SAVE,
                M3WorldTimeSaveFence.acknowledge(server, 15));
        assertEquals(List.of(mountedPlayer), M3WorldTimeSaveFence.deferredPlayerRemovals(server));

        M3WorldTimeSaveFence.completeDeferredSave(server);
        assertTrue(M3WorldTimeSaveFence.deferredPlayerRemovals(server).isEmpty());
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
