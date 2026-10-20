package dev.rsfabric.frontend;

/** Orders player-session cleanup, attempts every independent step, and retains failures for reporting. */
final class M3PlayerSessionCleanup {
    interface Operations {
        void disconnect() throws Throwable;

        void drainPendingTasks() throws Throwable;

        void handleDisconnection() throws Throwable;

        void removePlayer() throws Throwable;

        void releaseChannel() throws Throwable;

        void reportFailure(String message) throws Throwable;

        void finishGeneration() throws Throwable;
    }

    private M3PlayerSessionCleanup() {}

    static Throwable run(Operations operations) {
        return run(operations, true);
    }

    static Throwable run(Operations operations, boolean handleDisconnection) {
        Throwable failure = null;
        failure = attempt(failure, "disconnect connection", operations::disconnect);
        failure = attempt(failure, "drain embedded channel tasks", operations::drainPendingTasks);
        if (handleDisconnection) {
            failure = attempt(failure, "handle connection disconnection", operations::handleDisconnection);
        }
        failure = attempt(failure, "remove Java player", operations::removePlayer);
        failure = attempt(failure, "release embedded channel", operations::releaseChannel);
        if (failure != null) {
            Throwable priorFailure = failure;
            failure = attempt(
                    failure,
                    "report cleanup failure to Rust",
                    () -> operations.reportFailure(describe(priorFailure)));
        }
        Throwable finishFailure = attempt(null, "finish player-session generation", operations::finishGeneration);
        if (finishFailure != null) {
            if (failure == null) {
                failure = finishFailure;
            } else {
                failure.addSuppressed(finishFailure);
            }
            Throwable finalFailure = failure;
            failure = attempt(
                    failure,
                    "report generation-close failure to Rust",
                    () -> operations.reportFailure(describe(finalFailure)));
        }
        return failure;
    }

    private static Throwable attempt(Throwable previousFailure, String operation, OperationsAction action) {
        try {
            action.run();
        } catch (Throwable failure) {
            IllegalStateException described = new IllegalStateException(
                    "M3 player-session cleanup failed during " + operation, failure);
            if (previousFailure == null) {
                return described;
            }
            previousFailure.addSuppressed(described);
        }
        return previousFailure;
    }

    static String describe(Throwable failure) {
        StringBuilder description = new StringBuilder(String.valueOf(failure.getMessage()));
        Throwable cause = failure.getCause();
        if (cause != null) {
            description.append("; cause=").append(cause.getClass().getSimpleName()).append(':')
                    .append(cause.getMessage());
        }
        for (Throwable suppressed : failure.getSuppressed()) {
            description.append("; ").append(suppressed.getMessage());
        }
        String result = description.toString().replace('\n', ' ');
        return result.length() <= 1024 ? result : result.substring(0, 1024);
    }

    @FunctionalInterface
    private interface OperationsAction {
        void run() throws Throwable;
    }
}
