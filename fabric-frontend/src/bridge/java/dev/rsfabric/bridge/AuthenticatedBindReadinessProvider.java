package dev.rsfabric.bridge;

import static dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability.AUTHENTICATED_BIND;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.AuthenticatedBindEvidenceProvider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Provider;
import java.lang.StackWalker;
import java.net.InetAddress;

/** Emits the single V2 bind receipt after the native layer verifies the kernel socket. */
@Provider(AUTHENTICATED_BIND)
public final class AuthenticatedBindReadinessProvider implements AuthenticatedBindEvidenceProvider {
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String AGENT_CLASS =
            "dev.rsfabric.frontend.observer.PostMixinObserverAgent";
    private EvidenceSink sink;
    private boolean reported;

    public AuthenticatedBindReadinessProvider() {}

    @Override
    public FullJavaReadinessProtocol.Capability capability() {
        return AUTHENTICATED_BIND;
    }

    @Override
    public synchronized void attach(EvidenceSink evidenceSink) {
        if (evidenceSink == null || sink != null || reported) {
            throw new IllegalStateException("authenticated-bind provider cannot be attached in this state");
        }
        sink = evidenceSink;
    }

    @Override
    public synchronized void reportVerifiedAuthenticatedBind(
            Object channel, InetAddress requestedAddress, int requestedPort) {
        requireAgentCaller();
        if (sink == null || reported || channel == null || requestedPort < 0 || requestedPort > 65535) {
            throw new IllegalStateException("authenticated-bind evidence is absent, malformed, or duplicated");
        }
        sink.authenticatedBind(channel, requestedAddress, requestedPort);
        reported = true;
    }

    private static void requireAgentCaller() {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !AGENT_CLASS.equals(caller.getClassName())
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"reportVerifiedAuthenticatedBind".equals(caller.getMethodName())
                || !"(Ljava/lang/Object;Ljava/lang/Object;Ljava/net/InetAddress;I)V"
                        .equals(caller.getDescriptor())) {
            throw new SecurityException("authenticated-bind provider was called outside the verified agent");
        }
    }
}
