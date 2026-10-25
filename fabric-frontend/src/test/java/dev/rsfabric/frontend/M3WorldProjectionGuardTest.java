package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class M3WorldProjectionGuardTest {
    @Test
    void cancelledRequestProjectsTheExactSetterBodyOnceAndReturnsItsResult() {
        Object world = new Object();
        BlockPos position = new BlockPos(5, 70, -3);
        Object state = new Object();
        AtomicInteger setterBodies = new AtomicInteger();

        M3WorldProjectionGuard.authorize(
                world, position, state, 3, 512, M3WorldProjectionGuard.Phase.VANILLA_BREAK);
        M3WorldProjectionGuard.ProjectionResult projected = M3WorldProjectionGuard.project(
                world,
                position,
                state,
                3,
                512,
                () -> false,
                () -> {
                    assertTrue(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                            world, position, state, 3, 512));
                    setterBodies.incrementAndGet();
                    return true;
                });

        assertEquals(
                new M3WorldProjectionGuard.ProjectionResult(
                        true, M3WorldProjectionGuard.Phase.VANILLA_BREAK),
                projected);
        assertEquals(1, setterBodies.get());
        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(world, position, state, 3, 512));
    }

    @Test
    void projectionPermitIsBoundToWorldPositionStateAndSetterArguments() {
        Object world = new Object();
        BlockPos position = new BlockPos(5, 70, -3);
        Object state = new Object();
        M3WorldProjectionGuard.authorize(
                world, position, state, 3, 512, M3WorldProjectionGuard.Phase.FABRIC_CALLBACK);

        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                new Object(), position, state, 3, 512));
        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                world, position.add(1, 0, 0), state, 3, 512));
        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                world, position, new Object(), 3, 512));
        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                world, position, state, 2, 512));
        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                world, position, state, 3, 511));
        assertEquals(
                new M3WorldProjectionGuard.ProjectionResult(
                        true, M3WorldProjectionGuard.Phase.FABRIC_CALLBACK),
                M3WorldProjectionGuard.project(
                        world,
                        position,
                        state,
                        3,
                        512,
                        () -> false,
                        () -> M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                                world, position, state, 3, 512)));
    }

    @Test
    void failedPreProjectionCheckConsumesPermitWithoutEnteringSetterBody() {
        Object world = new Object();
        BlockPos position = new BlockPos(5, 70, -3);
        Object state = new Object();
        AtomicInteger setterBodies = new AtomicInteger();
        M3WorldProjectionGuard.authorize(
                world, position, state, 3, 512, M3WorldProjectionGuard.Phase.VANILLA_BREAK);

        assertEquals(
                new M3WorldProjectionGuard.ProjectionResult(
                        false, M3WorldProjectionGuard.Phase.VANILLA_BREAK),
                M3WorldProjectionGuard.project(
                        world,
                        position,
                        state,
                        3,
                        512,
                        () -> true,
                        () -> {
                            setterBodies.incrementAndGet();
                            return true;
                        }));
        assertEquals(0, setterBodies.get());
        assertNull(M3WorldProjectionGuard.project(
                world, position, state, 3, 512, () -> false, () -> true));
    }

    @Test
    void projectionExceptionClearsActivePermitAndAllowsTheNextTransaction() {
        Object world = new Object();
        BlockPos position = new BlockPos(5, 70, -3);
        Object state = new Object();
        M3WorldProjectionGuard.authorize(
                world, position, state, 3, 512, M3WorldProjectionGuard.Phase.VANILLA_BREAK);

        assertThrows(IllegalStateException.class, () -> M3WorldProjectionGuard.project(
                world,
                position,
                state,
                3,
                512,
                () -> false,
                () -> {
                    assertTrue(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                            world, position, state, 3, 512));
                    throw new IllegalStateException("injected projection failure");
                }));

        assertFalse(M3WorldProjectionGuard.consumeAuthorizedBodyEntry(world, position, state, 3, 512));
        M3WorldProjectionGuard.authorize(
                world, position, state, 3, 512, M3WorldProjectionGuard.Phase.VANILLA_BREAK);
        assertEquals(
                new M3WorldProjectionGuard.ProjectionResult(
                        true, M3WorldProjectionGuard.Phase.VANILLA_BREAK),
                M3WorldProjectionGuard.project(
                        world,
                        position,
                        state,
                        3,
                        512,
                        () -> false,
                        () -> M3WorldProjectionGuard.consumeAuthorizedBodyEntry(
                                world, position, state, 3, 512)));
    }
}
