package dev.rsfabric.phase8;

import java.util.concurrent.atomic.AtomicBoolean;

/** Named worker target, loaded during Mod initialization so the live probe tests Thread.start itself. */
public final class Phase8MixinThreadTarget implements Runnable {
    public static final Phase8MixinThreadTarget INSTANCE = new Phase8MixinThreadTarget();
    private static final AtomicBoolean BODY_RAN = new AtomicBoolean();

    private Phase8MixinThreadTarget() {}

    @Override
    public void run() {
        BODY_RAN.set(true);
    }

    static void reset() {
        BODY_RAN.set(false);
    }

    static boolean bodyRan() {
        return BODY_RAN.get();
    }
}
