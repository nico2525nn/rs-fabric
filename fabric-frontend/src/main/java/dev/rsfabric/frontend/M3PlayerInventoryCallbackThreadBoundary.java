package dev.rsfabric.frontend;

/** Decides whether a Fabric inventory callback may inspect its world, player, and inventory. */
final class M3PlayerInventoryCallbackThreadBoundary {
    enum Admission {
        NO_SERVER,
        OFF_THREAD,
        SERVER_THREAD
    }

    private M3PlayerInventoryCallbackThreadBoundary() {}

    static Admission evaluate(boolean serverPresent, boolean serverThread) {
        if (!serverPresent) {
            return Admission.NO_SERVER;
        }
        return serverThread ? Admission.SERVER_THREAD : Admission.OFF_THREAD;
    }
}
