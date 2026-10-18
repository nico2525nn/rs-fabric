package dev.rsfabric.bridge;

import static dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability.EFFECTIVE_PROPERTIES;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.EffectivePropertiesEvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Provider;
import java.lang.StackWalker;

/** Stages Minecraft's verified properties receipt for the existing authenticated-v2 C record. */
@Provider(EFFECTIVE_PROPERTIES)
public final class EffectivePropertiesReadinessProvider implements EffectivePropertiesEvidenceProvider {
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String SERVER_PROPERTIES_EVIDENCE_CLASS =
            "dev.rsfabric.bridge.ServerPropertiesEvidence";
    private EvidenceSink sink;
    private boolean reported;

    public EffectivePropertiesReadinessProvider() {}

    @Override
    public FullJavaReadinessProtocol.Capability capability() {
        return EFFECTIVE_PROPERTIES;
    }

    @Override
    public synchronized void attach(EvidenceSink evidenceSink) {
        if (evidenceSink == null || sink != null || reported) {
            throw new IllegalStateException("effective-properties provider cannot be attached in this state");
        }
        sink = evidenceSink;
    }

    @Override
    public synchronized void reportVerifiedEffectiveProperties(
            byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
        requireAgentCaller();
        acceptVerifiedEffectiveProperties(loadedPropertiesDigest, rawServerPropertiesDigest);
    }

    private synchronized void acceptVerifiedEffectiveProperties(
            byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
        if (sink == null || reported
                || loadedPropertiesDigest == null || loadedPropertiesDigest.length != 32
                || rawServerPropertiesDigest == null || rawServerPropertiesDigest.length != 32) {
            throw new IllegalStateException("effective-properties receipt is absent, malformed, or duplicated");
        }
        sink.effectiveProperties(loadedPropertiesDigest.clone(), rawServerPropertiesDigest.clone());
        reported = true;
    }

    private static void requireAgentCaller() {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !SERVER_PROPERTIES_EVIDENCE_CLASS.equals(caller.getClassName())
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"reportServerPropertiesEvidenceV2".equals(caller.getMethodName())
                || !"(Ljava/lang/Object;)V".equals(caller.getDescriptor())) {
            throw new SecurityException("effective-properties provider was called outside the verified bridge");
        }
    }
}
