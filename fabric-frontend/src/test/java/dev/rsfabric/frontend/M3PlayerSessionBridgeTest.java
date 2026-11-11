package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionBridgeTest {
    @Test
    void worldCommitDispatchDistinguishesNoReservationFromFailure() {
        assertEquals(0, M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(0L));
        assertEquals(17, M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(17L));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(-1L));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(Boolean.TRUE));
        assertThrows(
                IllegalStateException.class,
                () -> M3PlayerSessionBridge.requireM3PlayerActionWorldCommitRevision(null));
    }

    @Test
    void sameCellJavaFallbackToolIsAcceptedOnlyForItsExactOptInFixture() {
        assertTrue(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:diamond_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                false, 0, "minecraft:diamond_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 1, "minecraft:diamond_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:iron_pickaxe", 1, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:diamond_pickaxe", 2, true));
        assertFalse(M3PlayerSessionBridge.isEligibleSameCellJavaFallbackTool(
                true, 0, "minecraft:diamond_pickaxe", 1, false));
    }

    @Test
    void transactionReceiptProbePublishesAbortAcknowledgementsIndependentOfDurability() {
        for (long operationSequence : new long[] {1, 2}) {
            assertTrue(M3PlayerSessionBridge.shouldAcknowledgeAbortConsumption(true, true),
                    "transaction ABORT " + operationSequence + " must release the Rust mailbox barrier");
        }
        assertFalse(M3PlayerSessionBridge.shouldAcknowledgeAbortConsumption(false, true));
        assertFalse(M3PlayerSessionBridge.shouldAcknowledgeAbortConsumption(true, false));
    }

    @Test
    void callbackInterestTracksOnlyPhasesThatCanRunDuringASuccessfulBreak() {
        assertEquals("BEFORE", M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.BEFORE));
        assertEquals("AFTER", M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.AFTER));
        assertNull(M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.CANCELED));
        assertNull(M3PlayerSessionBridge.playerBlockBreakCallbackEventName(new Object()));
    }
}
