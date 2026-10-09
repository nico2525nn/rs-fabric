package net.minecraft.server;

/** Deliberately uses a trusted-looking package while remaining Mod-owned code. */
public final class Phase8UntrustedThreadTask implements Runnable {
    private static final Phase8UntrustedThreadTask INSTANCE = new Phase8UntrustedThreadTask();

    private Phase8UntrustedThreadTask() {}

    public static void start(String threadName) {
        new Thread(INSTANCE, threadName).start();
    }

    public static Thread newThread(String threadName) {
        return new Thread(INSTANCE, threadName);
    }

    @Override
    public void run() {
        System.setProperty("rsfabric.phase8.threadBodyRan", "true");
        throw new IllegalStateException("unverified Mod thread body must never execute");
    }
}
