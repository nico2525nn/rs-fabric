package dev.rsfabric.noop;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import net.minecraft.server.MinecraftServer;

/** Test-only live proof that Knot receipts reach the pinned JVM definition sink. */
final class RuntimeDefinitionAdmissionFabricLiveProbe {
    private static final String AGENT_CLASS =
            "dev.rsfabric.frontend.observer.RuntimeDefinitionAdmissionFabricSmokeTestAgent";
    private static final String ADMITTED_CLASS =
            "dev.rsfabric.noop.RuntimeDefinitionAdmissionReceiptBackedProbe";
    private static final String RECEIPTLESS_CLASS =
            "dev.rsfabric.noop.RuntimeDefinitionAdmissionReceiptlessProbe";
    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private RuntimeDefinitionAdmissionFabricLiveProbe() {}

    static void run(MinecraftServer server) {
        if (!STARTED.compareAndSet(false, true)) return;
        if (server == null || !server.isOnThread()) {
            throw new IllegalStateException("definition admission live probe did not run on the server thread");
        }

        ClassLoader targetLoader = NoopFabricMod.class.getClassLoader();
        if (targetLoader == null) {
            throw new IllegalStateException("the Noop Mod has no Knot target loader");
        }
        Class<?> agent = systemClass(AGENT_CLASS);
        String admittedInternalName = ADMITTED_CLASS.replace('.', '/');
        if (!(boolean) invoke(agent, "isArmed")) {
            throw new IllegalStateException("definition admission gate was not armed during preLaunch");
        }
        invoke(
                agent,
                "verifyModSourceReceipt",
                Class.class,
                RuntimeDefinitionAdmissionFabricLiveProbe.class,
                String.class,
                "rs_fabric_noop_mod");

        if ((boolean) invoke(agent, "wasDefined", ClassLoader.class, targetLoader, String.class, ADMITTED_CLASS)) {
            throw new IllegalStateException("admission fixture was already defined before the live gate was armed");
        }
        try {
            Class<?> admitted = Class.forName(ADMITTED_CLASS, false, targetLoader);
            if (admitted.getClassLoader() != targetLoader) {
                throw new IllegalStateException("receipt-backed fixture was defined by a different class loader");
            }
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("Knot could not define the receipt-backed fixture", error);
        }
        String auditDigest = (String) invoke(
                agent,
                "verifyAdmittedDelegateAudit",
                ClassLoader.class,
                targetLoader,
                String.class,
                ADMITTED_CLASS);
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_DELEGATE_AUDIT count=1 loader_match=true name_match=true "
                        + "protection_domain=true code_source=true sha256=%s%n",
                auditDigest);
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_ADMITTED class=%s source=instrumented-knot target_loader=true%n",
                admittedInternalName);

        Runnable generatedLambda = () -> {};
        generatedLambda.run();
        String lambdaHost = (String) invoke(
                agent,
                "verifyModLambdaAudit",
                ClassLoader.class,
                targetLoader,
                String.class,
                RuntimeDefinitionAdmissionFabricLiveProbe.class.getName());
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_MOD_LAMBDA_AUDIT host=%s mod_id=rs_fabric_noop_mod "
                        + "host_receipt=true jdk_lambda_route=true trusted_runtime=false%n",
                lambdaHost);

        String parentRuntimeLambdaHost = (String) invoke(
                agent, "verifyParentRuntimeLambdaAudit", ClassLoader.class, targetLoader);
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_PARENT_RUNTIME_LAMBDA_AUDIT host=%s "
                        + "host_receipt=true runtime_artifact=true jdk_lambda_route=true%n",
                parentRuntimeLambdaHost);

        byte[] receiptlessBytes = readClassBytes(targetLoader, RECEIPTLESS_CLASS);
        try {
            Method defineClass = ClassLoader.class.getDeclaredMethod(
                    "defineClass", String.class, byte[].class, int.class, int.class);
            defineClass.setAccessible(true);
            defineClass.invoke(targetLoader, RECEIPTLESS_CLASS, receiptlessBytes, 0, receiptlessBytes.length);
            throw new IllegalStateException("receiptless definition unexpectedly passed through the JVM sink");
        } catch (InvocationTargetException error) {
            if (!(error.getCause() instanceof SecurityException)) {
                throw new IllegalStateException("receiptless definition failed for an unexpected reason", error.getCause());
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not exercise the target loader's direct JVM definition sink", error);
        }
        invoke(
                agent,
                "verifyAdmittedDelegateAudit",
                ClassLoader.class,
                targetLoader,
                String.class,
                ADMITTED_CLASS);
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_RECEIPTLESS_REJECTED class=%s cause=SecurityException%n",
                RECEIPTLESS_CLASS.replace('.', '/'));
        try {
            MethodHandles.lookup().defineClass(receiptlessBytes);
            throw new IllegalStateException("receiptless named Lookup#defineClass unexpectedly succeeded");
        } catch (SecurityException expected) {
            // A same-package Lookup and its ProtectionDomain cannot replace a Knot source receipt.
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("named Lookup fixture was not in the host package", error);
        }
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_NAMED_LOOKUP_REJECTED class=%s cause=SecurityException%n",
                RECEIPTLESS_CLASS.replace('.', '/'));

        int hiddenPolicyCallsBeforeBorrowedLookup = (int) invoke(agent, "hiddenDefinitionPolicyCallCount");
        rejectBorrowedRuntimeLookup(targetLoader);
        int hiddenPolicyCallsAfterBorrowedLookup = (int) invoke(agent, "hiddenDefinitionPolicyCallCount");
        if (hiddenPolicyCallsAfterBorrowedLookup != hiddenPolicyCallsBeforeBorrowedLookup) {
            throw new IllegalStateException("a Mod-borrowed runtime Lookup reached the delegated hidden-class policy");
        }
        System.out.println(
                "RS_FABRIC_RUNTIME_DEFINITION_BORROWED_LOOKUP_REJECTED "
                        + "lookup_host=org.apache.logging.log4j.LogManager cause=SecurityException delegated=false");
        System.out.printf(
                "RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_LIVE_OK server_thread=true target_loader_identity=%d%n",
                System.identityHashCode(targetLoader));
    }

    private static Class<?> systemClass(String name) {
        try {
            return Class.forName(name, true, ClassLoader.getSystemClassLoader());
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("definition admission test agent is not visible to the system loader", error);
        }
    }

    private static Object invoke(Class<?> owner, String name, Object... signatureAndArguments) {
        if (signatureAndArguments.length % 2 != 0) {
            throw new IllegalArgumentException("reflection bridge requires parameter-type/value pairs");
        }
        int parameterCount = signatureAndArguments.length / 2;
        Class<?>[] parameterTypes = new Class<?>[parameterCount];
        Object[] arguments = new Object[parameterCount];
        for (int index = 0; index < parameterCount; index++) {
            if (!(signatureAndArguments[index * 2] instanceof Class<?> parameterType)) {
                throw new IllegalArgumentException("reflection bridge parameter types must be Class objects");
            }
            parameterTypes[index] = parameterType;
            arguments[index] = signatureAndArguments[index * 2 + 1];
        }
        try {
            return owner.getMethod(name, parameterTypes).invoke(null, arguments);
        } catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error fatal) throw fatal;
            throw new IllegalStateException("definition admission test agent call failed: " + name, cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("definition admission test agent method is unavailable: " + name, error);
        }
    }

    private static byte[] readClassBytes(ClassLoader loader, String binaryName) {
        String resourceName = binaryName.replace('.', '/') + ".class";
        try (InputStream input = loader.getResourceAsStream(resourceName)) {
            if (input == null) throw new IllegalStateException("receiptless fixture resource is missing: " + resourceName);
            byte[] bytes = input.readAllBytes();
            if (bytes.length == 0) throw new IllegalStateException("receiptless fixture is empty: " + resourceName);
            return bytes;
        } catch (IOException error) {
            throw new IllegalStateException("could not read receiptless fixture bytes", error);
        }
    }

    private static void rejectBorrowedRuntimeLookup(ClassLoader targetLoader) {
        try {
            Class<?> host = Class.forName("org.apache.logging.log4j.LogManager", false, targetLoader);
            MethodHandles.Lookup borrowed = MethodHandles.privateLookupIn(host, MethodHandles.lookup());
            MethodHandle implementation = borrowed.findStatic(
                    System.class, "currentTimeMillis", MethodType.methodType(long.class));
            CallSite callSite = LambdaMetafactory.metafactory(
                    borrowed,
                    "getAsLong",
                    MethodType.methodType(LongSupplier.class),
                    MethodType.methodType(long.class),
                    implementation,
                    MethodType.methodType(long.class));
            LongSupplier generated = (LongSupplier) callSite.getTarget().invokeExact();
            generated.getAsLong();
            throw new IllegalStateException("a Mod borrowed Log4j's Lookup to define a lambda class");
        } catch (SecurityException expected) {
            // The JDK hidden flag is insufficient without the authentic invokedynamic call-site route.
        } catch (Throwable failure) {
            if (!hasSecurityExceptionCause(failure)) {
                throw new IllegalStateException("borrowed Log4j Lookup probe failed before admission", failure);
            }
        }
    }

    private static boolean hasSecurityExceptionCause(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 32; depth++, current = current.getCause()) {
            if (current instanceof SecurityException) return true;
        }
        return false;
    }
}
