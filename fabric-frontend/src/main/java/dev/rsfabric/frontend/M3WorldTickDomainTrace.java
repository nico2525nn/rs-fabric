package dev.rsfabric.frontend;

import java.util.List;

/** Ordered selected Minecraft 1.20.1 Overworld calls traced within ServerWorld.tick. */
public final class M3WorldTickDomainTrace {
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

    private static final List<Domain> VANILLA_OVERWORLD_ORDER = List.of(Domain.values());

    private M3WorldTickDomainTrace() {}

    /** Per-permit trace. It accepts conditional vanilla phases only where the pinned body skips them. */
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
            if (nextDomain >= VANILLA_OVERWORLD_ORDER.size() || VANILLA_OVERWORLD_ORDER.get(nextDomain) != domain) {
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
            if (!matches(currentServer, currentWorld) || activeDomain != null || complete || failed) {
                failed = true;
                clearReferences();
                return false;
            }
            while (nextDomain < VANILLA_OVERWORLD_ORDER.size()
                    && VANILLA_OVERWORLD_ORDER.get(nextDomain).optional()) {
                nextDomain++;
            }
            complete = nextDomain == VANILLA_OVERWORLD_ORDER.size();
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

        private boolean matches(Object currentServer, Object currentWorld) {
            return server == currentServer && world == currentWorld;
        }

        private void skipOptionalDomainsUntil(Domain domain) {
            while (nextDomain < VANILLA_OVERWORLD_ORDER.size()) {
                Domain expected = VANILLA_OVERWORLD_ORDER.get(nextDomain);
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
}
