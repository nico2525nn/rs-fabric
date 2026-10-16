package dev.rsfabric.frontend.observer;

import java.security.ProtectionDomain;

/**
 * Decides whether an exact classfile may be published by the pinned runtime.
 *
 * <p>The callback runs synchronously on the defining thread and may be reentered when it loads
 * another class. Implementations must be reentrant. The gate rejects definition authorization
 * deeper than 32 nested callbacks so a recursive loader or policy cannot exhaust the native stack.
 */
public interface RuntimeDefinitionAuthority {
    boolean authorize(
            long admissionIdentity,
            ClassLoader definingLoader,
            Class<?> lookupClass,
            int definitionFlags,
            int verifiedJdkRuntimeRoute,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain);
}
