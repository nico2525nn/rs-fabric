package dev.rsfabric.bridge;

/** Thread-bound capability for the one late generated-class fixture receipt. */
final class Phase8GeneratedClassRequirementScope {
    private final ThreadLocal<Scope> active = new ThreadLocal<>();

    Object open(long sequence) {
        if (sequence != 41 || active.get() != null) {
            throw new SecurityException("Phase 8 generated-class scope requires the single sequence-41 fixture");
        }
        Scope scope = new Scope(sequence, Thread.currentThread());
        active.set(scope);
        return scope;
    }

    long requireCurrent(long activeDispatchSequence) {
        Scope scope = active.get();
        if (scope == null
                || scope.owner != Thread.currentThread()
                || scope.sequence != 41
                || scope.sequence != activeDispatchSequence) {
            throw new SecurityException("Phase 8 generated-class receipt is outside its fixture scope");
        }
        return scope.sequence;
    }

    void close(Object capability) {
        Scope scope = active.get();
        if (scope == null
                || scope != capability
                || scope.owner != Thread.currentThread()) {
            throw new SecurityException("Phase 8 generated-class scope capability is not active on this thread");
        }
        active.remove();
    }

    private static final class Scope {
        private final long sequence;
        private final Thread owner;

        private Scope(long sequence, Thread owner) {
            this.sequence = sequence;
            this.owner = owner;
        }
    }
}
