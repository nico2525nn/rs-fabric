package dev.rsfabric.frontend;

/** Linearizes off-thread callback failures with world-snapshot and tick-ACK admission. */
final class M3PlayerInventoryCallbackAdmission {
    record Failure(Object server, String reason) {}

    @FunctionalInterface
    interface BridgeCall {
        boolean run() throws ReflectiveOperationException;
    }

    private Failure failure;
    private Object submittedSnapshotServer;
    private long submittedSnapshotSequence;

    synchronized Failure failureFor(Object server) {
        return failure != null && failure.server() == server ? failure : null;
    }

    synchronized void latchFailure(Object server, String reason) {
        if (server == null) {
            throw new IllegalArgumentException("inventory callback failure requires a server");
        }
        if (failure == null || failure.server() != server) {
            failure = new Failure(server, reason);
        }
    }

    synchronized boolean recordWorldSnapshot(Object server, long sequence, BridgeCall record)
            throws ReflectiveOperationException {
        if (failureFor(server) != null || !record.run()) {
            return false;
        }
        submittedSnapshotServer = server;
        submittedSnapshotSequence = sequence;
        return true;
    }

    synchronized boolean acknowledgeTick(
            Object server,
            long sequence,
            boolean missingSnapshotMustFail,
            BridgeCall acknowledge)
            throws ReflectiveOperationException {
        if (failureFor(server) != null
                && (snapshotWasSubmitted(server, sequence) || !missingSnapshotMustFail)) {
            return false;
        }
        boolean acknowledged = acknowledge.run();
        if (acknowledged && snapshotWasSubmitted(server, sequence)) {
            submittedSnapshotServer = null;
            submittedSnapshotSequence = 0;
        }
        return acknowledged;
    }

    synchronized boolean snapshotWasSubmitted(Object server, long sequence) {
        return submittedSnapshotServer == server && submittedSnapshotSequence == sequence;
    }

    synchronized void bindServer(Object server) {
        if (failure != null && failure.server() != server) {
            failure = null;
        }
        if (submittedSnapshotServer != null && submittedSnapshotServer != server) {
            submittedSnapshotServer = null;
            submittedSnapshotSequence = 0;
        }
    }

    synchronized void clearServer(Object server) {
        if (failure != null && failure.server() == server) {
            failure = null;
        }
        if (submittedSnapshotServer == server) {
            submittedSnapshotServer = null;
            submittedSnapshotSequence = 0;
        }
    }
}
