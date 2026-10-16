package dev.rsfabric.frontend;

/** Isolated target used to trigger MixinExtras' generated LocalBooleanRef class on a guarded tick. */
public final class Phase8PromotionLateLocalRefTarget {
    private Phase8PromotionLateLocalRefTarget() {}

    public static boolean compute() {
        boolean local = true;
        return identity(local);
    }

    private static boolean identity(boolean value) {
        return value;
    }
}
