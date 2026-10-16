package dev.rsfabric.frontend;

/** Lazily loaded target that makes the pinned MixinExtras LocalRef generator run inside a Rust dispatch. */
public final class Phase8RuntimeRequirementLocalRefTarget {
    private Phase8RuntimeRequirementLocalRefTarget() {}

    public static boolean compute() {
        boolean local = true;
        return identity(local);
    }

    private static boolean identity(boolean value) {
        return value;
    }
}
