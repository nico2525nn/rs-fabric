package dev.rsfabric.frontend.observer;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Version;
import java.lang.StackWalker;
import java.util.List;

/** Writes provider-approved readiness evidence to the private supervisor pipe. */
final class NativeReadinessEvidenceSink implements EvidenceSink {
    private static final StackWalker NATIVE_CALLBACK_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private static native void initializeProtocol(String version);

    private static native void reportSessionHookInstalled();

    private static native void reportSessionPathRedirected();

    private static native void reportEffectivePropertiesV2(byte[] payload);

    interface Callbacks {
        void sessionHookInstalled();

        void sessionPathRedirected();

        void effectivePropertiesV2(byte[] payload);
    }

    private final Version version;
    private final Callbacks callbacks;
    private byte[] stagedEffectiveProperties;
    private boolean effectivePropertiesFlushed;

    NativeReadinessEvidenceSink(Version version) {
        this(version, null);
    }

    NativeReadinessEvidenceSink(Version version, Callbacks callbacks) {
        if (version == null) throw new IllegalArgumentException("readiness protocol version is required");
        this.version = version;
        this.callbacks = callbacks;
    }

    static void initialize(Version version) {
        initializeProtocol(version.configValue());
    }

    static void setExpectedKnotLoader(ClassLoader classLoader) {
        if (classLoader == null) {
            throw new IllegalArgumentException("verified Knot class loader is required");
        }
        configureExpectedKnotLoaderNative(classLoader);
    }

    private static native void configureExpectedKnotLoaderNative(ClassLoader classLoader);

    @Override
    public void sessionHookInstalled() {
        if (callbacks == null) reportSessionHookInstalled();
        else callbacks.sessionHookInstalled();
    }

    @Override
    public synchronized void sessionPathRedirected() {
        if (version == Version.AUTHENTICATED_V2 && stagedEffectiveProperties == null) {
            throw new IllegalStateException("authenticated-v2 session path arrived without staged properties evidence");
        }
        if (callbacks == null) reportSessionPathRedirected();
        else callbacks.sessionPathRedirected();
        if (version == Version.AUTHENTICATED_V2) {
            flushStagedEffectiveProperties();
        }
    }

    @Override
    public synchronized void effectiveProperties(byte[] loadedPropertiesDigest, byte[] rawServerPropertiesDigest) {
        if (version != Version.AUTHENTICATED_V2) {
            throw new IllegalStateException("legacy-v1 cannot stage or emit an effective-properties C record");
        }
        if (stagedEffectiveProperties != null || effectivePropertiesFlushed) {
            throw new IllegalStateException("effective-properties evidence is duplicated or out of order");
        }
        stagedEffectiveProperties = FullJavaReadinessProtocol.encodeAuthenticatedV2PropertiesPayload(
                loadedPropertiesDigest, rawServerPropertiesDigest);
    }

    private void flushStagedEffectiveProperties() {
        if (stagedEffectiveProperties == null || effectivePropertiesFlushed) {
            throw new IllegalStateException("effective-properties C record is absent or duplicated");
        }
        byte[] payload = stagedEffectiveProperties.clone();
        if (callbacks == null) reportEffectivePropertiesV2(payload);
        else callbacks.effectivePropertiesV2(payload);
        stagedEffectiveProperties = null;
        effectivePropertiesFlushed = true;
    }

    /** Called by JNI to authenticate the exact private callback wrapper. */
    private static void requireAuthenticatedNativeCallback(
            String nativeMethodName,
            String nativeMethodDescriptor,
            String wrapperMethodName,
            String wrapperMethodDescriptor) {
        List<StackWalker.StackFrame> frames = NATIVE_CALLBACK_WALKER.walk(stream -> stream.limit(3).toList());
        if (frames.size() != 3
                || frames.get(1).getDeclaringClass() != NativeReadinessEvidenceSink.class
                || !nativeMethodName.equals(frames.get(1).getMethodName())
                || !nativeMethodDescriptor.equals(frames.get(1).getDescriptor())
                || frames.get(2).getDeclaringClass() != NativeReadinessEvidenceSink.class
                || !wrapperMethodName.equals(frames.get(2).getMethodName())
                || !wrapperMethodDescriptor.equals(frames.get(2).getDescriptor())) {
            throw new SecurityException("private readiness JNI callback was not authenticated");
        }
    }
}
