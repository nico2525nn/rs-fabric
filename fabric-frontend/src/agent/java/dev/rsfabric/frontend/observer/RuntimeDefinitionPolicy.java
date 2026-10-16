package dev.rsfabric.frontend.observer;

import java.security.ProtectionDomain;

/** Runtime policy that receives pinned source and hidden-class provenance. */
@FunctionalInterface
public interface RuntimeDefinitionPolicy {
    boolean authorize(
            long admissionIdentity,
            ClassLoader definingLoader,
            Class<?> lookupClass,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain,
            RuntimeDefinitionEvidence evidence);
}
