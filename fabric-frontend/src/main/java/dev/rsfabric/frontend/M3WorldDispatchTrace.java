package dev.rsfabric.frontend;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Validates the ordered ServerWorld.tick calls in one pinned MinecraftServer.tickWorlds pass. */
public final class M3WorldDispatchTrace {
    public record WorldRef(Object instance, String dimensionId) {
        public WorldRef {
            if (instance == null || dimensionId == null || dimensionId.isBlank()) {
                throw new IllegalArgumentException("M3 world dispatch requires a live world and dimension id");
            }
        }
    }

    private M3WorldDispatchTrace() {}

    /** One logical tick's exact server and loaded-world identity/order contract. */
    public static final class State {
        private Object server;
        private final long sequence;
        private List<WorldRef> expectedWorlds = List.of();
        private int nextWorld;
        private WorldRef activeWorld;
        private boolean dispatchStarted;
        private boolean failed;
        private boolean complete;

        public State(Object server, long sequence) {
            if (server == null || sequence <= 0) {
                throw new IllegalArgumentException("M3 world dispatch requires an exact server and sequence");
            }
            this.server = server;
            this.sequence = sequence;
        }

        public boolean begin(Object currentServer, List<WorldRef> worlds) {
            if (!matchesServer(currentServer)
                    || dispatchStarted
                    || worlds == null
                    || worlds.isEmpty()
                    || activeWorld != null
                    || failed
                    || complete) {
                fail();
                return false;
            }

            Set<String> dimensions = new HashSet<>();
            Set<Object> instances = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (WorldRef world : worlds) {
                if (world == null
                        || world.instance() == null
                        || world.dimensionId() == null
                        || world.dimensionId().isBlank()
                        || !dimensions.add(world.dimensionId())
                        || !instances.add(world.instance())) {
                    fail();
                    return false;
                }
            }

            expectedWorlds = List.copyOf(worlds);
            dispatchStarted = true;
            return true;
        }

        public boolean beginWorld(Object currentServer, Object currentWorld, String dimensionId) {
            if (!matchesServer(currentServer)
                    || !dispatchStarted
                    || currentWorld == null
                    || dimensionId == null
                    || activeWorld != null
                    || nextWorld >= expectedWorlds.size()
                    || failed
                    || complete) {
                fail();
                return false;
            }

            WorldRef expected = expectedWorlds.get(nextWorld);
            if (expected.instance() != currentWorld || !expected.dimensionId().equals(dimensionId)) {
                fail();
                return false;
            }
            activeWorld = expected;
            return true;
        }

        public boolean endWorld(Object currentServer, Object currentWorld, String dimensionId) {
            if (!matchesServer(currentServer)
                    || activeWorld == null
                    || activeWorld.instance() != currentWorld
                    || !activeWorld.dimensionId().equals(dimensionId)
                    || failed
                    || complete) {
                fail();
                return false;
            }
            activeWorld = null;
            nextWorld++;
            return true;
        }

        public boolean complete(Object currentServer) {
            if (!matchesServer(currentServer)
                    || !dispatchStarted
                    || activeWorld != null
                    || nextWorld != expectedWorlds.size()
                    || failed
                    || complete) {
                fail();
                return false;
            }
            complete = true;
            clearWorldReferences();
            return true;
        }

        public int nextWorldIndex() {
            return nextWorld;
        }

        public int activeWorldIndex() {
            return activeWorld == null ? -1 : nextWorld;
        }

        public List<String> expectedDimensions() {
            List<String> result = new ArrayList<>(expectedWorlds.size());
            for (WorldRef world : expectedWorlds) {
                result.add(world.dimensionId());
            }
            return List.copyOf(result);
        }

        public long sequence() {
            return sequence;
        }

        public void abort() {
            fail();
        }

        private boolean matchesServer(Object currentServer) {
            return server != null && server == currentServer;
        }

        private void fail() {
            failed = true;
            clearWorldReferences();
        }

        private void clearWorldReferences() {
            server = null;
            expectedWorlds = List.of();
            activeWorld = null;
        }
    }
}
