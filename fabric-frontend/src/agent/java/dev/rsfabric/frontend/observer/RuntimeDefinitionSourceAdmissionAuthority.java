package dev.rsfabric.frontend.observer;

import java.security.ProtectionDomain;
import java.util.Objects;

/**
 * Adds a one-use Fabric source receipt requirement to definitions by the captured Knot loader.
 * Other defining loaders remain subject to the delegate authority's policy.
 */
final class RuntimeDefinitionSourceAdmissionAuthority implements RuntimeDefinitionAuthority {
    private final RuntimeDefinitionAuthority delegate;
    private final RuntimeDefinitionSourceReceiptRegistry receipts;
    private final RuntimeClassOriginSnapshot snapshot;

    RuntimeDefinitionSourceAdmissionAuthority(
            RuntimeDefinitionAuthority delegate,
            RuntimeDefinitionSourceReceiptRegistry receipts,
            RuntimeClassOriginSnapshot snapshot) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.receipts = Objects.requireNonNull(receipts, "receipts");
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    }

    @Override
    public boolean authorize(
            long admissionIdentity,
            ClassLoader definingLoader,
            Class<?> lookupClass,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain) {
        if (definingLoader == snapshot.targetClassLoader()
                && receipts.consume(
                        definingLoader, internalName, exactClassBytes, protectionDomain, snapshot) == null) {
            return false;
        }
        return delegate.authorize(
                admissionIdentity, definingLoader, lookupClass, internalName, exactClassBytes, protectionDomain);
    }
}
