package dev.rsfabric.noop;

/** Unloaded class entry used to prove that capture precedes untrusted Mixin plugin execution. */
final class RuntimeOriginSnapshotMutationSentinel {
    private RuntimeOriginSnapshotMutationSentinel() {}

    static int value() {
        return 17;
    }
}
