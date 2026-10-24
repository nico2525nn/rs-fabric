package dev.rsfabric.frontend;

import java.util.UUID;

/** Guards the Java time-properties object while Rust owns its pinned time domain. */
final class M3WorldTimeWriteGuard {
    enum Field {
        GAME_TIME,
        DAY_TIME
    }

    private enum PermitKind {
        RUST,
        CALLBACK,
        ROLLBACK
    }

    private static final class Ownership {
        private final Object server;
        private final Object properties;
        private final UUID worldId;
        private final UUID epoch;
        private final Thread serverThread;
        private final java.util.concurrent.atomic.AtomicReference<String> rejection =
                new java.util.concurrent.atomic.AtomicReference<>();
        private Object scheduledEvents;
        private String expectedCallbackId;
        private Object expectedCallback;
        private long expectedCallbackTime;
        private volatile long sequence;
        private volatile long expectedGameTime;
        private volatile long expectedDayTime;
        private volatile boolean callbackWriteUsed;

        private Ownership(
                Object server,
                Object properties,
                UUID worldId,
                UUID epoch,
                Thread serverThread,
                long sequence,
                long expectedGameTime,
                long expectedDayTime) {
            this.server = server;
            this.properties = properties;
            this.worldId = worldId;
            this.epoch = epoch;
            this.serverThread = serverThread;
            this.sequence = sequence;
            this.expectedGameTime = expectedGameTime;
            this.expectedDayTime = expectedDayTime;
        }
    }

    private static final class CallbackWindow {
        private final Ownership ownership;
        private final String dimension;
        private final String callbackId;
        private M3WorldTimeCallbackTransaction pendingTransaction;

        private CallbackWindow(Ownership ownership, String dimension, String callbackId) {
            this.ownership = ownership;
            this.dimension = dimension;
            this.callbackId = callbackId;
        }
    }

    private static final class Permit {
        private final Ownership ownership;
        private final Field field;
        private final long value;
        private final PermitKind kind;
        private final M3WorldTimeCallbackTransaction transaction;
        private boolean consumed;

        private Permit(
                Ownership ownership,
                Field field,
                long value,
                PermitKind kind,
                M3WorldTimeCallbackTransaction transaction) {
            this.ownership = ownership;
            this.field = field;
            this.value = value;
            this.kind = kind;
            this.transaction = transaction;
        }
    }

    private final ThreadLocal<Permit> currentPermit = new ThreadLocal<>();
    private final ThreadLocal<CallbackWindow> callbackWindow = new ThreadLocal<>();
    private volatile Ownership ownership;

    synchronized boolean activate(
            Object server,
            Object properties,
            UUID worldId,
            UUID epoch,
            long sequence,
            long gameTime,
            long dayTime,
            Thread serverThread) {
        if (server == null
                || properties == null
                || worldId == null
                || worldId.equals(new UUID(0, 0))
                || epoch == null
                || epoch.equals(new UUID(0, 0))
                || sequence <= 0
                || serverThread == null) {
            return false;
        }
        Ownership current = ownership;
        if (current == null) {
            ownership = new Ownership(server, properties, worldId, epoch, serverThread, sequence, gameTime, dayTime);
            return true;
        }
        if (current.server != server
                || current.properties != properties
                || !current.worldId.equals(worldId)
                || !current.epoch.equals(epoch)
                || current.serverThread != serverThread
                || current.rejection.get() != null
                || currentPermit.get() != null
                || callbackWindow.get() != null) {
            return false;
        }
        if (current.expectedGameTime != gameTime || current.expectedDayTime != dayTime) {
            current.rejection.compareAndSet(null, "world-time-state-changed-between-ticks");
            return false;
        }
        current.sequence = sequence;
        current.expectedGameTime = gameTime;
        current.expectedDayTime = dayTime;
        current.callbackWriteUsed = false;
        return true;
    }

    /** Consumes an exact one-shot Rust or guarded rollback setter permit. */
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
            if (permit.kind != PermitKind.CALLBACK) {
                currentPermit.remove();
            }
            return true;
        }
        CallbackWindow window = callbackWindow.get();
        if (current.rejection.get() == null
                && window != null
                && window.ownership == current
                && current.serverThread == callingThread) {
            // The applier will ask Rust for an exact transaction before admitting this setter.
            return false;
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
        Permit permit = new Permit(current, field, value, PermitKind.RUST, null);
        currentPermit.set(permit);
        try {
            write.run();
        } finally {
            currentPermit.remove();
        }
        if (!permit.consumed || current.rejection.get() != null) {
            return false;
        }
        updateExpected(current, field, value);
        return true;
    }

    synchronized boolean registerScheduledEventCallback(
            Object server,
            Object properties,
            Object scheduledEvents,
            long sequence,
            String dimension,
            String callbackId,
            Object callback,
            long callbackTime,
            long gameTime,
            long dayTime,
            Thread callingThread) {
        Ownership current = ownership;
        if (current == null
                || current.server != server
                || current.properties != properties
                || current.sequence != sequence
                || current.serverThread != callingThread
                || current.rejection.get() != null
                || current.expectedGameTime != gameTime
                || current.expectedDayTime != dayTime
                || callbackTime != gameTime
                || scheduledEvents == null
                || dimension == null
                || dimension.isEmpty()
                || !M3WorldTimeCallbackTransaction.CALLBACK_ID.equals(callbackId)
                || callback == null
                || current.expectedCallback != null
                || currentPermit.get() != null
                || callbackWindow.get() != null) {
            return false;
        }
        current.scheduledEvents = scheduledEvents;
        current.expectedCallbackId = callbackId;
        current.expectedCallback = callback;
        current.expectedCallbackTime = callbackTime;
        return true;
    }

    synchronized boolean beginScheduledEventCallback(
            Object server,
            Object scheduledEvents,
            long sequence,
            String dimension,
            String callbackId,
            Object callback,
            long callbackTime,
            Thread callingThread) {
        Ownership current = ownership;
        CallbackWindow activeWindow = callbackWindow.get();
        if (current != null
                && activeWindow != null
                && activeWindow.ownership == current
                && current.server == server
                && current.sequence == sequence
                && current.serverThread == callingThread) {
            current.rejection.compareAndSet(null, "reentrant-scheduled-event-callback");
            return false;
        }
        if (current == null
                || current.server != server
                || current.scheduledEvents != scheduledEvents
                || current.sequence != sequence
                || current.serverThread != callingThread
                || current.rejection.get() != null
                || dimension == null
                || !dimension.equals("minecraft:overworld")
                || current.expectedCallbackId == null
                || current.expectedCallback == null
                || currentPermit.get() != null
                || activeWindow != null
                || !java.util.Objects.equals(current.expectedCallbackId, callbackId)
                || current.expectedCallback != callback
                || current.expectedCallbackTime != callbackTime) {
            return false;
        }
        current.expectedCallbackId = null;
        current.expectedCallback = null;
        current.expectedCallbackTime = 0;
        callbackWindow.set(new CallbackWindow(current, dimension, callbackId));
        return true;
    }

    boolean scheduledEventCallbackActive(
            Object server, Object properties, long sequence, String dimension, Thread callingThread) {
        Ownership current = ownership;
        CallbackWindow window = callbackWindow.get();
        return current != null
                && window != null
                && window.ownership == current
                && current.server == server
                && current.properties == properties
                && current.sequence == sequence
                && current.serverThread == callingThread
                && window.dimension.equals(dimension)
                && current.rejection.get() == null;
    }

    String scheduledEventCallbackId(
            Object server, Object properties, long sequence, String dimension, Thread callingThread) {
        Ownership current = ownership;
        CallbackWindow window = callbackWindow.get();
        return current != null
                        && window != null
                        && window.ownership == current
                        && current.server == server
                        && current.properties == properties
                        && current.sequence == sequence
                        && current.serverThread == callingThread
                        && window.dimension.equals(dimension)
                        && current.rejection.get() == null
                ? window.callbackId
                : null;
    }

    boolean scheduledEventCallbacksComplete(Object server, long sequence, Thread callingThread) {
        Ownership current = ownership;
        boolean complete = current != null
                && current.server == server
                && current.sequence == sequence
                && current.serverThread == callingThread
                && current.expectedCallback == null
                && callbackWindow.get() == null
                && currentPermit.get() == null
                && current.rejection.get() == null;
        if (complete) {
            current.scheduledEvents = null;
        }
        return complete;
    }

    boolean prepareCallbackWrite(
            Object server,
            Object properties,
            M3WorldTimeCallbackTransaction transaction,
            Field field,
            long requestedValue,
            Thread callingThread) {
        Ownership current = ownership;
        CallbackWindow window = callbackWindow.get();
        if (current == null
                || window == null
                || window.ownership != current
                || current.server != server
                || current.properties != properties
                || current.serverThread != callingThread
                || current.rejection.get() != null
                || currentPermit.get() != null
                || window.pendingTransaction != null
                || current.callbackWriteUsed
                || transaction == null
                || !transaction.worldId().equals(current.worldId)
                || !transaction.epoch().equals(current.epoch)
                || transaction.sequence() != current.sequence
                || transaction.operationSequence() != 1
                || !transaction.dimension().equals(window.dimension)
                || !transaction.callbackId().equals(window.callbackId)
                || transaction.field() != javaField(field)
                || transaction.after() != requestedValue
                || transaction.before() != expectedValue(current, field)) {
            return false;
        }
        window.pendingTransaction = transaction;
        currentPermit.set(new Permit(current, field, requestedValue, PermitKind.CALLBACK, transaction));
        return true;
    }

    M3WorldTimeCallbackTransaction takeCompletedCallbackWrite(
            Object properties, Field field, long value, Thread callingThread) {
        Ownership current = ownership;
        Permit permit = currentPermit.get();
        if (current == null || current.properties != properties || permit == null || permit.kind != PermitKind.CALLBACK) {
            return null;
        }
        currentPermit.remove();
        if (permit.ownership != current
                || !permit.consumed
                || permit.field != field
                || permit.value != value
                || callingThread != current.serverThread) {
            current.rejection.compareAndSet(null, "world-time-callback-write-receipt-mismatch");
            return null;
        }
        return permit.transaction;
    }

    boolean commitCallbackWrite(
            Object properties,
            M3WorldTimeCallbackTransaction transaction,
            long observedValue) {
        Ownership current = ownership;
        CallbackWindow window = callbackWindow.get();
        if (current == null
                || window == null
                || window.ownership != current
                || current.properties != properties
                || current.serverThread != Thread.currentThread()
                || current.rejection.get() != null
                || window.pendingTransaction != transaction
                || current.callbackWriteUsed
                || observedValue != transaction.after()
                || expectedValue(current, guardField(transaction.field())) != transaction.before()) {
            return false;
        }
        updateExpected(current, guardField(transaction.field()), observedValue);
        current.callbackWriteUsed = true;
        window.pendingTransaction = null;
        return true;
    }

    boolean rollbackCallbackWrite(
            Object properties, M3WorldTimeCallbackTransaction transaction, Runnable rollback) {
        Ownership current = ownership;
        CallbackWindow window = callbackWindow.get();
        if (current == null
                || window == null
                || window.ownership != current
                || current.properties != properties
                || current.serverThread != Thread.currentThread()
                || window.pendingTransaction != transaction
                || currentPermit.get() != null) {
            return false;
        }
        Field field = guardField(transaction.field());
        Permit permit = new Permit(current, field, transaction.before(), PermitKind.ROLLBACK, null);
        currentPermit.set(permit);
        try {
            rollback.run();
        } finally {
            currentPermit.remove();
        }
        if (!permit.consumed) {
            return false;
        }
        window.pendingTransaction = null;
        return true;
    }

    synchronized boolean endScheduledEventCallback(Object server, long sequence, Thread callingThread) {
        CallbackWindow window = callbackWindow.get();
        callbackWindow.remove();
        return window != null
                && window.ownership.server == server
                && window.ownership.sequence == sequence
                && window.ownership.serverThread == callingThread
                && window.pendingTransaction == null
                && currentPermit.get() == null;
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
            callbackWindow.remove();
        }
    }

    synchronized void clear() {
        ownership = null;
        currentPermit.remove();
        callbackWindow.remove();
    }

    private static void updateExpected(Ownership ownership, Field field, long value) {
        if (field == Field.GAME_TIME) {
            ownership.expectedGameTime = value;
        } else {
            ownership.expectedDayTime = value;
        }
    }

    private static long expectedValue(Ownership ownership, Field field) {
        return field == Field.GAME_TIME ? ownership.expectedGameTime : ownership.expectedDayTime;
    }

    private static M3TickTransactionApplier.WorldTimeField javaField(Field field) {
        return field == Field.GAME_TIME
                ? M3TickTransactionApplier.WorldTimeField.GAME_TIME
                : M3TickTransactionApplier.WorldTimeField.DAY_TIME;
    }

    private static Field guardField(M3TickTransactionApplier.WorldTimeField field) {
        return field == M3TickTransactionApplier.WorldTimeField.GAME_TIME
                ? Field.GAME_TIME
                : Field.DAY_TIME;
    }
}
