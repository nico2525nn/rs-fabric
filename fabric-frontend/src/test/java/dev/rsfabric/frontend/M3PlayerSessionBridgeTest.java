package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import org.junit.jupiter.api.Test;

final class M3PlayerSessionBridgeTest {
    @Test
    void callbackInterestTracksOnlyPhasesThatCanRunDuringASuccessfulBreak() {
        assertEquals("BEFORE", M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.BEFORE));
        assertEquals("AFTER", M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.AFTER));
        assertNull(M3PlayerSessionBridge.playerBlockBreakCallbackEventName(PlayerBlockBreakEvents.CANCELED));
        assertNull(M3PlayerSessionBridge.playerBlockBreakCallbackEventName(new Object()));
    }
}
