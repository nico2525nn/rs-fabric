package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class M3UnsafeWorldSaveGuardTest {
    @Test
    void saveBlockIsBoundToExactServerAndWorldIdentities() {
        Object server = new Object();
        Object anotherServer = new Object();
        Object world = new Object();
        Object anotherWorld = new Object();

        M3UnsafeWorldSaveGuard.preventWorldSave(server, world);

        assertTrue(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, world));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(server, anotherWorld));
        assertFalse(M3UnsafeWorldSaveGuard.shouldSkipWorldSave(anotherServer, world));
    }
}
