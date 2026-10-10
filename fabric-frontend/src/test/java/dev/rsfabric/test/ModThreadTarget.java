package dev.rsfabric.test;

/** Small archived Mod target used to exercise post-stop thread provenance. */
public final class ModThreadTarget implements Runnable {
    private static volatile boolean ran;

    public ModThreadTarget() {}

    @Override
    public void run() {
        ran = true;
    }

    public static Runnable shutdownHookTarget() {
        return () -> ran = true;
    }

    public static boolean ran() {
        return ran;
    }
}
