package dev.rsfabric.frontend;

/** Guards the Java-owned Minecraft time-properties object while an opt-in Rust time owner is active. */
final class M3WorldTimeWriteGuard {
    enum Field {
        GAME_TIME,
        DAY_TIME
    }

    private static final class Ownership {
        private final Object server;
        private final Object properties;
        private final Thread serverThread;
        private final java.util.concurrent.atomic.AtomicReference<String> rejection =
                new java.util.concurrent.atomic.AtomicReference<>();
        private volatile long sequence;
        private volatile long expectedGameTime;
        private volatile long expectedDayTime;

        private Ownership(
                Object server,
                Object properties,
                Thread serverThread,
                long sequence,
                long expectedGameTime,
                long expectedDayTime) {
            this.server = server;
            this.properties = properties;
            this.serverThread = serverThread;
            this.sequence = sequence;
            this.expectedGameTime = expectedGameTime;
            this.expectedDayTime = expectedDayTime;
        }
    }

    private static final class Permit {
        private final Ownership ownership;
        private final Field field;
        private final long value;
        private boolean consumed;

        private Permit(Ownership ownership, Field field, long value) {
            this.ownership = ownership;
            this.field = field;
            this.value = value;
        }
    }

    private final ThreadLocal<Permit> currentPermit = new ThreadLocal<>();
    private volatile Ownership ownership;

    synchronized boolean activate(
            Object server,
            Object properties,
            long sequence,
            long gameTime,
            long dayTime,
            Thread serverThread) {
        if (server == null || properties == null || sequence <= 0 || serverThread == null) {
            return false;
        }
        Ownership current = ownership;
        if (current == null) {
            ownership = new Ownership(server, properties, serverThread, sequence, gameTime, dayTime);
            return true;
        }
        if (current.server != server
                || current.properties != properties
                || current.serverThread != serverThread
                || current.rejection.get() != null
                || currentPermit.get() != null) {
            return false;
        }
        if (current.expectedGameTime != gameTime || current.expectedDayTime != dayTime) {
            current.rejection.compareAndSet(null, "world-time-state-changed-between-ticks");
            return false;
        }
        current.sequence = sequence;
        current.expectedGameTime = gameTime;
        current.expectedDayTime = dayTime;
        return true;
    }

    /** Returns false for every write except the exact one-shot Rust commit permit. */
    boolean authorize(Object properties, Field field, long value, Thread callingThread) {
        Ownership current = ownership;
        if (current == null || current.properties != properties) {
            return true;
        }
        Permit permit = currentPermit.get();
        if (current.rejection.get() == null
                && permit != null
                && permit.ownership == current
                && permit.field == field
                && permit.value == value
                && callingThread == current.serverThread
                && !permit.consumed) {
            permit.consumed = true;
            currentPermit.remove();
            return true;
        }
        current.rejection.compareAndSet(null, "unauthorized-" + field.name().toLowerCase(java.util.Locale.ROOT));
        return false;
    }

    boolean writeFromRust(Object server, Object properties, Field field, long value, Runnable write) {
        Ownership current = ownership;
        if (current == null
                || current.server != server
                || current.properties != properties
                || current.serverThread != Thread.currentThread()
                || current.rejection.get() != null
                || currentPermit.get() != null) {
            return false;
        }
        Permit permit = new Permit(current, field, value);
        currentPermit.set(permit);
        try {
            write.run();
        } finally {
            currentPermit.remove();
        }
        if (!permit.consumed || current.rejection.get() != null) {
            return false;
        }
        if (field == Field.GAME_TIME) {
            current.expectedGameTime = value;
        } else {
            current.expectedDayTime = value;
        }
        return true;
    }

    boolean matches(Object properties, long sequence, long gameTime, long dayTime) {
        Ownership current = ownership;
        return current != null
                && current.properties == properties
                && current.sequence == sequence
                && current.rejection.get() == null
                && current.expectedGameTime == gameTime
                && current.expectedDayTime == dayTime;
    }

    boolean rejected(Object server, long sequence) {
        Ownership current = ownership;
        return current != null
                && current.server == server
                && current.sequence == sequence
                && current.rejection.get() != null;
    }

    String rejection(Object server, long sequence) {
        Ownership current = ownership;
        return current != null && current.server == server && current.sequence == sequence
                ? current.rejection.get()
                : null;
    }

    boolean reject(Object server, long sequence, String reason) {
        Ownership current = ownership;
        return current != null
                && current.server == server
                && current.sequence == sequence
                && current.rejection.compareAndSet(null, reason);
    }

    String rejection(Object server) {
        Ownership current = ownership;
        return current != null && current.server == server ? current.rejection.get() : null;
    }

    Object serverFor(Object properties) {
        Ownership current = ownership;
        return current != null && current.properties == properties ? current.server : null;
    }

    long sequence(Object server) {
        Ownership current = ownership;
        return current != null && current.server == server ? current.sequence : 0;
    }

    synchronized void clear(Object server) {
        Ownership current = ownership;
        if (current != null && current.server == server) {
            ownership = null;
            currentPermit.remove();
        }
    }

    synchronized void clear() {
        ownership = null;
        currentPermit.remove();
    }
}
