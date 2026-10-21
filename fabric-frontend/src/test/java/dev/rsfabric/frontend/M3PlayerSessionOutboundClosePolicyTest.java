package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3PlayerSessionOutboundClosePolicyTest {
    @Test
    void dropsOnlyFramesRejectedByAnOtherwiseHealthyClosingGeneration() {
        assertTrue(M3PlayerSessionOutboundClosePolicy.isExpectedRejection(null, true));
        assertFalse(M3PlayerSessionOutboundClosePolicy.isExpectedRejection(null, false));
        assertFalse(M3PlayerSessionOutboundClosePolicy.isExpectedRejection(
                "Java-to-Rust player-session queue capacity exceeded", true));
    }
}
