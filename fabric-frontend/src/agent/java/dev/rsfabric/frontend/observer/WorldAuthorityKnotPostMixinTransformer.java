package dev.rsfabric.frontend.observer;

import java.io.PrintStream;
import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/** Adds the world-authority callback at Knot's exact post-Mixin byte return boundary. */
final class WorldAuthorityKnotPostMixinTransformer implements ClassFileTransformer {
    private static final String KNOT_DELEGATE_CLASS =
            "net/fabricmc/loader/impl/launch/knot/KnotClassDelegate";
    private static final byte[] REJECTED_CLASSFILE = {0};

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (!KNOT_DELEGATE_CLASS.equals(className)) {
            return null;
        }
        if (loader != ClassLoader.getSystemClassLoader() || classBeingRedefined != null) {
            return failClosed("KnotClassDelegate was loaded from an unexpected class loader");
        }
        try {
            return FabricRuntimeOriginSnapshotTransformer
                    .instrumentWorldAuthorityKnotPostMixinHook(classfileBuffer);
        } catch (Throwable failure) {
            return failClosed("pinned Knot post-Mixin byte boundary changed: "
                    + failure.getClass().getName());
        }
    }

    private static byte[] failClosed(String reason) {
        return failClosed(reason, System.err, Runtime.getRuntime()::halt);
    }

    static byte[] failClosed(String reason, PrintStream diagnostic, HaltAction halt) {
        try {
            if (diagnostic != null) {
                diagnostic.println("RS_FABRIC_WORLD_AUTHORITY_KNOT_HOOK_FAILED detail=" + reason);
            }
        } catch (Throwable ignored) {
            // A broken diagnostic stream must never let Knot load without the authority hook.
        }
        try {
            halt.halt(86);
        } catch (Throwable ignored) {
            // If process termination is denied, invalid class bytes still make definition fail closed.
        }
        return REJECTED_CLASSFILE.clone();
    }

    @FunctionalInterface
    interface HaltAction {
        void halt(int status);
    }
}
