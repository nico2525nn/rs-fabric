package dev.rsfabric.bridge;

import static dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability.SESSION_PATH;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Provider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.SessionPathEvidenceProvider;
import java.lang.StackWalker;

/** Emits the ordered H/R evidence only after the agent verifies the post-Mixin and Session boundaries. */
@Provider(SESSION_PATH)
public final class SessionPathReadinessProvider implements SessionPathEvidenceProvider {
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String POST_MIXIN_AGENT_CLASS =
            "dev.rsfabric.frontend.observer.PostMixinObserverAgent";
    private EvidenceSink sink;
    private boolean hookInstalled;
    private boolean sessionPathRedirected;

    public SessionPathReadinessProvider() {}

    @Override
    public Capability capability() {
        return SESSION_PATH;
    }

    @Override
    public synchronized void attach(EvidenceSink evidenceSink) {
        if (evidenceSink == null || sink != null || hookInstalled || sessionPathRedirected) {
            throw new IllegalStateException("session-path evidence provider cannot be attached in this state");
        }
        sink = evidenceSink;
    }

    @Override
    public synchronized void reportVerifiedHookInstallation() {
        requireAgentCaller("reportVerifiedSessionHookInstallation");
        if (sink == null || hookInstalled || sessionPathRedirected) {
            throw new IllegalStateException("verified session hook is duplicated or out of order");
        }
        sink.sessionHookInstalled();
        hookInstalled = true;
    }

    @Override
    public synchronized void reportVerifiedSessionPath() {
        requireAgentCaller("reportVerifiedSessionPath");
        if (sink == null || !hookInstalled || sessionPathRedirected) {
            throw new IllegalStateException("verified session path is duplicated or out of order");
        }
        sink.sessionPathRedirected();
        sessionPathRedirected = true;
    }

    private static void requireAgentCaller(String expectedMethod) {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !POST_MIXIN_AGENT_CLASS.equals(caller.getClassName())
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !caller.getMethodName().equals(expectedMethod)
                || !"()V".equals(caller.getDescriptor())) {
            throw new SecurityException("session-path evidence provider was called outside the observer agent");
        }
    }
}
