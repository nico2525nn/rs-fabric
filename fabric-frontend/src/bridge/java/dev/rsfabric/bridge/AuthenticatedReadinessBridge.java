package dev.rsfabric.bridge;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.List;

/** Knot-visible entry points that forward authenticated V2 readiness to the system observer agent. */
public final class AuthenticatedReadinessBridge {
    private static final String OBSERVER_AGENT_CLASS = "dev.rsfabric.frontend.observer.PostMixinObserverAgent";
    private static final String KNOT_CLASS_LOADER = "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String NAMED_DEDICATED_SERVER_CLASS =
            "net.minecraft.server.dedicated.MinecraftDedicatedServer";
    private static final String INTERMEDIARY_DEDICATED_SERVER_CLASS = "net.minecraft.class_3176";
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private AuthenticatedReadinessBridge() {}

    /** Routes the pinned server bind receipt through the one system-loader agent instance. */
    public static void reportVerifiedAuthenticatedBind(
            Object server, Object networkIo, InetAddress requestedAddress, int requestedPort) {
        requireSetupServerCaller(
                "reportVerifiedAuthenticatedBind",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/net/InetAddress;I)V",
                server,
                networkIo);
        invokeSystemObserverAgent(
                "reportVerifiedAuthenticatedBind",
                new Class<?>[] {Object.class, Object.class, InetAddress.class, int.class},
                server,
                networkIo,
                requestedAddress,
                requestedPort);
    }

    /** Routes the setupServer terminal outcome through the one system-loader agent instance. */
    public static void reportVerifiedServerSetup(boolean started) {
        requireSetupServerCaller("reportVerifiedServerSetup", "(Z)V", null, null);
        invokeSystemObserverAgent("reportVerifiedServerSetup", new Class<?>[] {boolean.class}, started);
    }

    private static void requireSetupServerCaller(
            String bridgeMethod, String bridgeDescriptor, Object server, Object networkIo) {
        List<StackWalker.StackFrame> frames = CALLER_WALKER.walk(stream -> stream.limit(3).toList());
        ClassLoader knotLoader = frames.size() == 3
                ? frames.get(2).getDeclaringClass().getClassLoader()
                : null;
        if (frames.size() != 3
                || frames.get(0).getDeclaringClass() != AuthenticatedReadinessBridge.class
                || !"requireSetupServerCaller".equals(frames.get(0).getMethodName())
                || !"(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;Ljava/lang/Object;)V"
                        .equals(frames.get(0).getDescriptor())
                || frames.get(1).getDeclaringClass() != AuthenticatedReadinessBridge.class
                || !bridgeMethod.equals(frames.get(1).getMethodName())
                || !bridgeDescriptor.equals(frames.get(1).getDescriptor())
                || knotLoader == null
                || !isTrustedKnotLoader(knotLoader)
                || !isPinnedDedicatedServerSetup(frames.get(2))
                || (server != null && server.getClass() != frames.get(2).getDeclaringClass())
                || (bridgeMethod.equals("reportVerifiedAuthenticatedBind") && (server == null || networkIo == null))) {
            throw new SecurityException("authenticated readiness bridge was called outside pinned setupServer");
        }
    }

    private static boolean isPinnedDedicatedServerSetup(StackWalker.StackFrame frame) {
        if (frame == null || !"()Z".equals(frame.getDescriptor())) return false;
        return (NAMED_DEDICATED_SERVER_CLASS.equals(frame.getClassName())
                        && "setupServer".equals(frame.getMethodName()))
                || (INTERMEDIARY_DEDICATED_SERVER_CLASS.equals(frame.getClassName())
                        && "method_3823".equals(frame.getMethodName()));
    }

    private static boolean isTrustedKnotLoader(ClassLoader loader) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> knotType = Class.forName(KNOT_CLASS_LOADER, false, systemLoader);
            return knotType.getClassLoader() == systemLoader && loader.getClass() == knotType;
        } catch (ClassNotFoundException error) {
            return false;
        }
    }

    private static void invokeSystemObserverAgent(String methodName, Class<?>[] parameterTypes, Object... arguments) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> agentType = Class.forName(OBSERVER_AGENT_CLASS, true, systemLoader);
            if (agentType.getClassLoader() != systemLoader) {
                throw new SecurityException("observer agent was not defined by the system class loader");
            }
            Method callback = agentType.getMethod(methodName, parameterTypes);
            callback.invoke(null, arguments);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof RuntimeException runtimeError) throw runtimeError;
            if (cause instanceof Error fatalError) throw fatalError;
            throw new IllegalStateException("system observer callback failed", cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system observer callback is unavailable", error);
        }
    }
}
