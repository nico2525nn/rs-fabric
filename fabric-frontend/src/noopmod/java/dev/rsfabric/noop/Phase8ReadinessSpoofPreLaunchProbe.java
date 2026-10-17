package dev.rsfabric.noop;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Attempts early reflective readiness receipts before Minecraft opens its world Session. */
public final class Phase8ReadinessSpoofPreLaunchProbe implements PreLaunchEntrypoint {
    private static final String PROBE_PROPERTY = "rsfabric.test.readinessCallbackSpoofProbe";
    private static final String BRIDGE_CLASS = "dev.rsfabric.bridge.Phase8ServerReadinessBridge";

    @Override
    public void onPreLaunch() {
        if (!Boolean.getBoolean(PROBE_PROPERTY)) return;
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> bridge = Class.forName(BRIDGE_CLASS, true, systemLoader);
            expectSecurityRejection(
                    bridge.getMethod("registerVerifiedKnotLoader", ClassLoader.class),
                    Thread.currentThread().getContextClassLoader());
            expectSecurityRejection(bridge.getMethod("reportPropertiesLoaded", Object.class), new Object());
            expectSecurityRejection(bridge.getMethod("reportServerDoneAndStopOnFailure"));
            expectSecurityRejection(bridge.getMethod("clearServerStartupState"));
            expectSecurityRejection(bridge.getMethod("reportVerifiedRedirectReady", Object.class), new Object());
            expectPrivateNativeSecurityRejection(bridge, "onVerifiedKnotLoader", ClassLoader.class);
            expectPrivateNativeSecurityRejection(bridge, "onSessionRedirected");
            expectPrivateNativeSecurityRejection(
                    bridge, "onServerPropertiesLoaded", String.class, String.class);
            expectPrivateNativeSecurityRejection(
                    bridge, "onServerNetworkBindCompleted", Object.class, java.net.InetAddress.class, int.class);
            expectPrivateNativeSecurityRejection(bridge, "onServerReady");
            expectPrivateNativeSecurityRejection(bridge, "onServerStartupRejected");
            assertHookNativeCallbackWasRemoved(systemLoader);
            verifyDirectRedirectHelperCannotIssueReceipt(Thread.currentThread().getContextClassLoader());
            System.err.println("RS_FABRIC_PHASE8_CALLBACK_SPOOF_PROBE result=all-rejected");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Phase 8 readiness spoof preLaunch probe failed", error);
        } catch (ReflectiveOperationException | java.io.IOException error) {
            throw new IllegalStateException("Phase 8 readiness spoof preLaunch probe failed", error);
        }
    }

    private static void verifyDirectRedirectHelperCannotIssueReceipt(ClassLoader gameLoader)
            throws ReflectiveOperationException, java.io.IOException, InterruptedException {
        int descriptor;
        try {
            descriptor = Integer.parseInt(System.getProperty("rsfabric.worldAuthority.fd", "-1"));
        } catch (NumberFormatException error) {
            throw new IllegalStateException("Phase 8 authority descriptor is not a decimal integer", error);
        }
        if (descriptor < 3) {
            throw new IllegalStateException("Phase 8 authority descriptor is unavailable in Mod preLaunch");
        }
        Class<?> levelStorage = Class.forName("net.minecraft.world.level.storage.LevelStorage", true, gameLoader);
        String helperName = "$rsfabric$redirectWorldSessionPath$8_3";
        Method helper = levelStorage.getDeclaredMethod(
                helperName,
                Path.class,
                int.class,
                Class.class,
                boolean.class);
        helper.setAccessible(true);
        Path descriptorPath = Path.of("/proc/self/fd", Integer.toString(descriptor));
        System.err.println("RS_FABRIC_PHASE8_REDIRECT_HELPER_PROBE_BEGIN");
        Object result = helper.invoke(null, descriptorPath, descriptor, levelStorage, true);
        if (!(result instanceof Path redirected) || !Files.isSameFile(redirected, descriptorPath)) {
            throw new IllegalStateException("the direct helper probe did not retain the inherited world inode");
        }
        Thread.sleep(250);
        System.err.println("RS_FABRIC_PHASE8_REDIRECT_HELPER_PROBE_NO_RECEIPT");
    }

    private static void assertHookNativeCallbackWasRemoved(ClassLoader systemLoader)
            throws ReflectiveOperationException {
        Class<?> transformer = Class.forName(
                "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer", false, systemLoader);
        try {
            transformer.getDeclaredMethod("signalVerifiedHookReady");
        } catch (NoSuchMethodException expected) {
            return;
        }
        throw new IllegalStateException("the reflectively callable H native callback still exists");
    }

    private static void expectSecurityRejection(Method method, Object... arguments)
            throws ReflectiveOperationException {
        try {
            method.invoke(null, arguments);
        } catch (InvocationTargetException error) {
            if (error.getCause() instanceof SecurityException) return;
            throw new IllegalStateException("readiness callback failed without authentication rejection", error);
        }
        throw new IllegalStateException("readiness callback accepted a direct Mod invocation: " + method.getName());
    }

    private static void expectPrivateNativeSecurityRejection(
            Class<?> bridge, String name, Class<?>... parameterTypes) throws ReflectiveOperationException {
        Object[] arguments = new Object[parameterTypes.length];
        for (int index = 0; index < parameterTypes.length; index++) {
            if (parameterTypes[index] == String.class) arguments[index] = "0";
            if (parameterTypes[index] == int.class) arguments[index] = 0;
        }
        Method method = bridge.getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        expectSecurityRejection(method, arguments);
    }
}
