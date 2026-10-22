package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

final class M3WorldOwnershipTest {
    @Test
    void encodesTheLoadedDimensionsInTheirExactValidatedOrder() {
        assertEquals(
                "RSFW|1|3|minecraft:overworld|modded:moon|minecraft:the_end",
                M3WorldOwnership.encodeLoadedWorldSnapshot(List.of(
                        "minecraft:overworld", "modded:moon", "minecraft:the_end")));
    }

    @Test
    void rejectsEmptyDuplicateUnknownOrNoncanonicalDimensionsBeforeRequestingRustAdmission() {
        List<List<String>> invalidDimensionSets = List.of(
                List.<String>of(),
                List.of("minecraft:overworld", "minecraft:overworld"),
                List.of("Minecraft:overworld"),
                List.of("minecraft:"),
                List.of("minecraft:overworld|minecraft:the_nether"));
        for (List<String> dimensions : invalidDimensionSets) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> M3WorldOwnership.encodeLoadedWorldSnapshot(dimensions),
                    dimensions.toString());
        }
    }

    @Test
    void pinsTheDomainBitOrderSharedWithTheRustOwnerMapProtocol() {
        assertEquals(
                List.of(
                        "world_border",
                        "weather",
                        "time",
                        "block_ticks",
                        "fluid_ticks",
                        "raids",
                        "chunk_management",
                        "block_events",
                        "entities",
                        "block_entities",
                        "entity_management"),
                java.util.Arrays.stream(M3WorldTickDomainTrace.Domain.values())
                        .map(M3WorldTickDomainTrace.Domain::id)
                        .toList());
        assertEquals(2047, M3WorldOwnership.KNOWN_DOMAIN_MASK);
    }

    @Test
    void admitsOnlyThePinnedTimeDomainAsRustOwned() {
        String[] fields = {
            "minecraft:overworld", "4", "2043",
            "minecraft:the_nether", "0", "2047"
        };
        M3WorldOwnership owners = M3WorldOwnership.decodePermitFields(fields, 0, 2);
        assertEquals(4, owners.assignmentFor("minecraft:overworld").rustOwnedMask());
        assertEquals(2043, owners.assignmentFor("minecraft:overworld").javaOwnedMask());
        assertEquals(0, owners.assignmentFor("minecraft:the_nether").rustOwnedMask());

        for (String[] invalid : List.of(
                new String[] {"minecraft:overworld", "8", "2039"},
                new String[] {"minecraft:overworld", "4", "2047"},
                new String[] {"minecraft:overworld", "5", "2042"})) {
            assertThrows(IllegalArgumentException.class, () -> M3WorldOwnership.decodePermitFields(invalid, 0, 1));
        }
    }
}
