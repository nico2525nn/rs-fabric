package dev.rsfabric.frontend;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Blocks persistence of an M3 world whose rejected live mutation could not be rolled back. */
public final class M3UnsafeWorldSaveGuard {
    private static final List<BlockedWorld> BLOCKED_WORLDS = new ArrayList<>();

    private static final class BlockedWorld {
        private final WeakReference<Object> server;
        private final WeakReference<Object> world;

        private BlockedWorld(Object server, Object world) {
            this.server = new WeakReference<>(server);
            this.world = new WeakReference<>(world);
        }

        private boolean matches(Object candidateServer, Object candidateWorld) {
            return server.get() == candidateServer && world.get() == candidateWorld;
        }

        private boolean isCollected() {
            return server.get() == null || world.get() == null;
        }
    }

    private M3UnsafeWorldSaveGuard() {}

    public static synchronized void preventWorldSave(Object server, Object world) {
        if (server == null || world == null) {
            throw new IllegalArgumentException("unsafe world-save guard requires the exact server and world");
        }
        discardCollectedWorlds();
        if (BLOCKED_WORLDS.stream().noneMatch(blocked -> blocked.matches(server, world))) {
            BLOCKED_WORLDS.add(new BlockedWorld(server, world));
        }
    }

    public static synchronized boolean shouldSkipWorldSave(Object server, Object world) {
        discardCollectedWorlds();
        return BLOCKED_WORLDS.stream().anyMatch(blocked -> blocked.matches(server, world));
    }

    private static void discardCollectedWorlds() {
        for (Iterator<BlockedWorld> blocked = BLOCKED_WORLDS.iterator(); blocked.hasNext(); ) {
            if (blocked.next().isCollected()) {
                blocked.remove();
            }
        }
    }
}
