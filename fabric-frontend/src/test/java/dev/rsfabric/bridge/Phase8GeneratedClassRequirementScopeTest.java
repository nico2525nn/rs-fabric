package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class Phase8GeneratedClassRequirementScopeTest {
    @Test
    void scopeIsBoundToSequenceOwnerAndSingleUseCapability() throws InterruptedException {
        Phase8GeneratedClassRequirementScope scope = new Phase8GeneratedClassRequirementScope();
        Object capability = scope.open(41);
        assertEquals(41, scope.requireCurrent(41));
        assertThrows(SecurityException.class, () -> scope.requireCurrent(40));

        AtomicReference<Throwable> offThreadResult = new AtomicReference<>();
        Thread otherThread = new Thread(() -> {
            try {
                scope.requireCurrent(41);
            } catch (Throwable failure) {
                offThreadResult.set(failure);
            }
        });
        otherThread.start();
        otherThread.join();
        assertTrue(offThreadResult.get() instanceof SecurityException);

        scope.close(capability);
        assertThrows(SecurityException.class, () -> scope.requireCurrent(41));
        assertThrows(SecurityException.class, () -> scope.close(capability));
        assertThrows(SecurityException.class, () -> scope.open(42));
    }
}
