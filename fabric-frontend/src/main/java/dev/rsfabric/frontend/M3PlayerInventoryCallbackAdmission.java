package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicReference;

/** Linearizes off-thread callback failures with world-snapshot and tick-ACK admission. */
final class M3PlayerInventoryCallbackAdmission {
    record Failure(Object server, String reason) {}
    private record AdmissionState(Failure failure) {}

    @FunctionalInterface
    interface BridgeCall {
        boolean run() throws ReflectiveOperationException;
    }

    private final AtomicReference<AdmissionState> admissionState =
            new AtomicReference<>(new AdmissionState(null));
    private Object submittedSnapshotServer;
    private long submittedSnapshotSequence;

    Failure failureFor(Object server) {
        Failure observed = admissionState.get().failure();
        return observed != null && observed.server() == server ? observed : null;
    }

    void latchFailure(Object server, String reason) {
        if (server == null) {
            throw new IllegalArgumentException("inventory callback failure requires a server");
        }
        Failure next = new Failure(server, reason);
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure != null && currentFailure.server() == server) {
                return;
            }
            if (admissionState.compareAndSet(current, new AdmissionState(next))) {
                return;
            }
        }
    }

    synchronized boolean recordWorldSnapshot(Object server, long sequence, BridgeCall record)
            throws ReflectiveOperationException {
        if (!admitWorldSnapshot(server) || !record.run()) {
            return false;
        }
        submittedSnapshotServer = server;
        submittedSnapshotSequence = sequence;
        return failureFor(server) == null;
    }

    synchronized boolean acknowledgeTick(
            Object server,
            long sequence,
            boolean missingSnapshotMustFail,
            BridgeCall acknowledge)
            throws ReflectiveOperationException {
        if (!admitTickAcknowledgement(server, sequence, missingSnapshotMustFail)) {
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
        clearFailureForOtherServer(server);
        if (submittedSnapshotServer != null && submittedSnapshotServer != server) {
            submittedSnapshotServer = null;
            submittedSnapshotSequence = 0;
        }
    }

    synchronized void clearServer(Object server) {
        clearFailureForServer(server);
        if (submittedSnapshotServer == server) {
            submittedSnapshotServer = null;
            submittedSnapshotSequence = 0;
        }
    }

    private void clearFailureForOtherServer(Object server) {
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure == null || currentFailure.server() == server) {
                return;
            }
            if (admissionState.compareAndSet(current, new AdmissionState(null))) {
                return;
            }
        }
    }

    private void clearFailureForServer(Object server) {
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure == null || currentFailure.server() != server) {
                return;
            }
            if (admissionState.compareAndSet(current, new AdmissionState(null))) {
                return;
            }
        }
    }

    private boolean admitWorldSnapshot(Object server) {
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure != null && currentFailure.server() == server) {
                return false;
            }
            // Replacing the reference is the CAS admission point shared with lock-free failure publication.
            if (admissionState.compareAndSet(current, new AdmissionState(currentFailure))) {
                return true;
            }
        }
    }

    private boolean admitTickAcknowledgement(
            Object server, long sequence, boolean missingSnapshotMustFail) {
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure != null
                    && currentFailure.server() == server
                    && (snapshotWasSubmitted(server, sequence) || !missingSnapshotMustFail)) {
                return false;
            }
            // If the failure CAS wins first, this CAS retries and rejects the bridge call.
            if (admissionState.compareAndSet(current, new AdmissionState(currentFailure))) {
                return true;
            }
        }
    }
}
