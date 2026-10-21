package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

final class M3WorldDispatchTraceTest {
    @Test
    void acceptsTheExactLoadedWorldIdentityAndIterationOrder() {
        Object server = new Object();
        Object overworld = new Object();
        Object nether = new Object();
        Object end = new Object();
        M3WorldDispatchTrace.State state = new M3WorldDispatchTrace.State(server, 7);
        List<M3WorldDispatchTrace.WorldRef> worlds = List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"),
                new M3WorldDispatchTrace.WorldRef(end, "minecraft:the_end"),
                new M3WorldDispatchTrace.WorldRef(nether, "minecraft:the_nether"));

        assertTrue(state.begin(server, worlds));
        assertTrue(state.expectedDimensions().equals(
                List.of("minecraft:overworld", "minecraft:the_end", "minecraft:the_nether")));
        for (M3WorldDispatchTrace.WorldRef world : worlds) {
            assertTrue(state.beginWorld(server, world.instance(), world.dimensionId()));
            assertTrue(state.endWorld(server, world.instance(), world.dimensionId()));
        }
        assertTrue(state.complete(server));
    }

    @Test
    void rejectsMissingDuplicateReorderedAndSubstitutedWorldCalls() {
        Object server = new Object();
        Object overworld = new Object();
        Object nether = new Object();
        List<M3WorldDispatchTrace.WorldRef> worlds = List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"),
                new M3WorldDispatchTrace.WorldRef(nether, "minecraft:the_nether"));

        M3WorldDispatchTrace.State missing = new M3WorldDispatchTrace.State(server, 1);
        assertTrue(missing.begin(server, worlds));
        assertTrue(missing.beginWorld(server, overworld, "minecraft:overworld"));
        assertTrue(missing.endWorld(server, overworld, "minecraft:overworld"));
        assertFalse(missing.complete(server));

        M3WorldDispatchTrace.State reordered = new M3WorldDispatchTrace.State(server, 2);
        assertTrue(reordered.begin(server, worlds));
        assertFalse(reordered.beginWorld(server, nether, "minecraft:the_nether"));

        M3WorldDispatchTrace.State substituted = new M3WorldDispatchTrace.State(server, 3);
        assertTrue(substituted.begin(server, worlds));
        assertFalse(substituted.beginWorld(server, new Object(), "minecraft:overworld"));

        M3WorldDispatchTrace.State duplicate = new M3WorldDispatchTrace.State(server, 4);
        assertTrue(duplicate.begin(server, worlds));
        assertTrue(duplicate.beginWorld(server, overworld, "minecraft:overworld"));
        assertTrue(duplicate.endWorld(server, overworld, "minecraft:overworld"));
        assertFalse(duplicate.beginWorld(server, overworld, "minecraft:overworld"));
    }

    @Test
    void rejectsInvalidWorldSetsDuplicateKeysAndWrongServerIdentity() {
        Object server = new Object();
        Object first = new Object();
        Object second = new Object();

        M3WorldDispatchTrace.State empty = new M3WorldDispatchTrace.State(server, 1);
        assertFalse(empty.begin(server, List.of()));

        M3WorldDispatchTrace.State duplicateDimension = new M3WorldDispatchTrace.State(server, 2);
        assertFalse(duplicateDimension.begin(server, List.of(
                new M3WorldDispatchTrace.WorldRef(first, "minecraft:overworld"),
                new M3WorldDispatchTrace.WorldRef(second, "minecraft:overworld"))));

        M3WorldDispatchTrace.State duplicateInstance = new M3WorldDispatchTrace.State(server, 3);
        assertFalse(duplicateInstance.begin(server, List.of(
                new M3WorldDispatchTrace.WorldRef(first, "minecraft:overworld"),
                new M3WorldDispatchTrace.WorldRef(first, "minecraft:the_nether"))));

        M3WorldDispatchTrace.State wrongServer = new M3WorldDispatchTrace.State(server, 4);
        assertFalse(wrongServer.begin(new Object(), List.of(
                new M3WorldDispatchTrace.WorldRef(first, "minecraft:overworld"))));
    }
}
