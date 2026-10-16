package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.security.ProtectionDomain;

/** Captures exact AppClassLoader definition input for snapshot-backed runtime host receipts. */
final class RuntimeDefinitionSourceReceiptTransformer implements ClassFileTransformer {
    @Override
    public byte[] transform(
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        PostMixinObserverAgent.consumeOrVerifyPhase8GeneratedClassDefinitionReceipt(
                loader, className, classBeingRedefined, protectionDomain, classfileBuffer);
        PostMixinObserverAgent.captureParentRuntimeClassDefinition(
                loader, className, protectionDomain, classfileBuffer);
        return null;
    }
}
