package dev.rsfabric.noop;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Narrow Mod-loader-visible bridge for the observer javaagent's MixinExtras receipt callbacks.
 *
 * <p>The transformed MixinExtras class is loaded by Fabric's Knot loader, while the observer is
 * loaded by the JVM system loader. This class lives in the authenticated no-op Mod origin so the
 * generated callsite can cross that loader boundary without linking the Mod class directly to
 * javaagent types. The agent independently authenticates this bridge and the pinned generator
 * frames before it opens or consumes a receipt.</p>
 */
public final class RuntimeDefinitionSourceReceiptBridge {
    private static final String OBSERVER_AGENT = "dev.rsfabric.frontend.observer.PostMixinObserverAgent";

    private RuntimeDefinitionSourceReceiptBridge() {}

    public static void captureMixinExtrasGeneratedClass(
            String generatedBinaryName, byte[] exactDefinitionBytes, MethodHandles.Lookup lookup) {
        invoke("captureMixinExtrasGeneratedClassFromPinnedGenerator",
                new Class<?>[] {String.class, byte[].class, MethodHandles.Lookup.class},
                generatedBinaryName, exactDefinitionBytes, lookup);
    }

    public static void completeMixinExtrasGeneratedClass() {
        invoke("completeMixinExtrasGeneratedClassFromPinnedGenerator", new Class<?>[0]);
    }

    public static void abortMixinExtrasGeneratedClass() {
        invoke("abortMixinExtrasGeneratedClassFromPinnedGenerator", new Class<?>[0]);
    }

    private static void invoke(String methodName, Class<?>[] parameterTypes, Object... arguments) {
        try {
            Class<?> agent = Class.forName(OBSERVER_AGENT, true, ClassLoader.getSystemClassLoader());
            Method method = agent.getMethod(methodName, parameterTypes);
            method.invoke(null, arguments);
        } catch (InvocationTargetException failure) {
            rethrow(failure.getCause());
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not invoke the system-loaded runtime observer", failure);
        }
    }

    private static void rethrow(Throwable failure) {
        if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
        if (failure instanceof Error error) throw error;
        throw new IllegalStateException("runtime observer receipt callback failed", failure);
    }
}
