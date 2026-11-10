package dev.rsfabric.frontend;

import java.util.concurrent.atomic.AtomicReference;

/** Linearizes off-thread callback failures with snapshot, tick-ACK, and persistence-release admission. */
final class M3PlayerInventoryCallbackAdmission {
    record Failure(Object server, String reason) {}
    private enum PersistenceAdmission {
        NONE,
        FENCE_RELEASE,
        REPLAY_START
    }

    private record AdmissionState(
            Failure failure,
            Object persistenceServer,
            long persistenceSequence,
            PersistenceAdmission persistenceAdmission) {}

    @FunctionalInterface
    interface BridgeCall {
        boolean run() throws ReflectiveOperationException;
    }

    private final AtomicReference<AdmissionState> admissionState =
            new AtomicReference<>(new AdmissionState(null, null, 0, PersistenceAdmission.NONE));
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
            Object persistenceServer = current.persistenceServer() == server ? server : null;
            long persistenceSequence = persistenceServer == null ? 0 : current.persistenceSequence();
            PersistenceAdmission persistenceAdmission = persistenceServer == null
                    ? PersistenceAdmission.NONE
                    : current.persistenceAdmission();
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(next, persistenceServer, persistenceSequence, persistenceAdmission))) {
                return;
            }
        }
    }

    synchronized boolean recordWorldSnapshot(Object server, long sequence, BridgeCall record)
            throws ReflectiveOperationException {
        if (!admitWorldSnapshot(server)) {
            Failure failure = failureFor(server);
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=java_admission sequence=%d reason=%s%n",
                    sequence,
                    failure == null ? "admission-rejected" : failure.reason());
            return false;
        }
        if (!record.run()) {
            Failure failure = failureFor(server);
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=bridge_return sequence=%d reason=%s%n",
                    sequence,
                    failure == null ? "bridge-returned-false" : failure.reason());
            return false;
        }
        submittedSnapshotServer = server;
        submittedSnapshotSequence = sequence;
        Failure failure = failureFor(server);
        if (failure != null) {
            System.err.printf(
                    "RS_FABRIC_M3_WORLD_SNAPSHOT_REJECTED stage=post_bridge_admission sequence=%d reason=%s%n",
                    sequence,
                    failure.reason());
            return false;
        }
        return true;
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
        // Retain the submitted sequence through post-ACK persistence admission so a
        // callback failure published after ACK admission can invalidate the right receipt.
        return acknowledge.run();
    }

    boolean admitPostCommitPersistenceRelease(Object server, long sequence) {
        requirePersistenceAdmission(server, sequence);
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure != null && currentFailure.server() == server) {
                return false;
            }
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(
                            currentFailure, server, sequence, PersistenceAdmission.FENCE_RELEASE))) {
                return true;
            }
        }
    }

    boolean admitPostCommitPersistenceReplayStart(Object server, long sequence) {
        requirePersistenceAdmission(server, sequence);
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            if (currentFailure != null && currentFailure.server() == server) {
                return false;
            }
            if (current.persistenceServer() != server
                    || current.persistenceSequence() != sequence
                    || current.persistenceAdmission() != PersistenceAdmission.FENCE_RELEASE) {
                return false;
            }
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(currentFailure, server, sequence, PersistenceAdmission.REPLAY_START))) {
                return true;
            }
        }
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
            boolean clearFailure = currentFailure != null && currentFailure.server() != server;
            boolean clearPersistence = current.persistenceServer() != null && current.persistenceServer() != server;
            if (!clearFailure && !clearPersistence) {
                return;
            }
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(
                            clearFailure ? null : currentFailure,
                            clearPersistence ? null : current.persistenceServer(),
                            clearPersistence ? 0 : current.persistenceSequence(),
                            clearPersistence ? PersistenceAdmission.NONE : current.persistenceAdmission()))) {
                return;
            }
        }
    }

    private void clearFailureForServer(Object server) {
        while (true) {
            AdmissionState current = admissionState.get();
            Failure currentFailure = current.failure();
            boolean removeFailure = currentFailure != null && currentFailure.server() == server;
            boolean removePersistence = current.persistenceServer() == server;
            if (!removeFailure && !removePersistence) {
                return;
            }
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(
                            removeFailure ? null : currentFailure,
                            removePersistence ? null : current.persistenceServer(),
                            removePersistence ? 0 : current.persistenceSequence(),
                            removePersistence ? PersistenceAdmission.NONE : current.persistenceAdmission()))) {
                return;
            }
        }
    }

    private static void requirePersistenceAdmission(Object server, long sequence) {
        if (server == null || sequence <= 0) {
            throw new IllegalArgumentException("post-commit persistence admission requires a server and sequence");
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
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(
                            currentFailure,
                            current.persistenceServer(),
                            current.persistenceSequence(),
                            current.persistenceAdmission()))) {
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
            if (admissionState.compareAndSet(
                    current,
                    new AdmissionState(
                            currentFailure,
                            current.persistenceServer(),
                            current.persistenceSequence(),
                            current.persistenceAdmission()))) {
                return true;
            }
        }
    }
}
