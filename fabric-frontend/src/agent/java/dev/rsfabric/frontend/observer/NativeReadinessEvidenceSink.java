package dev.rsfabric.frontend.observer;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Version;

/** Writes provider-approved readiness evidence to the private supervisor pipe. */
final class NativeReadinessEvidenceSink implements EvidenceSink {
    private static native void initializeProtocol(String version);

    private static native void reportSessionHookInstalled();

    private static native void reportSessionPathRedirected();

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
        reportSessionHookInstalled();
    }

    @Override
    public void sessionPathRedirected() {
        reportSessionPathRedirected();
    }
}
