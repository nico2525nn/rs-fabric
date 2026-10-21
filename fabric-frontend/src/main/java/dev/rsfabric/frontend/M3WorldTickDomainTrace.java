package dev.rsfabric.frontend;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Ordered selected Minecraft 1.20.1 calls traced within each captured ServerWorld.tick. */
public final class M3WorldTickDomainTrace {
    private static final int VANILLA_IDLE_TIMEOUT_LIMIT = 300;

    /**
     * ServerWorld.tick compares the pre-increment counter against 300, then returns with the counter incremented.
     * Therefore the entity calls are skipped only when the value observed at RETURN is greater than 300.
     */
    public static boolean entityDomainsSkippedByIdleTimeout(int idleTimeoutAtReturn) {
        return idleTimeoutAtReturn > VANILLA_IDLE_TIMEOUT_LIMIT;
    }

    public enum Domain {
        WORLD_BORDER("world_border", false),
        WEATHER("weather", false),
        TIME("time", false),
        BLOCK_TICKS("block_ticks", true),
        FLUID_TICKS("fluid_ticks", true),
        RAIDS("raids", false),
        CHUNK_MANAGEMENT("chunk_management", false),
        BLOCK_EVENTS("block_events", false),
        ENTITIES("entities", true),
        BLOCK_ENTITIES("block_entities", true),
        ENTITY_MANAGEMENT("entity_management", false);

        private final String id;
        private final boolean optional;

        Domain(String id, boolean optional) {
            this.id = id;
            this.optional = optional;
        }

        public String id() {
            return id;
        }

        boolean optional() {
            return optional;
        }
    }

    private static final List<Domain> PINNED_SERVER_WORLD_ORDER = List.of(Domain.values());

    private M3WorldTickDomainTrace() {}

    /** Per-world, per-permit trace. It accepts only the conditional omissions in the pinned body. */
    public static final class State {
        private Object server;
        private Object world;
        private final long sequence;
        private final boolean[] completed = new boolean[Domain.values().length];
        private int nextDomain;
        private Domain activeDomain;
        private boolean failed;
        private boolean complete;

        public State(Object server, Object world, long sequence) {
            if (server == null || world == null || sequence <= 0) {
                throw new IllegalArgumentException("M3 world-domain trace requires an exact server, world, and sequence");
            }
            this.server = server;
            this.world = world;
            this.sequence = sequence;
        }

        public boolean begin(Object currentServer, Object currentWorld, Domain domain) {
            if (!matches(currentServer, currentWorld) || domain == null || activeDomain != null || complete || failed) {
                failed = true;
                clearReferences();
                return false;
            }
            skipOptionalDomainsUntil(domain);
            if (nextDomain >= PINNED_SERVER_WORLD_ORDER.size()
                    || PINNED_SERVER_WORLD_ORDER.get(nextDomain) != domain) {
                failed = true;
                clearReferences();
                return false;
            }
            activeDomain = domain;
            return true;
        }

        public boolean end(Object currentServer, Object currentWorld, Domain domain) {
            if (!matches(currentServer, currentWorld)
                    || domain == null
                    || activeDomain != domain
                    || complete
                    || failed) {
                failed = true;
                clearReferences();
                return false;
            }
            completed[domain.ordinal()] = true;
            activeDomain = null;
            nextDomain++;
            return true;
        }

        public boolean complete(Object currentServer, Object currentWorld) {
            return complete(currentServer, currentWorld, false, false);
        }

        /**
         * Completes only when omitted optional domains match the pinned branches. The flags are sampled at
         * the pinned ServerWorld.tick return injection: debug-world state and the entity skip branch.
         */
        public boolean complete(
                Object currentServer,
                Object currentWorld,
                boolean debugWorld,
                boolean entityDomainsSkippedByIdleTimeout) {
            if (!matches(currentServer, currentWorld) || activeDomain != null || complete || failed) {
                failed = true;
                clearReferences();
                return false;
            }
            while (nextDomain < PINNED_SERVER_WORLD_ORDER.size()
                    && PINNED_SERVER_WORLD_ORDER.get(nextDomain).optional()) {
                nextDomain++;
            }
            boolean blockTicksMatchDebugWorld = completed[Domain.BLOCK_TICKS.ordinal()] == !debugWorld
                    && completed[Domain.FLUID_TICKS.ordinal()] == !debugWorld;
            boolean entityTicksMatchIdleTimeout =
                    completed[Domain.ENTITIES.ordinal()] == !entityDomainsSkippedByIdleTimeout
                            && completed[Domain.BLOCK_ENTITIES.ordinal()] == !entityDomainsSkippedByIdleTimeout;
            complete = nextDomain == PINNED_SERVER_WORLD_ORDER.size()
                    && blockTicksMatchDebugWorld
                    && entityTicksMatchIdleTimeout;
            if (!complete) {
                failed = true;
            }
            clearReferences();
            return complete;
        }

        public boolean completed(Domain domain) {
            return domain != null && completed[domain.ordinal()];
        }

        public long sequence() {
            return sequence;
        }

        private void abandon() {
            failed = true;
            clearReferences();
        }

        private boolean matches(Object currentServer, Object currentWorld) {
            return server == currentServer && world == currentWorld;
        }

        private void skipOptionalDomainsUntil(Domain domain) {
            while (nextDomain < PINNED_SERVER_WORLD_ORDER.size()) {
                Domain expected = PINNED_SERVER_WORLD_ORDER.get(nextDomain);
                if (!expected.optional() || expected == domain) {
                    return;
                }
                nextDomain++;
            }
        }

        private void clearReferences() {
            server = null;
            world = null;
        }
    }

    /** One tick's selected-domain trace state for every exact world in the enclosing dispatch. */
    public static final class WorldSet {
        private static final class WorldTrace {
            private final String dimensionId;
            private final State state;

            private WorldTrace(String dimensionId, State state) {
                this.dimensionId = dimensionId;
                this.state = state;
            }
        }

        private Object server;
        private final long sequence;
        private final M3WorldOwnership worldOwnership;
        private final IdentityHashMap<Object, WorldTrace> pending = new IdentityHashMap<>();
        private final TreeMap<String, long[]> countsByDimension = new TreeMap<>();
        private int expectedWorldCount;
        private int completedWorldCount;
        private boolean initialized;
        private boolean failed;
        private boolean complete;

        public WorldSet(Object server, long sequence, M3WorldOwnership worldOwnership) {
            if (server == null || sequence <= 0 || worldOwnership == null) {
                throw new IllegalArgumentException("M3 world-domain set requires an exact server and sequence");
            }
            this.server = server;
            this.sequence = sequence;
            this.worldOwnership = worldOwnership;
        }

        public boolean begin(Object currentServer, List<M3WorldDispatchTrace.WorldRef> worlds) {
            if (!matchesServer(currentServer)
                    || initialized
                    || worlds == null
                    || worlds.isEmpty()
                    || failed
                    || complete) {
                fail();
                return false;
            }
            if (worlds.stream().anyMatch(world -> world == null)) {
                fail();
                return false;
            }
            try {
                worldOwnership.requireExactDimensions(
                        worlds.stream().map(M3WorldDispatchTrace.WorldRef::dimensionId).toList());
            } catch (IllegalArgumentException error) {
                fail();
                return false;
            }
            for (M3WorldDispatchTrace.WorldRef world : worlds) {
                if (world == null
                        || world.instance() == null
                        || world.dimensionId() == null
                        || world.dimensionId().isBlank()
                        || pending.containsKey(world.instance())
                        || countsByDimension.containsKey(world.dimensionId())) {
                    fail();
                    return false;
                }
                pending.put(
                        world.instance(),
                        new WorldTrace(
                                world.dimensionId(), new State(currentServer, world.instance(), sequence)));
                countsByDimension.put(world.dimensionId(), new long[Domain.values().length]);
            }
            expectedWorldCount = worlds.size();
            initialized = true;
            return true;
        }

        public boolean begin(
                Object currentServer, Object currentWorld, String dimensionId, Domain domain) {
            WorldTrace world = matchingWorld(currentServer, currentWorld, dimensionId);
            M3WorldOwnership.Assignment ownership = worldOwnership.assignmentFor(dimensionId);
            if (world == null
                    || ownership == null
                    || !ownership.javaOwns(domain)
                    || !world.state.begin(currentServer, currentWorld, domain)) {
                fail();
                return false;
            }
            return true;
        }

        public boolean end(Object currentServer, Object currentWorld, String dimensionId, Domain domain) {
            WorldTrace world = matchingWorld(currentServer, currentWorld, dimensionId);
            M3WorldOwnership.Assignment ownership = worldOwnership.assignmentFor(dimensionId);
            if (world == null
                    || ownership == null
                    || !ownership.javaOwns(domain)
                    || !world.state.end(currentServer, currentWorld, domain)) {
                fail();
                return false;
            }
            return true;
        }

        public boolean completeWorld(Object currentServer, Object currentWorld, String dimensionId) {
            return completeWorld(currentServer, currentWorld, dimensionId, false, false);
        }

        public boolean completeWorld(
                Object currentServer,
                Object currentWorld,
                String dimensionId,
                boolean debugWorld,
                boolean entityDomainsSkippedByIdleTimeout) {
            WorldTrace world = matchingWorld(currentServer, currentWorld, dimensionId);
            if (world == null
                    || !world.state.complete(
                            currentServer, currentWorld, debugWorld, entityDomainsSkippedByIdleTimeout)) {
                fail();
                return false;
            }
            long[] counts = countsByDimension.get(dimensionId);
            for (Domain domain : Domain.values()) {
                if (world.state.completed(domain)) {
                    counts[domain.ordinal()]++;
                }
            }
            pending.remove(currentWorld);
            completedWorldCount++;
            return true;
        }

        public boolean complete(Object currentServer) {
            if (!matchesServer(currentServer)
                    || !initialized
                    || !pending.isEmpty()
                    || completedWorldCount != expectedWorldCount
                    || failed
                    || complete) {
                fail();
                return false;
            }
            complete = true;
            server = null;
            return true;
        }

        public int expectedWorldCount() {
            return expectedWorldCount;
        }

        public int completedWorldCount() {
            return completedWorldCount;
        }

        public Map<String, Map<String, Long>> countsByDimension() {
            TreeMap<String, Map<String, Long>> snapshot = new TreeMap<>();
            for (Map.Entry<String, long[]> entry : countsByDimension.entrySet()) {
                TreeMap<String, Long> domainCounts = new TreeMap<>();
                for (Domain domain : Domain.values()) {
                    domainCounts.put(domain.id(), entry.getValue()[domain.ordinal()]);
                }
                snapshot.put(entry.getKey(), Collections.unmodifiableMap(domainCounts));
            }
            return Collections.unmodifiableMap(snapshot);
        }

        public long sequence() {
            return sequence;
        }

        public void abort() {
            fail();
        }

        private WorldTrace matchingWorld(Object currentServer, Object currentWorld, String dimensionId) {
            if (!matchesServer(currentServer)
                    || !initialized
                    || currentWorld == null
                    || dimensionId == null
                    || failed
                    || complete) {
                fail();
                return null;
            }
            WorldTrace world = pending.get(currentWorld);
            if (world == null || !world.dimensionId.equals(dimensionId)) {
                fail();
                return null;
            }
            return world;
        }

        private boolean matchesServer(Object currentServer) {
            return server != null && server == currentServer;
        }

        private void fail() {
            failed = true;
            for (WorldTrace world : pending.values()) {
                world.state.abandon();
            }
            pending.clear();
            server = null;
        }
    }
}
