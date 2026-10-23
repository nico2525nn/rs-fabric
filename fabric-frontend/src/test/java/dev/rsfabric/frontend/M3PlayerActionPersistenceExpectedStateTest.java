package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class M3PlayerActionPersistenceExpectedStateTest {
    @Test
    void reloadPhasesRequireTheirExactRecoveredBlockState() {
        assertEquals("minecraft:glass", M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-glass"));
        assertEquals(
                "minecraft:gold_block",
                M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-gold"));
        assertEquals("minecraft:air", M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload"));
        assertEquals(
                "minecraft:air", M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-air"));
    }

    @Test
    void rejectsUnknownReloadPhases() {
        assertThrows(
                IllegalStateException.class,
                () -> M3TickTransactionApplier.playerActionPersistenceExpectedBlockId("reload-stale"));
    }
}
