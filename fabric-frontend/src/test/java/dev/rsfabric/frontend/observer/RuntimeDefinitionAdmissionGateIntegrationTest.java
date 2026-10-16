package dev.rsfabric.frontend.observer;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.function.Function;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Runs the JVMTI definition gate on the pinned Java 17 runtime with a test-only fault injector. */
public final class RuntimeDefinitionAdmissionGateIntegrationTest {
    public interface GateProxyInterface {
        String value();
    }

    public interface GateObjectFunctionInterface {
        Object apply(Object value);
    }

    private record GateRecordBootstrapFixture(int value) {}

    private record GateRecordBootstrapPairFixture(String value, int number) {}

    private static final String PACKAGE = "dev.rsfabric.frontend.observer.";
    private static final String INTERNAL_PACKAGE = PACKAGE.replace('.', '/');
    private static Path runtimeImageClassFile;
    private static Path decoyRuntimeImageClassFile;

    private static native void nativeFailNextThreadStateLookupForTest();

    private static native int nativeThreadStateLookupFailureCountForTest();

    private static native int nativeJniInstallWaitObservedForTest();

    private static native boolean nativeLockJimageForTest();

    private static native boolean nativeUnlockJimageForTest();

    private static native boolean nativeVerifyBootstrapBytesForTest(String internalName, byte[] classBytes);

    private RuntimeDefinitionAdmissionGateIntegrationTest() {}

    public static void main(String[] arguments) throws Throwable {
        if (arguments.length != 5) {
            throw new AssertionError(
                    "expected agent, JNI helper, java.home override, runtime class, and decoy class paths");
        }
        System.load(arguments[1]);
        require(nativeJniInstallWaitObservedForTest() != 0,
                "VMInit returned before the delayed JNI function-table installer completed");
        require(arguments[2].equals(System.getProperty("java.home")),
                "the java.home override was not applied to the live JVM");
        runtimeImageClassFile = Path.of(arguments[3]);
        decoyRuntimeImageClassFile = Path.of(arguments[4]);
        require(!java.util.Arrays.equals(
                        Files.readAllBytes(runtimeImageClassFile), Files.readAllBytes(decoyRuntimeImageClassFile)),
                "the java.home decoy JRT fixture must differ from the running JRT class bytes");

        byte[] warmArray = fixture("GateWarmArrayFixture");
        byte[] warmBuffer = fixture("GateWarmBufferFixture");
        byte[] warmLookup = fixture("GateWarmLookupFixture");
        byte[] array = fixture("GateArrayFixture");
        byte[] directBuffer = fixture("GateDirectBufferFixture");
        byte[] lookup = fixture("GateLookupFixture");
        byte[] hidden = fixture("GateHiddenFixture");
        byte[] recursive = fixture("GateRecursiveAuthorityFixture");
        byte[] unsafe = fixture("GateUnsafeFixture");
        byte[] classLoaderZero = fixture("GateClassLoaderZeroBypassFixture");
        byte[] directJni = fixture("GateDirectJniFixture");
        byte[] armRace = fixture("GateArmRaceFixture");
        byte[] armRaceRejected = fixture("GateArmRaceRejectedFixture");
        byte[] unnamedJni = fixture("GateUnnamedJniFixture");
        byte[] transformed = fixture("GateTransformedFixture");
        byte[] nativeTransformed = fixture("GateNativeTransformedFixture");
        byte[] retransformed = fixture("GateRetransformedFixture");
        byte[] denied = fixture("GateDeniedFixture");
        byte[] blocked = fixture("GateBlockedFixture");
        byte[] nested = fixture("GateNestedAfterCloseFixture");
        byte[] postTerminal = fixture("GatePostTerminalFixture");
        SourceAdmissionFixture sourceAdmission = sourceAdmissionFixture();
        GateRecordBootstrapFixture recordEqualsLeft = new GateRecordBootstrapFixture(17);
        GateRecordBootstrapFixture recordEqualsRight = new GateRecordBootstrapFixture(17);
        GateRecordBootstrapPairFixture recordPairLeft = new GateRecordBootstrapPairFixture("pair", 23);
        GateRecordBootstrapPairFixture recordPairRight = new GateRecordBootstrapPairFixture("pair", 23);

        DefiningLoader warmLoader = new DefiningLoader();
        warmLoader.define(binary("GateWarmArrayFixture"), warmArray);
        warmLoader.defineDirectBuffer(binary("GateWarmBufferFixture"), warmBuffer);
        MethodHandles.lookup().defineClass(warmLookup);
        warmUnsafeDefinitionBinding();

        if (!RuntimeClassDefinitionGate.available()) {
            throw new AssertionError("pinned JDK 17 sink bindings or JVMTI callbacks are unavailable");
        }

        assertUnwrappedClassLoaderDefinitionRejected(
                RuntimeDefinitionAdmissionGateIntegrationTest.class.getClassLoader(),
                binary("GateClassLoaderZeroBeforeArmFixture"),
                fixture("GateClassLoaderZeroBeforeArmFixture"));
        verifyUnarmedBootstrapJdkDynamicProxyDefinition();
        verifyDelayedRuntimeImageBootstrapDefinition();
        verifyBoundedJimageContention();
        verifyBoundedJimageContention();

        DefiningLoader directLoader = new DefiningLoader();
        DefiningLoader bufferLoader = new DefiningLoader();
        DefiningLoader nestedLoader = new DefiningLoader();
        DefiningLoader blockedLoader = new DefiningLoader();
        DefiningLoader deniedLoader = new DefiningLoader();
        DefiningLoader lateLoader = new DefiningLoader();
        DefiningLoader transformedLoader = new DefiningLoader();
        DefiningLoader retransformedLoader = new DefiningLoader();
        GateAuthority authority = new GateAuthority(nestedLoader, nested, recursive);
        RuntimeDefinitionSourceAdmissionAuthority sourceAuthority = new RuntimeDefinitionSourceAdmissionAuthority(
                authority, sourceAdmission.receipts(), sourceAdmission.snapshot());
        RuntimeDefinitionAdmissionTransformingTestAgent.registerTransformerAfterVerifierPreparation();
        assertRetransformationDeniedBeforeArm(GateArmRaceRetransformFixture.class);
        assertArmWaitsForUnarmedDefinition(armRace, armRaceRejected, sourceAuthority);
        assertRuntimeDefinitionSourceAdmission(sourceAdmission, authority);
        verifyJdkLambdaFormAdmission(authority);
        verifyJdkLambdaFormMethodHandleProxiesAdapterAdmission(authority);
        verifyJdkLambdaFormCallSiteAdmission(authority);
        verifyJdkLambdaFormMethodHandleLinkerAdmission(authority);
        verifyJdkLambdaFormMutableCallSiteAdmission(authority);
        verifyJdkLambdaFormRecordObjectMethodsEqualsAdmission(
                authority, recordEqualsLeft, recordEqualsRight, recordPairLeft, recordPairRight);
        verifyUnverifiedLambdaFormLookalikeDenied();
        verifyJdkDynamicProxyAdmission(authority);
        assertTransformerRegistrationFrozen();
        verifyUnwrappedBootstrapDefinitionRejections();
        verifyRuntimeImageFinalAdmission();
        AtomicReference<Throwable> blockedResult = new AtomicReference<>();
        Thread blocker = new Thread(
                new BlockedDefinitionTask(blockedLoader, blocked, blockedResult),
                "definition-admission-blocked-sink");

        assertTransformerMutationRejected(transformedLoader, transformed);
        assertNativeTransformerMutationRejected(new DefiningLoader(), nativeTransformed);
        require(RuntimeDefinitionAdmissionTransformingTestAgent.initialTransformCount() == 1,
                "the retransformation-capable Java transformer did not alter the definition bytes");
        Class<?> retransformedClass = retransformedLoader.define(
                binary("GateRetransformedFixture"), retransformed);
        require(RuntimeDefinitionAdmissionTransformingTestAgent.retransformCount() == 0,
                "the retransformation fixture was transformed before its explicit retransform");
        try {
            RuntimeDefinitionAdmissionTransformingTestAgent.instrumentation()
                    .retransformClasses(retransformedClass);
            throw new AssertionError("an unadmitted class retransformation was installed");
        } catch (ClassFormatError expected) {
            // The retransformation-capable native hook rejects class retransformation.
        }
        require(RuntimeDefinitionAdmissionTransformingTestAgent.retransformCount() == 1,
                "the Java retransformation transformer did not run");

        try {
            Class<?> bootstrapClass = Class.forName("java.time.Year", false, null);
            require(bootstrapClass.getClassLoader() == null,
                    "bootstrap class fixture was not defined by the bootstrap loader");
            directLoader.define(binary("GateArrayFixture"), array);
            bufferLoader.defineDirectBuffer(binary("GateDirectBufferFixture"), directBuffer);
            MethodHandles.lookup().defineClass(lookup);
        } catch (Throwable failure) {
            throw new AssertionError("supported ClassLoader/Lookup sink failed", failure);
        }
        DefiningLoader oversizedLoader = new DefiningLoader();
        try {
            oversizedLoader.define(binary("GateOversizedFixture"), new byte[16 * 1024 * 1024 + 1]);
            throw new AssertionError("an oversized classfile reached the authorization callback");
        } catch (ClassFormatError expected) {
            // Bounded input size is checked before allocating the native byte snapshot.
        }
        require(!oversizedLoader.hasLoaded(binary("GateOversizedFixture")),
                "an oversized classfile was published");
        try {
            MethodHandles.lookup().defineHiddenClass(hidden, false).lookupClass();
            throw new AssertionError("the authority's explicit denial of a hidden class was ignored");
        } catch (ClassFormatError | SecurityException expected) {
            // Unverified Lookup#hidden definitions fail closed before the delegated policy.
        }
        require(!authority.hiddenClassDenied.get(), "an unverified hidden-class request reached the delegated policy");
        authority.recursiveAdmissionCallbacks = true;
        try {
            new DefiningLoader().define(
                    "dev.rsfabric.frontend.observer.GateRecursiveAuthorityFixture", recursive);
            throw new AssertionError("recursive authorization unexpectedly published its fixture");
        } catch (SecurityException | ClassFormatError expected) {
            // Excessive callback reentry must fail closed before exhausting the native stack.
        } finally {
            authority.recursiveAdmissionCallbacks = false;
        }
        Throwable recursiveFailure = authority.recursiveAdmissionFailure.get();
        require(recursiveFailure instanceof SecurityException,
                "recursive authorization did not stop at the native depth bound");
        require(!nestedLoader.hasLoaded("dev/rsfabric/frontend/observer/GateRecursiveAuthorityFixture"),
                "a recursively denied class was published");
        require(RuntimeClassDefinitionGate.trustedBootstrapDefinitionCount() > 0,
                "nested bootstrap classes were not checked against exact JRT image bytes");
        nativeDefineDirect(new DefiningLoader(), INTERNAL_PACKAGE + "GateDirectJniFixture", directJni);
        DefiningLoader unnamedJniLoader = new DefiningLoader();
        Class<?> unnamedJniDefinition = nativeDefineDirect(unnamedJniLoader, null, unnamedJni);
        require(unnamedJniDefinition != null
                        && PACKAGE.concat("GateUnnamedJniFixture").equals(unnamedJniDefinition.getName())
                        && unnamedJniLoader.hasLoaded(binary("GateUnnamedJniFixture")),
                "an authorized JNI DefineClass(name=NULL) did not publish its classfile-named class");
        assertUnsafeDefinitionRejected(binary("GateUnsafeFixture"), unsafe);
        assertUnwrappedClassLoaderDefinitionRejected(
                RuntimeDefinitionAdmissionGateIntegrationTest.class.getClassLoader(),
                binary("GateClassLoaderZeroBypassFixture"), classLoaderZero);

        try {
            deniedLoader.define(binary("GateDeniedFixture"), denied);
            throw new AssertionError("the authority's explicit denial was ignored");
        } catch (SecurityException expected) {
            if (deniedLoader.hasLoaded(binary("GateDeniedFixture"))) {
                throw new AssertionError("a denied class was published");
            }
        }

        blocker.start();
        require(authority.blockEntered.await(10, TimeUnit.SECONDS), "authority callback did not block in sink");
        require(authority.drainClosed, "the active sink could not close admission without waiting");

        try {
            lateLoader.define(binary("GatePostTerminalFixture"), postTerminal);
            throw new AssertionError("a new thread entered after admission closed");
        } catch (SecurityException expected) {
            if (lateLoader.hasLoaded(binary("GatePostTerminalFixture"))) {
                throw new AssertionError("a post-close definition was published");
            }
        }
        assertDirectJniDefinitionRejected(
                lateLoader, INTERNAL_PACKAGE + "GatePostTerminalFixture", postTerminal,
                "direct JNI defined a class after admission closed");
        assertUnnamedJniDefinitionRejected(lateLoader, postTerminal);

        authority.releaseBlock.countDown();
        blocker.join(TimeUnit.SECONDS.toMillis(10));
        require(!blocker.isAlive(), "blocked sink did not finish");
        if (blockedResult.get() != null) throw new AssertionError("existing sink failed after close", blockedResult.get());
        require(authority.nestedResult.get() != null,
                "nested definition on the existing leased thread did not survive close");
        require(RuntimeClassDefinitionGate.activeLeases() == 0, "definition leases were not released");
        require(RuntimeClassDefinitionGate.awaitAndPublishTerminal(), "drained admission did not become terminal");
        require(RuntimeClassDefinitionGate.isTerminal(), "terminal state was not published");

        try {
            new DefiningLoader().define(binary("GatePostTerminalFixture"), postTerminal);
            throw new AssertionError("a definition entered after terminal publication");
        } catch (SecurityException expected) {
            // Expected: terminal admission rejects every new outer lease.
        }
        assertDirectJniDefinitionRejected(
                new DefiningLoader(), INTERNAL_PACKAGE + "GatePostTerminalFixture", postTerminal,
                "direct JNI defined a class after terminal publication");
        System.out.println("runtime definition admission gate agent live test passed");
    }

    private static void warmUnsafeDefinitionBinding() throws Exception {
        Object unsafe = unsafeSingleton();
        Method defineClass0 = unsafe.getClass().getDeclaredMethod(
                "defineClass0", String.class, byte[].class, int.class, int.class,
                ClassLoader.class, ProtectionDomain.class);
        defineClass0.setAccessible(true);
        try {
            defineClass0.invoke(unsafe, PACKAGE + "InvalidWarmFixture", new byte[] {0}, 0, 1,
                    new DefiningLoader(), null);
            throw new AssertionError("malformed warmup class unexpectedly defined");
        } catch (InvocationTargetException expected) {
            // Binding occurs before the VM rejects the malformed classfile.
        }
    }

    private static void verifyJdkLambdaFormAdmission(GateAuthority authority) throws Exception {
        int before = authority.jdkLambdaFormDirectHandleAdmissions.get();
        Class.forName("java.lang.SecurityManager", true, null);
        require(authority.jdkLambdaFormDirectHandleAdmissions.get() > before,
                "JDK 17 direct MethodHandle LambdaForm generation did not reach its exact authenticated route");
    }

    private static void verifyJdkLambdaFormMethodHandleProxiesAdapterAdmission(GateAuthority authority)
            throws Throwable {
        int before = authority.jdkLambdaFormMethodHandleProxiesAdapterAdmissions.get();
        java.lang.invoke.MethodHandle target = MethodHandles.lookup().findStatic(
                RuntimeDefinitionAdmissionGateIntegrationTest.class,
                "adaptedProxyValue",
                java.lang.invoke.MethodType.methodType(String.class, String.class));
        GateObjectFunctionInterface proxy = (GateObjectFunctionInterface)
                java.lang.invoke.MethodHandleProxies.asInterfaceInstance(GateObjectFunctionInterface.class, target);
        require("proxy-adapter-ok".equals(proxy.apply("ok")),
                "MethodHandleProxies did not preserve its adapted interface result");
        require(authority.jdkLambdaFormMethodHandleProxiesAdapterAdmissions.get() > before,
                "MethodHandleProxies did not use the exact JDK LambdaForm adapter route");
    }

    private static String adaptedProxyValue(String value) {
        return "proxy-adapter-" + value;
    }

    private static void verifyJdkLambdaFormCallSiteAdmission(GateAuthority authority) throws Exception {
        int before = authority.jdkLambdaFormIndyBootstrapAdmissions.get();
        DefiningLoader loader = new DefiningLoader();
        Class<?> fixture = loader.define(binary("GateCallSiteFixture"), callSiteFixture());
        Object result = fixture.getMethod("invoke").invoke(null);
        require("call-site-ok".equals(result), "the admitted invokedynamic call site returned the wrong value");
        require(authority.jdkLambdaFormIndyBootstrapAdmissions.get() > before,
                "the invokedynamic fixture did not exercise the exact JDK bootstrap LambdaForm route");
    }

    private static void verifyJdkLambdaFormMutableCallSiteAdmission(GateAuthority authority) throws Exception {
        int before = authority.jdkLambdaFormCallSiteAdmissions.get();
        DefiningLoader loader = new DefiningLoader();
        Class<?> fixture = loader.define(
                binary("GateMutableCallSiteFixture"), mutableCallSiteFixture());
        Object result = fixture.getMethod("invoke").invoke(null);
        require("mutable-call-site-ok".equals(result), "the mutable invokedynamic call site returned the wrong value");
        require(authority.jdkLambdaFormCallSiteAdmissions.get() > before,
                "the mutable invokedynamic fixture did not exercise its exact CallSite LambdaForm route");
    }

    private static void verifyJdkLambdaFormRecordObjectMethodsEqualsAdmission(
            GateAuthority authority,
            GateRecordBootstrapFixture left,
            GateRecordBootstrapFixture right,
            GateRecordBootstrapPairFixture pairLeft,
            GateRecordBootstrapPairFixture pairRight) {
        int varargsBefore = authority.jdkLambdaFormBootstrapVarargsAdapterAdmissions.get();
        int bootstrapAdapterBefore = authority.jdkLambdaFormIndyBootstrapAdapterAdmissions.get();
        require(left.equals(right), "the JDK record equals bootstrap returned the wrong value");
        require(authority.jdkLambdaFormBootstrapVarargsAdapterAdmissions.get() > varargsBefore,
                "the ObjectMethods bootstrap did not use its exact JDK varargs-adapter LambdaForm route");
        require(authority.jdkLambdaFormIndyBootstrapAdapterAdmissions.get() > bootstrapAdapterBefore,
                "the invokedynamic bootstrap did not use its exact JDK adapter LambdaForm route");
        int methodHandleConstantBefore = authority.jdkLambdaFormMethodHandleConstantLinkAdmissions.get();
        require(pairLeft.equals(pairRight), "the JDK multi-field record equals bootstrap returned the wrong value");
        require(authority.jdkLambdaFormMethodHandleConstantLinkAdmissions.get() > methodHandleConstantBefore,
                "record component method handles did not use the exact JDK method-handle constant route");
    }

    private static void verifyJdkLambdaFormMethodHandleLinkerAdmission(GateAuthority authority) throws Throwable {
        int before = authority.jdkLambdaFormMethodHandleLinkerAdmissions.get();
        int concatBefore = authority.jdkLambdaFormStringConcatAdmissions.get();
        require("javac-concat-ok".equals(concatenate("ok")),
                "the javac string-concat fixture returned the wrong value");
        java.lang.invoke.CallSite callSite = java.lang.invoke.StringConcatFactory.makeConcatWithConstants(
                MethodHandles.lookup(),
                "runtimeDefinitionAdmissionStringConcat",
                java.lang.invoke.MethodType.methodType(String.class, String.class, long.class, Object.class),
                "concat-\u0001-\u0001-\u0001");
        String result = (String) callSite.getTarget().invokeExact("ok", 7L, (Object) "value");
        require("concat-ok-7-value".equals(result), "the string-concat fixture returned the wrong value");
        require(authority.jdkLambdaFormMethodHandleLinkerAdmissions.get() > before,
                "the invokeExact fixture did not exercise its exact JDK MethodHandle linker route");
        require(authority.jdkLambdaFormStringConcatAdmissions.get() > concatBefore,
                "the StringConcatFactory fixture did not exercise its exact LambdaForm route");
    }

    private static String concatenate(String value) {
        return "javac-concat-" + value;
    }

    private static void verifyUnverifiedLambdaFormLookalikeDenied() throws Exception {
        byte[] lookalike = hiddenClassFixture(INTERNAL_PACKAGE + "LambdaForm$Spoof");
        try {
            MethodHandles.lookup().defineHiddenClass(lookalike, false, MethodHandles.Lookup.ClassOption.NESTMATE);
            throw new AssertionError("a lookalike LambdaForm hidden class was admitted without a JDK generation route");
        } catch (SecurityException expected) {
            // A matching suffix cannot stand in for an authenticated JDK package and stack route.
        }
    }

    public static java.lang.invoke.CallSite bootstrapCallSite(
            java.lang.invoke.MethodHandles.Lookup lookup,
            String name,
            java.lang.invoke.MethodType type) {
        if (!"()Ljava/lang/String;".equals(type.toMethodDescriptorString())) {
            throw new IllegalArgumentException("unexpected test call-site type: " + type);
        }
        return new java.lang.invoke.ConstantCallSite(
                java.lang.invoke.MethodHandles.constant(String.class, "call-site-ok"));
    }

    public static java.lang.invoke.CallSite bootstrapMutableCallSite(
            java.lang.invoke.MethodHandles.Lookup lookup,
            String name,
            java.lang.invoke.MethodType type) {
        if (!"()Ljava/lang/String;".equals(type.toMethodDescriptorString())) {
            throw new IllegalArgumentException("unexpected mutable call-site type: " + type);
        }
        java.lang.invoke.MutableCallSite callSite = new java.lang.invoke.MutableCallSite(type);
        callSite.setTarget(java.lang.invoke.MethodHandles.constant(String.class, "mutable-call-site-ok"));
        return callSite;
    }

    private static byte[] callSiteFixture() {
        return callSiteFixture("GateCallSiteFixture", "bootstrapCallSite");
    }

    private static byte[] mutableCallSiteFixture() {
        return callSiteFixture("GateMutableCallSiteFixture", "bootstrapMutableCallSite");
    }

    private static byte[] callSiteFixture(String fixtureName, String bootstrapMethodName) {
        String owner = INTERNAL_PACKAGE + "RuntimeDefinitionAdmissionGateIntegrationTest";
        String bootstrapDescriptor = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                + "Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                INTERNAL_PACKAGE + fixtureName, null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "invoke", "()Ljava/lang/String;", null, null);
        method.visitCode();
        method.visitInvokeDynamicInsn("testCallSite", "()Ljava/lang/String;",
                new Handle(Opcodes.H_INVOKESTATIC, owner, bootstrapMethodName, bootstrapDescriptor, false));
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 0);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] hiddenClassFixture(String internalName) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                internalName, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void verifyJdkDynamicProxyAdmission(GateAuthority authority) {
        int before = authority.jdkDynamicProxyAdmissions.get();
        GateProxyInterface proxy = (GateProxyInterface) java.lang.reflect.Proxy.newProxyInstance(
                RuntimeDefinitionAdmissionGateIntegrationTest.class.getClassLoader(),
                new Class<?>[] {GateProxyInterface.class},
                new GateProxyHandler());
        require("proxy-ok".equals(proxy.value()), "the admitted JDK proxy did not delegate its interface method");
        require(authority.jdkDynamicProxyAdmissions.get() > before,
                "JDK 17 ProxyBuilder output did not reach its exact named-class admission route");
    }

    private static final class GateProxyHandler implements java.lang.reflect.InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            return "proxy-ok";
        }
    }

    private static void assertUnsafeDefinitionRejected(String name, byte[] bytes) throws Exception {
        Object unsafe = unsafeSingleton();
        Method defineClass0 = unsafe.getClass().getDeclaredMethod(
                "defineClass0", String.class, byte[].class, int.class, int.class,
                ClassLoader.class, ProtectionDomain.class);
        defineClass0.setAccessible(true);
        DefiningLoader loader = new DefiningLoader();
        try {
            defineClass0.invoke(unsafe, name, bytes, 0, bytes.length, loader, null);
            throw new AssertionError("the Unsafe definition path was not rejected");
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (!(cause instanceof SecurityException) && !(cause instanceof ClassFormatError)) {
                throw new AssertionError("Unsafe definition failed for an unexpected reason", cause);
            }
        }
        if (loader.hasLoaded(name)) throw new AssertionError("the Unsafe path published a rejected class");
    }

    private static void assertUnwrappedClassLoaderDefinitionRejected(
            ClassLoader loader, String name, byte[] bytes) {
        assertUnwrappedDefinitionRejected(
                loader, name, bytes,
                "an unwrapped ClassLoader.defineClass1 definition was admitted");
    }

    private static void assertUnwrappedDefinitionRejected(
            ClassLoader loader, String name, byte[] bytes, String message) {
        long rejectedHooksBefore = RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount();
        try {
            nativeDefineClassLoaderOneUnwrapped(loader, name, bytes);
            throw new AssertionError(message);
        } catch (ClassFormatError expected) {
            // The native hook rejects the VM entry made without a lease-owning wrapper.
        }
        require(RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount() > rejectedHooksBefore,
                "the unwrapped ClassLoader.defineClass1 call did not reach the rejecting native hook");
    }

    private static void verifyUnwrappedBootstrapDefinitionRejections() throws Exception {
        String runtimeClassName = "java/time/format/DateTimeFormatterBuilder";
        byte[] modifiedRuntimeBytes = runtimeImageClassBytes(runtimeClassName).clone();
        modifiedRuntimeBytes[modifiedRuntimeBytes.length - 1] ^= 1;
        assertUnwrappedDefinitionRejected(
                null, runtimeClassName.replace('/', '.'), modifiedRuntimeBytes,
                "altered JRT bytes were admitted through an unwrapped bootstrap definition");

        String outsideImageName = binary("GateBootstrapOutOfImageFixture");
        assertUnwrappedDefinitionRejected(
                null, outsideImageName, fixture("GateBootstrapOutOfImageFixture"),
                "out-of-image class bytes were admitted through an unwrapped bootstrap definition");
        try {
            Class.forName(outsideImageName, false, null);
            throw new AssertionError("the rejected out-of-image bootstrap class was published");
        } catch (ClassNotFoundException expected) {
            // The native hook rejected the definition before the bootstrap loader published it.
        }
    }

    private static void verifyUnarmedBootstrapJdkDynamicProxyDefinition() {
        long rejectedHooksBefore = RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount();
        Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                null,
                new Class<?>[] {Runnable.class, Cloneable.class, java.io.Serializable.class},
                new GateProxyHandler());
        Class<?> proxyClass = proxy.getClass();
        require(proxyClass.getClassLoader() == null,
                "the bootstrap-only JDK proxy fixture did not use the bootstrap loader");
        require(proxyClass.getName().startsWith("jdk.proxy1.$Proxy"),
                "the bootstrap-only JDK proxy fixture has an unexpected generated name");
        require(RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount() == rejectedHooksBefore,
                "the exact unarmed JDK ProxyBuilder route was rejected by the native class hook");

        String counterfeitInternalName = "jdk/proxy1/$Proxy8191";
        assertUnwrappedDefinitionRejected(
                null,
                counterfeitInternalName.replace('/', '.'),
                hiddenClassFixture(counterfeitInternalName),
                "a proxy-shaped bootstrap class without the JDK ProxyBuilder route was admitted");
        System.out.printf(
                "RS_FABRIC_UNARMED_BOOTSTRAP_PROXY_OK loader=null class=%s counterfeit_rejected=true%n",
                proxyClass.getName());
    }

    private static void assertTransformerRegistrationFrozen() throws Exception {
        require(RuntimeDefinitionAdmissionTransformingTestAgent.tryRegisterLateMutatingTransformer(),
                "a Java transformer was registered after the final verifier was armed");
        require(RuntimeDefinitionAdmissionTransformingTestAgent.tryRemoveFinalDefinitionTransformer(),
                "the final Java definition verifier was removed after the gate was armed");
        require(RuntimeDefinitionAdmissionTransformingTestAgent.trySetFinalTransformerNativeMethodPrefix(),
                "a Java transformer native-method prefix changed after the gate was armed");

        DefiningLoader loader = new DefiningLoader();
        Class<?> fixtureClass = loader.define(
                binary("GateLateTransformerFixture"), fixture("GateLateTransformerFixture"));
        Method marker = fixtureClass.getDeclaredMethod("marker");
        marker.setAccessible(true);
        require("original".equals(marker.invoke(null)),
                "a transformer registered after arm changed the class bytes");

        DefiningLoader preArmLateLoader = new DefiningLoader();
        long rejectedHooksBefore = RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount();
        try {
            preArmLateLoader.define(
                    binary("GateArmLateTransformerFixture"), fixture("GateArmLateTransformerFixture"));
            throw new AssertionError("a transformer registered between verifier preparation and arm bypassed the final verifier");
        } catch (ClassFormatError expected) {
            // Arm installs its verifier after closing and draining this pre-arm registration.
        }
        require(RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount() == rejectedHooksBefore,
                "the native hook unexpectedly claimed an authorized pre-arm Java mutation");
        require(!preArmLateLoader.hasLoaded(binary("GateArmLateTransformerFixture")),
                "the pre-arm transformer mutation was published");
    }

    private static void assertDirectJniDefinitionRejected(
            ClassLoader loader, String internalName, byte[] bytes, String message) {
        try {
            nativeDefineDirect(loader, internalName, bytes);
            throw new AssertionError(message);
        } catch (SecurityException | ClassFormatError expected) {
            // Both the JNI wrapper and the classfile hook fail closed.
        }
    }

    private static void assertUnnamedJniDefinitionRejected(ClassLoader loader, byte[] bytes) {
        assertUnnamedJniDefinitionRejected(
                loader, bytes, "an unnamed JNI definition bypassed classfile-name admission");
    }

    private static void assertUnnamedJniDefinitionRejected(ClassLoader loader, byte[] bytes, String message) {
        try {
            nativeDefineDirect(loader, null, bytes);
            throw new AssertionError(message);
        } catch (SecurityException | ClassFormatError expected) {
            // The gate retains closed-admission enforcement when JNI omits its optional name.
        }
    }

    private static void assertTransformerMutationRejected(DefiningLoader loader, byte[] bytes) {
        long rejectedHooksBefore = RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount();
        try {
            loader.define(binary("GateTransformedFixture"), bytes);
            throw new AssertionError("a post-authorization Java transformer changed admitted bytes; transforms="
                    + RuntimeDefinitionAdmissionTransformingTestAgent.initialTransformCount());
        } catch (ClassFormatError expected) {
            // The final Java verifier rejects the byte mutation after the native hook sees its input.
        }
        require(RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount() == rejectedHooksBefore,
                "the native hook unexpectedly claimed it had rejected a Java-only transformation");
        require(!loader.hasLoaded(binary("GateTransformedFixture")),
                "a Java-transformed class was published by the final definition verifier");
    }

    private static void assertNativeTransformerMutationRejected(DefiningLoader loader, byte[] bytes) {
        long rejectedHooksBefore = RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount();
        try {
            try {
                loader.define(binary("GateNativeTransformedFixture"), bytes);
                throw new AssertionError("the native ClassFileLoadHook accepted transformed bytes");
            } catch (ClassFormatError expected) {
            }
        } catch (SecurityException failure) {
            throw new AssertionError("native transformer mutation was denied before reaching the class hook", failure);
        }
        long rejectedHooksAfter = RuntimeClassDefinitionGate.nativeRejectedClassFileHookCount();
        require(rejectedHooksAfter > rejectedHooksBefore,
                "the native ClassFileLoadHook did not reject transformed bytes");
        require(!loader.hasLoaded(binary("GateNativeTransformedFixture")),
                "a Java-transformed class was published by the native ClassFileLoadHook");
    }

    private static void verifyDelayedRuntimeImageBootstrapDefinition() throws Exception {
        String internalName = "java/time/format/DateTimeFormatterBuilder";
        long before = RuntimeClassDefinitionGate.nativeTrustedBootstrapClassFileHookCount();
        Class<?> runtimeClass = Class.forName(internalName.replace('/', '.'), false, null);
        require(runtimeClass.getClassLoader() == null,
                "the delayed runtime-image fixture was not defined by the bootstrap loader");
        long after = RuntimeClassDefinitionGate.nativeTrustedBootstrapClassFileHookCount();
        require(after > before,
                "the first delayed bootstrap definition did not pass the native exact-JRT hook");
    }

    private static void verifyBoundedJimageContention() throws Exception {
        String internalName = "java/time/format/DateTimeFormatterBuilder";
        byte[] exactBytes = runtimeImageClassBytes(internalName);
        require(nativeLockJimageForTest(), "could not acquire the test JImage mutex");
        long start = System.nanoTime();
        boolean accepted;
        try {
            accepted = nativeVerifyBootstrapBytesForTest(internalName, exactBytes);
        } finally {
            require(nativeUnlockJimageForTest(), "could not release the test JImage mutex");
        }
        long elapsed = System.nanoTime() - start;
        require(!accepted, "JImage verification passed while its lookup mutex was held by another operation");
        require(elapsed < TimeUnit.MILLISECONDS.toNanos(500),
                "JImage mutex contention exceeded its bounded fail-closed deadline: " + elapsed + " ns");
    }

    private static void verifyRuntimeImageFinalAdmission() throws Exception {
        String internalName = "java/time/format/DateTimeFormatterBuilder";
        byte[] exactRuntimeBytes = runtimeImageClassBytes(internalName);
        require(RuntimeClassDefinitionGate.nativeVerifyFinalDefinition(
                        null, internalName, null, exactRuntimeBytes),
                "exact JRT bytes were denied by the final definition verifier");
        byte[] modifiedRuntimeBytes = exactRuntimeBytes.clone();
        modifiedRuntimeBytes[modifiedRuntimeBytes.length - 1] ^= 1;
        require(!RuntimeClassDefinitionGate.nativeVerifyFinalDefinition(
                        null, internalName, null, modifiedRuntimeBytes),
                "modified JRT bytes were accepted without a definition ticket");
        require(!RuntimeClassDefinitionGate.nativeVerifyFinalDefinition(
                        new DefiningLoader(), internalName, null, exactRuntimeBytes),
                "the JRT exception was accepted for an application classloader");
        require(!RuntimeClassDefinitionGate.nativeVerifyFinalDefinition(
                        null, INTERNAL_PACKAGE + "GateArrayFixture", null, fixture("GateArrayFixture")),
                "non-JRT bytes were accepted for an unleased bootstrap definition");
    }

    private static byte[] runtimeImageClassBytes(String internalName) throws Exception {
        if (!"java/time/format/DateTimeFormatterBuilder".equals(internalName)) {
            throw new AssertionError("the live fixture requested an unexpected runtime class: " + internalName);
        }
        return Files.readAllBytes(runtimeImageClassFile);
    }

    private static SourceAdmissionFixture sourceAdmissionFixture() throws Exception {
        String admittedBinaryName = "dev.rsfabric.frontend.observer.GateSourceReceiptFixture";
        String deniedBinaryName = "dev.rsfabric.frontend.observer.GateSourceDeniedFixture";
        String admittedResource = admittedBinaryName.replace('.', '/') + ".class";
        String deniedResource = deniedBinaryName.replace('.', '/') + ".class";
        byte[] admittedBytes = sourceLambdaFixture();
        byte[] deniedBytes = fixture("GateSourceDeniedFixture");
        Path artifact = Files.createTempFile("rsfabric-definition-source-admission-", ".jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(artifact))) {
            output.putNextEntry(new JarEntry(admittedResource));
            output.write(admittedBytes);
            output.closeEntry();
            output.putNextEntry(new JarEntry(deniedResource));
            output.write(deniedBytes);
            output.closeEntry();
        }
        DefiningLoader loader = new DefiningLoader();
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("source-admission-test", artifact)),
                loader, RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        URL admittedUrl = new URL("jar:" + artifact.toUri().toURL().toExternalForm() + "!/" + admittedResource);
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(artifact.toUri().toURL(), (java.security.cert.Certificate[]) null),
                null, loader, null);
        return new SourceAdmissionFixture(
                admittedBinaryName, admittedBytes, admittedResource, admittedUrl,
                deniedBinaryName, deniedBytes, loader, protectionDomain,
                new RuntimeDefinitionSourceReceiptRegistry(), snapshot);
    }

    private static byte[] sourceLambdaFixture() {
        String owner = INTERNAL_PACKAGE + "GateSourceReceiptFixture";
        String functionDescriptor = "Ljava/util/function/Function;";
        String implementationDescriptor = "(IILjava/util/function/Function;Ljava/lang/Object;)Ljava/lang/Object;";
        String bootstrapDescriptor = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
                + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;"
                + "Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                owner, null, "java/lang/Object", null);

        MethodVisitor adapt = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "adapt",
                "(II" + functionDescriptor + ")" + functionDescriptor,
                null,
                null);
        adapt.visitCode();
        adapt.visitVarInsn(Opcodes.ILOAD, 0);
        adapt.visitVarInsn(Opcodes.ILOAD, 1);
        adapt.visitVarInsn(Opcodes.ALOAD, 2);
        adapt.visitInvokeDynamicInsn(
                "apply",
                "(II" + functionDescriptor + ")" + functionDescriptor,
                new Handle(Opcodes.H_INVOKESTATIC,
                        "java/lang/invoke/LambdaMetafactory", "metafactory", bootstrapDescriptor, false),
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"),
                new Handle(Opcodes.H_INVOKESTATIC, owner, "lambda$adapt$0", implementationDescriptor, false),
                Type.getMethodType("(Ljava/lang/Object;)Ljava/lang/Object;"));
        adapt.visitInsn(Opcodes.ARETURN);
        adapt.visitMaxs(3, 3);
        adapt.visitEnd();

        MethodVisitor implementation = writer.visitMethod(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                "lambda$adapt$0",
                implementationDescriptor,
                null,
                null);
        implementation.visitCode();
        implementation.visitVarInsn(Opcodes.ALOAD, 2);
        implementation.visitVarInsn(Opcodes.ALOAD, 3);
        implementation.visitMethodInsn(
                Opcodes.INVOKEINTERFACE,
                "java/util/function/Function",
                "apply",
                "(Ljava/lang/Object;)Ljava/lang/Object;",
                true);
        implementation.visitInsn(Opcodes.ARETURN);
        implementation.visitMaxs(2, 4);
        implementation.visitEnd();

        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void assertRuntimeDefinitionSourceAdmission(
            SourceAdmissionFixture fixture, GateAuthority authority) throws Exception {
        Object delegate = new Object();
        Object token = fixture.receipts().begin(delegate, fixture.loader(), fixture.admittedBinaryName());
        fixture.receipts().captureRaw(
                delegate, fixture.admittedResource(), fixture.admittedUrl(), fixture.admittedBytes());
        fixture.receipts().capturePreMixinBytes(
                delegate, fixture.admittedBinaryName(), fixture.admittedBytes());
        fixture.receipts().captureDefinitionBytes(
                delegate, fixture.admittedBinaryName(), fixture.admittedBytes());
        Class<?> admitted = null;
        try {
            admitted = fixture.loader().defineWithProtectionDomain(
                    fixture.admittedBinaryName(), fixture.admittedBytes(), fixture.protectionDomain());
            require(admitted.getClassLoader() == fixture.loader(),
                    "a target-loader class with a matching source receipt was not admitted");
        } finally {
            fixture.receipts().finish(token, admitted, fixture.snapshot());
        }

        Function<Object, Object> identity = Function.identity();
        int targetMethodAdmissionsBefore = authority.jdkLambdaFormIndyTargetMethodAdmissions.get();
        @SuppressWarnings("unchecked")
        Function<Object, Object> receiptBackedLambda = (Function<Object, Object>) admitted
                .getMethod("adapt", int.class, int.class, Function.class)
                .invoke(null, 1, 10, identity);
        Object lambdaResult = receiptBackedLambda.apply("receipt-backed-lambda");
        require("receipt-backed-lambda".equals(lambdaResult),
                "the source-receipt-backed invokedynamic lambda returned the wrong value");
        require(authority.jdkLambdaFormIndyTargetMethodAdmissions.get() > targetMethodAdmissionsBefore,
                "the receipt-backed invokedynamic lambda did not use the exact JDK target-method LambdaForm route");

        try {
            fixture.loader().defineWithProtectionDomain(
                    fixture.deniedBinaryName(), fixture.deniedBytes(), fixture.protectionDomain());
            throw new AssertionError("a target-loader class without a source receipt was admitted");
        } catch (ClassFormatError | SecurityException expected) {
            // The live native sink rejects a target-loader definition without matching source evidence.
        }
        require(!fixture.loader().hasLoaded(fixture.deniedBinaryName()),
                "a target-loader class without source evidence was published");
    }

    private static void assertArmWaitsForUnarmedDefinition(
            byte[] inFlightBytes,
            byte[] rejectedBytes,
            RuntimeDefinitionSourceAdmissionAuthority authority)
            throws Exception {
        RuntimeDefinitionAdmissionTransformingTestAgent.blockNextArmRaceDefinition();
        java.lang.instrument.Instrumentation instrumentation =
                RuntimeDefinitionAdmissionTransformingTestAgent.instrumentation();
        AtomicReference<Throwable> definitionFailure = new AtomicReference<>();
        AtomicReference<Throwable> registrationFailure = new AtomicReference<>();
        AtomicBoolean registrationReturned = new AtomicBoolean();
        CountDownLatch registrationAttempted = new CountDownLatch(1);
        DefiningLoader inFlightLoader = new DefiningLoader();
        Thread definition = new Thread(
                new UnarmedArmRaceDefinitionTask(inFlightLoader, inFlightBytes, definitionFailure),
                "definition-admission-pre-arm-sink");
        definition.setDaemon(true);
        Thread registration = new Thread(() -> {
            registrationAttempted.countDown();
            try {
                instrumentation.addTransformer(new java.lang.instrument.ClassFileTransformer() {
                    @Override
                    public byte[] transform(
                            ClassLoader loader,
                            String className,
                            Class<?> classBeingRedefined,
                            ProtectionDomain protectionDomain,
                            byte[] classfileBuffer) {
                        return null;
                    }
                }, true);
                registrationReturned.set(true);
            } catch (Throwable problem) {
                registrationFailure.set(problem);
            }
        }, "definition-admission-transformer-registration");
        registration.setDaemon(true);
        AtomicReference<Boolean> armResult = new AtomicReference<>();
        Thread armer = new Thread(new ArmAdmissionTask(authority, armResult),
                "definition-admission-arm-barrier");
        armer.setDaemon(true);

        try {
            synchronized (instrumentation) {
                definition.start();
                require(RuntimeDefinitionAdmissionTransformingTestAgent.awaitArmRaceDefinition(),
                        "the Java transformer did not pause the pre-arm definition sink");
                registration.start();
                require(registrationAttempted.await(2, TimeUnit.SECONDS),
                        "the transformer registration thread did not start");
                awaitBlockedTransformerRegistration(registration);

                armer.start();
                long armDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!RuntimeClassDefinitionGate.isArming() && System.nanoTime() < armDeadline) Thread.yield();
                require(RuntimeClassDefinitionGate.isArming(),
                        "arm did not wait behind the active definition sink");
                RuntimeDefinitionAdmissionTransformingTestAgent.releaseArmRaceDefinition();

                long registrationCloseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (!RuntimeClassDefinitionGate.isTransformerRegistrationClosed()
                        && System.nanoTime() < registrationCloseDeadline) Thread.yield();
                require(RuntimeClassDefinitionGate.isTransformerRegistrationClosed(),
                        "arm did not close transformer registration while its monitor was contended");
                try {
                    new DefiningLoader().define(binary("GateArmRaceRejectedFixture"), rejectedBytes);
                    throw new AssertionError("a new definition crossed the arm barrier");
                } catch (SecurityException expected) {
                    // New sinks fail closed while arm drains definitions and registrations.
                }
            }
        } finally {
            // Keep assertion failures from stranding the transformer or its in-flight callers.
            RuntimeDefinitionAdmissionTransformingTestAgent.releaseArmRaceDefinition();
            definition.join(TimeUnit.SECONDS.toMillis(10));
            registration.join(TimeUnit.SECONDS.toMillis(10));
            armer.join(TimeUnit.SECONDS.toMillis(10));
        }
        require(!definition.isAlive(), "pre-arm definition did not complete");
        require(!registration.isAlive(), "contended transformer registration did not complete");
        require(!armer.isAlive(), "admission arm did not finish after the pre-arm sink completed");
        if (definitionFailure.get() != null) {
            throw new AssertionError("the already-started unarmed sink did not finish before arm", definitionFailure.get());
        }
        require(!registrationReturned.get(),
                "a transformer registration already in flight crossed the arm barrier");
        require(registrationFailure.get() instanceof SecurityException,
                "the transformer registration blocked during arm was not explicitly rejected: "
                        + registrationFailure.get());
        require(armResult.get() == Boolean.TRUE, "the admission gate did not arm after existing sinks drained");
        require(!RuntimeClassDefinitionGate.isArming(), "admission arm barrier remained open after publication");
    }

    private static void awaitBlockedTransformerRegistration(Thread registration) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            boolean inAddTransformer = false;
            for (StackTraceElement frame : registration.getStackTrace()) {
                if ("sun.instrument.InstrumentationImpl".equals(frame.getClassName())
                        && "addTransformer".equals(frame.getMethodName())) {
                    inAddTransformer = true;
                    break;
                }
            }
            if (registration.getState() == Thread.State.BLOCKED && inAddTransformer) return;
            Thread.yield();
        }
        throw new AssertionError(
                "the transformer registration did not block inside InstrumentationImpl.addTransformer");
    }

    private static void assertRetransformationDeniedBeforeArm(Class<?> fixture) {
        try {
            RuntimeDefinitionAdmissionTransformingTestAgent.instrumentation().retransformClasses(fixture);
            throw new AssertionError("class retransformation was accepted before the gate armed");
        } catch (ClassFormatError expected) {
            // Retransformation has no wrapped sink that can hold a lease through VM installation.
        } catch (Exception failure) {
            throw new AssertionError("pre-arm retransformation failed for an unexpected reason", failure);
        }
    }

    private static Object unsafeSingleton() throws Exception {
        Class<?> unsafeClass = Class.forName("jdk.internal.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return singleton.get(null);
    }

    private static byte[] fixture(String simpleName) throws Exception {
        String resource = "/" + INTERNAL_PACKAGE + simpleName + ".class";
        try (InputStream input = RuntimeDefinitionAdmissionGateIntegrationTest.class.getResourceAsStream(resource)) {
            if (input == null) throw new AssertionError("missing compiled fixture " + resource);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            return bytes.toByteArray();
        }
    }

    private static String binary(String simpleName) {
        return PACKAGE + simpleName;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record SourceAdmissionFixture(
            String admittedBinaryName,
            byte[] admittedBytes,
            String admittedResource,
            URL admittedUrl,
            String deniedBinaryName,
            byte[] deniedBytes,
            DefiningLoader loader,
            ProtectionDomain protectionDomain,
            RuntimeDefinitionSourceReceiptRegistry receipts,
            RuntimeClassOriginSnapshot snapshot) {}

    private static native Class<?> nativeDefineDirect(
            ClassLoader loader, String internalName, byte[] classBytes);

    private static native Class<?> nativeDefineClassLoaderOneUnwrapped(
            ClassLoader loader, String internalName, byte[] classBytes);

    static final class DefiningLoader extends ClassLoader {
        Class<?> define(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }

        Class<?> defineDirectBuffer(String name, byte[] bytes) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(bytes.length);
            buffer.put(bytes).flip();
            return defineClass(name, buffer, null);
        }

        Class<?> defineWithProtectionDomain(String name, byte[] bytes, ProtectionDomain domain) {
            return defineClass(name, bytes, 0, bytes.length, domain);
        }

        boolean hasLoaded(String name) {
            return findLoadedClass(name) != null;
        }
    }

    private static final class BlockedDefinitionTask implements Runnable {
        private final DefiningLoader loader;
        private final byte[] bytes;
        private final AtomicReference<Throwable> result;

        private BlockedDefinitionTask(
                DefiningLoader loader, byte[] bytes, AtomicReference<Throwable> result) {
            this.loader = loader;
            this.bytes = bytes;
            this.result = result;
        }

        @Override
        public void run() {
            try {
                loader.define(binary("GateBlockedFixture"), bytes);
            } catch (Throwable failure) {
                result.set(failure);
            }
        }
    }

    private static final class GateAuthority implements RuntimeDefinitionPolicy {
        private final DefiningLoader nestedLoader;
        private final byte[] nestedBytes;
        private final byte[] recursiveBytes;
        private final CountDownLatch blockEntered = new CountDownLatch(1);
        private final CountDownLatch releaseBlock = new CountDownLatch(1);
        private final AtomicReference<Class<?>> nestedResult = new AtomicReference<>();
        private final AtomicReference<Throwable> recursiveAdmissionFailure = new AtomicReference<>();
        private final AtomicBoolean hiddenClassDenied = new AtomicBoolean();
        private final AtomicInteger jdkLambdaFormDirectHandleAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormCallSiteAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormIndyBootstrapAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormStringConcatAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormMethodHandleLinkerAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormIndyTargetMethodAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormRecordObjectMethodsEqualsAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormBootstrapVarargsAdapterAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormIndyBootstrapAdapterAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormMethodHandleConstantLinkAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormIndyCustomizeAdmissions = new AtomicInteger();
        private final AtomicInteger jdkLambdaFormMethodHandleProxiesAdapterAdmissions = new AtomicInteger();
        private final AtomicInteger jdkDynamicProxyAdmissions = new AtomicInteger();
        private volatile boolean recursiveAdmissionCallbacks;
        private volatile boolean drainClosed;

        private GateAuthority(DefiningLoader nestedLoader, byte[] nestedBytes, byte[] recursiveBytes) {
            this.nestedLoader = nestedLoader;
            this.nestedBytes = nestedBytes;
            this.recursiveBytes = recursiveBytes;
        }

        @Override
        public boolean authorize(long admissionIdentity, ClassLoader definingLoader, Class<?> lookupClass,
                String internalName, byte[] exactClassBytes, ProtectionDomain protectionDomain,
                RuntimeDefinitionEvidence evidence) {
            if ("dev/rsfabric/frontend/observer/GateDeniedFixture".equals(internalName)) return false;
            if (evidence.verifiedJdkRuntimeRoute() == RuntimeDefinitionRoute.JDK_DYNAMIC_PROXY) {
                if (evidence.hiddenClass() || evidence.definitionFlags() != 0
                        || evidence.sourceOrigin() != null || !evidence.sourceModIds().isEmpty()
                        || evidence.definitionReceiptBacked() || evidence.lookupHostReceiptBacked()
                        || evidence.trustedRuntimeArtifact() || evidence.trustedJdkRuntimeHost()) {
                    throw new IllegalStateException("JDK proxy route carried unrelated source or hidden-class evidence");
                }
                jdkDynamicProxyAdmissions.incrementAndGet();
            }
            if (evidence.verifiedJdkRuntimeRoute().isLambdaFormCodegen()) {
                if (definingLoader != null || lookupClass == null
                        || !lookupClass.getName().equals("java.lang.invoke.LambdaForm")
                        || !internalName.startsWith("java/lang/invoke/LambdaForm$")
                        || evidence.definitionFlags() != 0xa || !evidence.trustedJdkRuntimeHost()) {
                    return false;
                }
                switch (evidence.verifiedJdkRuntimeRoute()) {
                    case LAMBDA_FORM_DIRECT_HANDLE -> jdkLambdaFormDirectHandleAdmissions.incrementAndGet();
                    case LAMBDA_FORM_CALLSITE -> jdkLambdaFormCallSiteAdmissions.incrementAndGet();
                    case LAMBDA_FORM_INDY_BOOTSTRAP -> jdkLambdaFormIndyBootstrapAdmissions.incrementAndGet();
                    case LAMBDA_FORM_STRING_CONCAT -> jdkLambdaFormStringConcatAdmissions.incrementAndGet();
                    case LAMBDA_FORM_METHOD_HANDLE_LINKER -> jdkLambdaFormMethodHandleLinkerAdmissions.incrementAndGet();
                    case LAMBDA_FORM_INDY_TARGET_METHOD ->
                            jdkLambdaFormIndyTargetMethodAdmissions.incrementAndGet();
                    case LAMBDA_FORM_RECORD_OBJECT_METHODS_EQUALS ->
                            jdkLambdaFormRecordObjectMethodsEqualsAdmissions.incrementAndGet();
                    case LAMBDA_FORM_BOOTSTRAP_VARARGS_ADAPTER ->
                            jdkLambdaFormBootstrapVarargsAdapterAdmissions.incrementAndGet();
                    case LAMBDA_FORM_INDY_BOOTSTRAP_ADAPTER ->
                            jdkLambdaFormIndyBootstrapAdapterAdmissions.incrementAndGet();
                    case LAMBDA_FORM_METHOD_HANDLE_CONSTANT_LINK ->
                            jdkLambdaFormMethodHandleConstantLinkAdmissions.incrementAndGet();
                    case LAMBDA_FORM_INDY_CUSTOMIZE ->
                            jdkLambdaFormIndyCustomizeAdmissions.incrementAndGet();
                    case LAMBDA_FORM_METHOD_HANDLE_PROXIES_ADAPTER ->
                            jdkLambdaFormMethodHandleProxiesAdapterAdmissions.incrementAndGet();
                    default -> throw new IllegalStateException("unexpected LambdaForm route counter");
                }
            }
            if ("dev/rsfabric/frontend/observer/GateHiddenFixture".equals(internalName)) {
                hiddenClassDenied.set(true);
                return false;
            }
            if (recursiveAdmissionCallbacks
                    && "dev/rsfabric/frontend/observer/GateRecursiveAuthorityFixture".equals(internalName)) {
                try {
                    nestedLoader.define(
                            "dev.rsfabric.frontend.observer.GateRecursiveAuthorityFixture", recursiveBytes);
                    return false;
                } catch (Throwable failure) {
                    recursiveAdmissionFailure.compareAndSet(null, failure);
                    return false;
                }
            }
            if ("dev/rsfabric/frontend/observer/GateUnsafeFixture".equals(internalName)
                    || "dev/rsfabric/frontend/observer/GateClassLoaderZeroBypassFixture".equals(internalName)) return false;
            if ("dev/rsfabric/frontend/observer/GateBlockedFixture".equals(internalName)) {
                nativeFailNextThreadStateLookupForTest();
                drainClosed = RuntimeClassDefinitionGate.beginDrain()
                        && nativeThreadStateLookupFailureCountForTest() == 1;
                blockEntered.countDown();
                try {
                    if (!releaseBlock.await(10, TimeUnit.SECONDS)) return false;
                    nestedResult.set(nativeDefineDirect(
                            nestedLoader, INTERNAL_PACKAGE + "GateNestedAfterCloseFixture", nestedBytes));
                    return true;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }
}

class GateWarmArrayFixture {}
class GateWarmBufferFixture {}
class GateWarmLookupFixture {}
class GateCallSiteFixture {}
class GateArrayFixture {}
class GateDirectBufferFixture {}
class GateLookupFixture {}
class GateHiddenFixture {}
class GateRecursiveAuthorityFixture {}
class GateUnsafeFixture {}
class GateClassLoaderZeroBypassFixture {}
class GateDirectJniFixture {}
class GateArmRaceFixture {}

class GateClassLoaderZeroBeforeArmFixture {}
class GateArmRaceRejectedFixture {}
class GateArmRaceRetransformFixture { String marker = "original"; }
class GateUnnamedJniFixture {}

class GateStartupJniFixture {}
class GateOversizedFixture {}
class GateTransformedFixture {
    static String marker() { return "original"; }
}
class GateLateTransformerFixture {
    static String marker() { return "original"; }
}
class GateArmLateTransformerFixture {
    static String marker() { return "original"; }
}
class GateNativeTransformedFixture {
    static String marker() { return "original"; }
}
class GateRetransformedFixture {
    static String marker() { return "original"; }
}
class GateDeniedFixture {}
class GateBlockedFixture {}
class GateNestedAfterCloseFixture {}
class GatePostTerminalFixture {}
class GateSourceReceiptFixture {}
class GateSourceDeniedFixture {}
class GateBootstrapOutOfImageFixture {}

final class UnarmedArmRaceDefinitionTask implements Runnable {
    private final RuntimeDefinitionAdmissionGateIntegrationTest.DefiningLoader loader;
    private final byte[] bytes;
    private final AtomicReference<Throwable> failure;

    UnarmedArmRaceDefinitionTask(
            RuntimeDefinitionAdmissionGateIntegrationTest.DefiningLoader loader,
            byte[] bytes,
            AtomicReference<Throwable> failure) {
        this.loader = loader;
        this.bytes = bytes;
        this.failure = failure;
    }

    @Override
    public void run() {
        try {
            loader.define("dev.rsfabric.frontend.observer.GateArmRaceFixture", bytes);
        } catch (Throwable problem) {
            failure.set(problem);
        }
    }
}

final class ArmAdmissionTask implements Runnable {
    private final RuntimeDefinitionSourceAdmissionAuthority authority;
    private final AtomicReference<Boolean> result;

    ArmAdmissionTask(RuntimeDefinitionSourceAdmissionAuthority authority, AtomicReference<Boolean> result) {
        this.authority = authority;
        this.result = result;
    }

    @Override
    public void run() {
        result.set(RuntimeClassDefinitionGate.armWithSourceAdmission(authority));
    }
}
