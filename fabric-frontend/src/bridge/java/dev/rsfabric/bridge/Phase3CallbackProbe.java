package dev.rsfabric.bridge;

import java.util.Objects;

/** Standalone target for the Phase 3 Rust-to-JVM invocation proof. */
public final class Phase3CallbackProbe {
    private Phase3CallbackProbe() {}

    public static String onRustInvocation(String payload) {
        return Runtime.version().feature() + "|jvm-callback:" + Objects.requireNonNull(payload);
    }
}
