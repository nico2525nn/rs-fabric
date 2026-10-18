package dev.rsfabric.bridge;

import static dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability.SERVER_SETUP;

import dev.rsfabric.bridge.FullJavaReadinessProtocol.EvidenceSink;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.Provider;
import dev.rsfabric.bridge.FullJavaReadinessProtocol.ServerSetupEvidenceProvider;
import java.lang.StackWalker;

/** Emits the terminal V2 outcome for the verified Minecraft server setup invocation. */
@Provider(SERVER_SETUP)
public final class ServerSetupReadinessProvider implements ServerSetupEvidenceProvider {
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final String AGENT_CLASS =
            "dev.rsfabric.frontend.observer.PostMixinObserverAgent";
    private EvidenceSink sink;
    private boolean reported;

    public ServerSetupReadinessProvider() {}

    @Override
    public FullJavaReadinessProtocol.Capability capability() {
        return SERVER_SETUP;
    }

    @Override
    public synchronized void attach(EvidenceSink evidenceSink) {
        if (evidenceSink == null || sink != null || reported) {
            throw new IllegalStateException("server-setup provider cannot be attached in this state");
        }
        sink = evidenceSink;
    }

    @Override
    public synchronized void reportVerifiedServerSetup(boolean started) {
        requireAgentCaller();
        if (sink == null || reported) {
            throw new IllegalStateException("server-setup evidence is absent, malformed, or duplicated");
        }
        sink.serverSetup(started);
        reported = true;
    }

    private static void requireAgentCaller() {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !AGENT_CLASS.equals(caller.getClassName())
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"reportVerifiedServerSetup".equals(caller.getMethodName())
                || !"(Z)V".equals(caller.getDescriptor())) {
            throw new SecurityException("server-setup provider was called outside the verified agent");
        }
    }
}
