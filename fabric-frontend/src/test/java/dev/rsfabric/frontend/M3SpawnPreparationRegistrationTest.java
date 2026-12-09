package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3SpawnPreparationRegistrationTest {
    @Test
    void theLoadListenerExistsOnlyInTheTickGatedMode() {
        assertFalse(M3SpawnPreparationRegistration.registersAtLoad(false));
        assertTrue(M3SpawnPreparationRegistration.registersAtLoad(true));
    }

    @Test
    void onlyTheOverworldRegistersItsState() {
        assertTrue(M3SpawnPreparationRegistration.isOverworldLoad(M3WorldDimension.OVERWORLD));
        assertFalse(M3SpawnPreparationRegistration.isOverworldLoad("minecraft:the_nether"));
        assertFalse(M3SpawnPreparationRegistration.isOverworldLoad("minecraft:the_end"));
        assertFalse(M3SpawnPreparationRegistration.isOverworldLoad(null));
    }
}
