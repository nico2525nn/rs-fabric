package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class M3WorldTickDomainTraceTest {
    private static final M3WorldTickDomainTrace.Domain[] REQUIRED_ORDER = {
        M3WorldTickDomainTrace.Domain.WORLD_BORDER,
        M3WorldTickDomainTrace.Domain.WEATHER,
        M3WorldTickDomainTrace.Domain.TIME,
        M3WorldTickDomainTrace.Domain.BLOCK_TICKS,
        M3WorldTickDomainTrace.Domain.FLUID_TICKS,
        M3WorldTickDomainTrace.Domain.RAIDS,
        M3WorldTickDomainTrace.Domain.CHUNK_MANAGEMENT,
        M3WorldTickDomainTrace.Domain.BLOCK_EVENTS,
        M3WorldTickDomainTrace.Domain.ENTITIES,
        M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES,
        M3WorldTickDomainTrace.Domain.ENTITY_MANAGEMENT
    };

    @Test
    void acceptsThePinnedVanillaOverworldTickOrderAndRecordsEveryDomain() {
        Object server = new Object();
        Object world = new Object();
        M3WorldTickDomainTrace.State state = new M3WorldTickDomainTrace.State(server, world, 1);

        for (M3WorldTickDomainTrace.Domain domain : REQUIRED_ORDER) {
            assertTrue(state.begin(server, world, domain));
            assertTrue(state.end(server, world, domain));
            assertTrue(state.completed(domain));
        }

        assertTrue(state.complete(server, world));
    }

    @Test
    void permitsOnlyDocumentedConditionalDomainOmissions() {
        Object server = new Object();
        Object world = new Object();
        M3WorldTickDomainTrace.State state = new M3WorldTickDomainTrace.State(server, world, 2);

        for (M3WorldTickDomainTrace.Domain domain : REQUIRED_ORDER) {
            if (domain == M3WorldTickDomainTrace.Domain.BLOCK_TICKS
                    || domain == M3WorldTickDomainTrace.Domain.FLUID_TICKS
                    || domain == M3WorldTickDomainTrace.Domain.ENTITIES
                    || domain == M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES) {
                continue;
            }
            assertTrue(state.begin(server, world, domain));
            assertTrue(state.end(server, world, domain));
        }

        assertTrue(state.complete(server, world));
        assertFalse(state.completed(M3WorldTickDomainTrace.Domain.ENTITIES));
        assertFalse(state.completed(M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES));
    }

    @Test
    void rejectsWrongIdentityReorderingDuplicatesAndMissingRequiredDomains() {
        Object server = new Object();
        Object world = new Object();

        M3WorldTickDomainTrace.State wrongIdentity = new M3WorldTickDomainTrace.State(server, world, 3);
        assertFalse(wrongIdentity.begin(new Object(), world, M3WorldTickDomainTrace.Domain.WORLD_BORDER));

        M3WorldTickDomainTrace.State reordered = new M3WorldTickDomainTrace.State(server, world, 4);
        assertFalse(reordered.begin(server, world, M3WorldTickDomainTrace.Domain.WEATHER));

        M3WorldTickDomainTrace.State duplicate = new M3WorldTickDomainTrace.State(server, world, 5);
        assertTrue(duplicate.begin(server, world, M3WorldTickDomainTrace.Domain.WORLD_BORDER));
        assertFalse(duplicate.begin(server, world, M3WorldTickDomainTrace.Domain.WEATHER));

        M3WorldTickDomainTrace.State missingRequired = new M3WorldTickDomainTrace.State(server, world, 6);
        assertTrue(missingRequired.begin(server, world, M3WorldTickDomainTrace.Domain.WORLD_BORDER));
        assertTrue(missingRequired.end(server, world, M3WorldTickDomainTrace.Domain.WORLD_BORDER));
        assertFalse(missingRequired.complete(server, world));
    }

    @Test
    void tracesEveryCapturedWorldAndKeepsPerDimensionCountsSeparate() {
        Object server = new Object();
        Object overworld = new Object();
        Object end = new Object();
        Object nether = new Object();
        M3WorldTickDomainTrace.WorldSet worlds = new M3WorldTickDomainTrace.WorldSet(server, 7);
        List<M3WorldDispatchTrace.WorldRef> captured = List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"),
                new M3WorldDispatchTrace.WorldRef(end, "minecraft:the_end"),
                new M3WorldDispatchTrace.WorldRef(nether, "minecraft:the_nether"));

        assertTrue(worlds.begin(server, captured));
        completeWorld(worlds, server, overworld, "minecraft:overworld", false);
        completeWorld(worlds, server, end, "minecraft:the_end", true);
        completeWorld(worlds, server, nether, "minecraft:the_nether", false);
        assertTrue(worlds.complete(server));

        Map<String, Map<String, Long>> counts = worlds.countsByDimension();
        assertEquals(3, counts.size());
        for (String dimension : List.of("minecraft:overworld", "minecraft:the_nether")) {
            for (M3WorldTickDomainTrace.Domain domain : REQUIRED_ORDER) {
                assertEquals(1L, counts.get(dimension).get(domain.id()), dimension + "/" + domain.id());
            }
        }
        assertEquals(
                0L,
                counts.get("minecraft:the_end").get(M3WorldTickDomainTrace.Domain.ENTITIES.id()));
        assertEquals(
                0L,
                counts.get("minecraft:the_end").get(M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES.id()));
        assertEquals(3, worlds.completedWorldCount());
        assertEquals(3, worlds.expectedWorldCount());
    }

    @Test
    void rejectsUncapturedIdentityAndDimensionSubstitution() {
        Object server = new Object();
        Object overworld = new Object();
        Object other = new Object();
        M3WorldTickDomainTrace.WorldSet unknownIdentity = new M3WorldTickDomainTrace.WorldSet(server, 8);
        assertTrue(unknownIdentity.begin(server, List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"))));
        assertFalse(unknownIdentity.begin(server, other, "minecraft:overworld", REQUIRED_ORDER[0]));

        M3WorldTickDomainTrace.WorldSet trace = new M3WorldTickDomainTrace.WorldSet(server, 8);
        assertTrue(trace.begin(server, List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"))));
        assertFalse(trace.begin(server, other, "minecraft:overworld", REQUIRED_ORDER[0]));

        M3WorldTickDomainTrace.WorldSet mismatchedDimension = new M3WorldTickDomainTrace.WorldSet(server, 9);
        assertTrue(mismatchedDimension.begin(server, List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"))));
        assertFalse(mismatchedDimension.begin(server, overworld, "minecraft:the_end", REQUIRED_ORDER[0]));
    }

    @Test
    void rejectsMissingWorldCompletionBeforeTheWholeDispatchCanComplete() {
        Object server = new Object();
        Object overworld = new Object();
        Object nether = new Object();
        M3WorldTickDomainTrace.WorldSet worlds = new M3WorldTickDomainTrace.WorldSet(server, 10);
        assertTrue(worlds.begin(server, List.of(
                new M3WorldDispatchTrace.WorldRef(overworld, "minecraft:overworld"),
                new M3WorldDispatchTrace.WorldRef(nether, "minecraft:the_nether"))));
        completeWorld(worlds, server, overworld, "minecraft:overworld", false);
        assertFalse(worlds.complete(server));
        assertEquals(1, worlds.completedWorldCount());
        assertEquals(2, worlds.expectedWorldCount());
    }

    private static void completeWorld(
            M3WorldTickDomainTrace.WorldSet worlds,
            Object server,
            Object world,
            String dimension,
            boolean omitIdleOptionalDomains) {
        for (M3WorldTickDomainTrace.Domain domain : REQUIRED_ORDER) {
            if (omitIdleOptionalDomains
                    && (domain == M3WorldTickDomainTrace.Domain.ENTITIES
                            || domain == M3WorldTickDomainTrace.Domain.BLOCK_ENTITIES)) {
                continue;
            }
            assertTrue(worlds.begin(server, world, dimension, domain));
            assertTrue(worlds.end(server, world, dimension, domain));
        }
        assertTrue(worlds.completeWorld(server, world, dimension));
    }
}
