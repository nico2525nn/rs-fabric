package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.Properties;
import org.junit.jupiter.api.Test;

final class Phase8ServerReadinessBridgeTest {
    @Test
    void canonicalPropertiesDigestIsOrderIndependentAndCoversUtf16Values() {
        Properties first = new Properties();
        first.setProperty("z", "last");
        first.setProperty("a", "phase8雪");
        Properties reordered = new Properties();
        reordered.setProperty("a", "phase8雪");
        reordered.setProperty("z", "last");
        Properties changed = new Properties();
        changed.setProperty("a", "phase8雪");
        changed.setProperty("z", "changed");

        assertEquals(
                "b3d9b5012d65e2e0dce16ed19cad4832f507c76530ce1f7a6373c9133d5a7a27",
                Phase8ServerReadinessBridge.canonicalDigest(first));
        assertEquals(
                Phase8ServerReadinessBridge.canonicalDigest(first),
                Phase8ServerReadinessBridge.canonicalDigest(reordered));
        assertNotEquals(
                Phase8ServerReadinessBridge.canonicalDigest(first),
                Phase8ServerReadinessBridge.canonicalDigest(changed));
    }
}
