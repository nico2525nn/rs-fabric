package dev.rsfabric.frontend;

import java.util.Objects;

/** Applies one fixture block mutation and restores its prior state unless Rust accepts its receipt. */
final class M3WorldCommitMutation {
    interface StateAccess<S> {
        S read();

        void write(S state);
    }

    @FunctionalInterface
    interface ReceiptRecorder<S> {
        boolean record(S before, S after);
    }

    record Result<S>(boolean accepted, S beforeState, S appliedState, boolean rollbackVerified, String failureReason) {}

    private M3WorldCommitMutation() {}

    static <S> Result<S> apply(StateAccess<S> world, S desiredState, ReceiptRecorder<S> receiptRecorder) {
        return apply(world, null, false, desiredState, receiptRecorder, () -> {}, () -> {}, () -> {});
    }

    static <S> Result<S> apply(
            StateAccess<S> world,
            S desiredState,
            ReceiptRecorder<S> receiptRecorder,
            Runnable onUnverifiedRollback) {
        return apply(world, null, false, desiredState, receiptRecorder, () -> {}, () -> {}, onUnverifiedRollback);
    }

    static <S> Result<S> apply(
            StateAccess<S> world,
            S expectedBeforeState,
            S desiredState,
            ReceiptRecorder<S> receiptRecorder,
            Runnable onMutationStarting,
            Runnable onVerifiedRollback,
            Runnable onUnverifiedRollback) {
        return apply(
                world,
                expectedBeforeState,
                true,
                desiredState,
                receiptRecorder,
                onMutationStarting,
                onVerifiedRollback,
                onUnverifiedRollback);
    }

    static <S> Result<S> apply(
            StateAccess<S> world,
            S desiredState,
            ReceiptRecorder<S> receiptRecorder,
            Runnable onMutationStarting,
            Runnable onVerifiedRollback,
            Runnable onUnverifiedRollback) {
        return apply(
                world,
                null,
                false,
                desiredState,
                receiptRecorder,
                onMutationStarting,
                onVerifiedRollback,
                onUnverifiedRollback);
    }

    private static <S> Result<S> apply(
            StateAccess<S> world,
            S expectedBeforeState,
            boolean requireExpectedBeforeState,
            S desiredState,
            ReceiptRecorder<S> receiptRecorder,
            Runnable onMutationStarting,
            Runnable onVerifiedRollback,
            Runnable onUnverifiedRollback) {
        Objects.requireNonNull(onMutationStarting, "onMutationStarting");
        Objects.requireNonNull(onVerifiedRollback, "onVerifiedRollback");
        Objects.requireNonNull(onUnverifiedRollback, "onUnverifiedRollback");
        final S beforeState;
        try {
            beforeState = world.read();
        } catch (RuntimeException | LinkageError error) {
            return new Result<>(false, null, null, false, failure("before-state-read", error));
        }
        if (beforeState == null || desiredState == null) {
            return new Result<>(false, beforeState, null, false, "null-state");
        }
        if (requireExpectedBeforeState && !Objects.equals(expectedBeforeState, beforeState)) {
            return new Result<>(false, beforeState, null, true, "expected-state-mismatch");
        }

        S appliedState = null;
        try {
            onMutationStarting.run();
            world.write(desiredState);
            appliedState = world.read();
            if (!Objects.equals(desiredState, appliedState)) {
                return restore(
                        world,
                        beforeState,
                        appliedState,
                        "desired-state-not-observed",
                        onVerifiedRollback,
                        onUnverifiedRollback);
            }
            if (!receiptRecorder.record(beforeState, appliedState)) {
                return restore(
                        world,
                        beforeState,
                        appliedState,
                        "receipt-rejected",
                        onVerifiedRollback,
                        onUnverifiedRollback);
            }
            return new Result<>(true, beforeState, appliedState, true, null);
        } catch (RuntimeException | LinkageError error) {
            return restore(
                    world,
                    beforeState,
                    appliedState,
                    failure("mutation-or-receipt", error),
                    onVerifiedRollback,
                    onUnverifiedRollback);
        }
    }

    private static <S> Result<S> restore(
            StateAccess<S> world,
            S beforeState,
            S appliedState,
            String failureReason,
            Runnable onVerifiedRollback,
            Runnable onUnverifiedRollback) {
        Result<S> result;
        try {
            if (!Objects.equals(beforeState, world.read())) {
                world.write(beforeState);
            }
            boolean restored = Objects.equals(beforeState, world.read());
            result = new Result<>(false, beforeState, appliedState, restored, failureReason);
        } catch (RuntimeException | LinkageError error) {
            result = new Result<>(
                    false,
                    beforeState,
                    appliedState,
                    false,
                    failureReason + "; rollback failed: " + error.getClass().getName());
        }
        if (result.rollbackVerified()) {
            onVerifiedRollback.run();
        } else {
            onUnverifiedRollback.run();
        }
        return result;
    }

    private static String failure(String operation, Throwable error) {
        return operation + " failed: " + error.getClass().getName();
    }
}
