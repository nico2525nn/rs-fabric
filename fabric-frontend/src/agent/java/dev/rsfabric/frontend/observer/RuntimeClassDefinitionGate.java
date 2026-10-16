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
    private static final byte[] REJECTED_CLASSFILE = {0};
    private static volatile Instrumentation preparedInstrumentation;
    private static volatile ClassFileTransformer preparedFinalDefinitionTransformer;
    private static volatile boolean admissionArmed;
    private static volatile RuntimeDefinitionSourceAdmissionAuthority activeAuthority;

    private RuntimeClassDefinitionGate() {}

    static boolean available() {
        return nativeAvailable();
    }

    static boolean arm(RuntimeDefinitionPolicy authority) {
        if (authority == null) return false;
        return armWithSourceAdmission(PostMixinObserverAgent.runtimeDefinitionSourceAdmissionAuthority(authority));
    }

    static boolean armWithSourceAdmission(RuntimeDefinitionSourceAdmissionAuthority authority) {
        Instrumentation instrumentation = preparedInstrumentation;
        ClassFileTransformer transformer = preparedFinalDefinitionTransformer;
        if (authority == null || instrumentation == null || transformer == null) {
            return false;
        }
        RuntimeDefinitionEvidence.prepareForDefinitionAdmission();
        RuntimeDefinitionSourceReceiptRegistry.prepareForDefinitionAdmission();
        activeAuthority = authority;
        boolean armed = nativeArm(authority, instrumentation, transformer);
        if (armed) admissionArmed = true;
        else activeAuthority = null;
        return armed;
    }

    static int lastRejectionCode() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? RuntimeDefinitionSourceAdmissionAuthority.REJECTION_NONE
                : authority.lastRejectionCode();
    }

    static int lastRejectedInternalNameHash() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedInternalNameHash();
    }

    static Class<?> lastRejectedLookupClass() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? null : authority.lastRejectedLookupClass();
    }

    static ClassLoader lastRejectedDefiningLoader() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? null : authority.lastRejectedDefiningLoader();
    }

    static int lastRejectedDefinitionFlags() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedDefinitionFlags();
    }

    static int lastRejectedRouteCode() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedRouteCode();
    }

    static int lastRejectedSourceReceiptCode() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedSourceReceiptCode();
    }

    static int lastRejectedSourceReceiptEvidenceFlags() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedSourceReceiptEvidenceFlags();
    }

    static int lastUnboundClassReceiptInternalNameHash() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastUnboundClassReceiptInternalNameHash();
    }

    static int lastUnboundClassReceiptReason() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastUnboundClassReceiptReason();
    }

    static int lastRejectedLookupReceiptFailureReason() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedLookupReceiptFailureReason();
    }

    static int lastRejectedLookupReceiptOutcome() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedLookupReceiptOutcome();
    }

    static int lastRejectedHiddenNameShapeCode() {
        RuntimeDefinitionSourceAdmissionAuthority authority = activeAuthority;
        return authority == null ? 0 : authority.lastRejectedHiddenNameShapeCode();
    }

    static boolean isArmed() {
        return admissionArmed;
    }

    static boolean isArming() {
        return nativeIsArming();
    }

    static boolean isTransformerRegistrationClosed() {
        return nativeIsTransformerRegistrationClosed();
    }

    /**
     * Prepares the verifier. Native arm closes Java transformer registration,
     * drains in-flight registrations, and installs this verifier as the final
     * transformer before publishing admission.
     */
    static ClassFileTransformer prepareFinalDefinitionTransformer(Instrumentation instrumentation) {
        if (instrumentation == null || !instrumentation.isRetransformClassesSupported()) {
            throw new IllegalStateException("final class-definition verification requires retransformation support");
        }
        if (preparedInstrumentation != null || preparedFinalDefinitionTransformer != null) {
            throw new IllegalStateException("final class-definition verifier was already prepared");
        }
        ClassFileTransformer transformer = new FinalDefinitionTransformer();
        preparedInstrumentation = instrumentation;
        preparedFinalDefinitionTransformer = transformer;
        return transformer;
    }

    /**
     * Latches closure before fallible per-thread setup, then polls the admission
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

    private static native boolean nativeArm(
            RuntimeDefinitionAuthority authority,
            Instrumentation instrumentation,
            ClassFileTransformer finalTransformer);

    private static native boolean nativeIsArming();

    private static native boolean nativeIsTransformerRegistrationClosed();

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
            try {
                if (nativeVerifyFinalDefinition(loader, className, classBeingRedefined, classfileBuffer)) {
                    if (classBeingRedefined == null) {
                        PostMixinObserverAgent.captureParentRuntimeClassDefinition(
                                loader, className, protectionDomain, classfileBuffer);
                    }
                    return null;
                }
            } catch (Throwable verifierFailure) {
                // Transformer exceptions are ignored by Instrumentation, so return invalid bytes.
            }
            return REJECTED_CLASSFILE;
        }
    }

}
