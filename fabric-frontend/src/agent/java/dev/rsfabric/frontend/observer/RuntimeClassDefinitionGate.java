package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/**
 * Java control surface for the JVMTI definition admission primitive.
 * Exact bootstrap class bytes from the pinned Java 17 image remain trusted
 * platform definitions, including while the application admission gate drains
 * or is terminal; no other unleased class definition uses this exception.
 */
final class RuntimeClassDefinitionGate {
    private RuntimeClassDefinitionGate() {}

    static boolean available() {
        return nativeAvailable();
    }

    static boolean arm(RuntimeDefinitionAuthority authority) {
        if (authority == null) {
            return false;
        }
        return nativeArm(authority);
    }

    static boolean isArming() {
        return nativeIsArming();
    }

    /**
     * Installs the final verifier after the runtime's trusted Java transformer
     * chain. Native VM hooks independently reject bytes that bypass this check.
     */
    static void installFinalDefinitionTransformer(Instrumentation instrumentation) {
        if (instrumentation == null || !instrumentation.isRetransformClassesSupported()) {
            throw new IllegalStateException("final class-definition verification requires retransformation support");
        }
        instrumentation.addTransformer(new FinalDefinitionTransformer(), true);
    }

    /**
     * Closes admission before waiting for the admission mutex, then polls that
     * mutex for at most 30 seconds. It does not wait for active definition leases.
     */
    static boolean beginDrain() {
        return nativeBeginDrain();
    }

    /** Performs the bounded wait and publishes terminal after every definition lease releases. */
    static boolean awaitAndPublishTerminal() {
        return nativeAwaitAndPublishTerminal();
    }

    static long activeLeases() {
        return nativeActiveLeases();
    }

    static boolean isTerminal() {
        return nativeIsTerminal();
    }

    static long trustedBootstrapDefinitionCount() {
        return nativeTrustedBootstrapDefinitionCount();
    }

    private static native boolean nativeAvailable();

    private static native boolean nativeArm(RuntimeDefinitionAuthority authority);

    private static native boolean nativeIsArming();

    static native boolean nativeVerifyFinalDefinition(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            byte[] finalClassBytes);

    private static native boolean nativeBeginDrain();

    private static native boolean nativeAwaitAndPublishTerminal();

    private static native long nativeActiveLeases();

    private static native boolean nativeIsTerminal();

    private static native long nativeTrustedBootstrapDefinitionCount();

    static native long nativeRejectedClassFileHookCount();

    static native long nativeTrustedBootstrapClassFileHookCount();

    private static final class FinalDefinitionTransformer implements ClassFileTransformer {
        @Override
        public byte[] transform(
                ClassLoader loader,
                String className,
                Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain,
                byte[] classfileBuffer) {
            if (nativeVerifyFinalDefinition(loader, className, classBeingRedefined, classfileBuffer)) {
                return null;
            }
            return new byte[] {0};
        }
    }

}
