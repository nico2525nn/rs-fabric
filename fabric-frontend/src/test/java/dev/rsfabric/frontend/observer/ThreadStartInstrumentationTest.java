package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.lang.StackWalker.StackFrame;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.security.cert.Certificate;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;

import dev.rsfabric.test.ModThreadTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class ThreadStartInstrumentationTest {
    private static final String BOOTSTRAP_GATE_CLASS =
            "dev.rsfabric.frontend.observer.RuntimeThreadStartGate";
    private static volatile Class<?> reentrancyGate;
    private static final AtomicReference<Throwable> nestedHiddenRejection = new AtomicReference<>();
    private static final AtomicReference<Throwable> nestedThreadRejection = new AtomicReference<>();

    @TempDir
    Path temporaryDirectory;

    @Test
    void unarmedClassDefinitionUsesTheFrozenThreadIndexInsteadOfAReflectiveStartupIndex() throws Exception {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"), "net/minecraft/server/MinecraftServer", "phase8-test", 32,
                true, (kind, subject) -> {});
        RuntimeClassOriginIndex threadIndex = RuntimeClassOriginIndex.forTesting(16);
        RuntimeClassOriginIndex forgedStartupIndex = RuntimeClassOriginIndex.forTesting(16);
        transformer.installThreadOriginIndexForTesting(threadIndex);

        Field startupOriginIndex = PostMixinClassFileTransformer.class.getDeclaredField("startupOriginIndex");
        startupOriginIndex.setAccessible(true);
        startupOriginIndex.set(transformer, forgedStartupIndex);

        assertSame(threadIndex, transformer.classDefinitionOriginIndexForTesting(),
                "a Mod-injected pre-arm startup index must not replace the frozen pre-Mixin authority");
        assertSame(threadIndex, transformer.mixinProvenanceOriginIndexForTesting(),
                "hidden-class Mixin provenance must use the same frozen pre-arm origin authority");
    }

    @Test
    void postStopMixinProvenanceVetoOnlyDefersToTheExactBootstrapLambdaFormPolicy() throws Exception {
        Class<?> lambdaForm = Class.forName("java.lang.invoke.LambdaForm");

        assertTrue(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                true, lambdaForm, true, false, false, false, false));
        assertFalse(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                true, getClass(), true, false, false, false, false),
                "a LambdaForm-shaped request from an application lookup is not a bootstrap JDK path");
        assertFalse(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                true, lambdaForm, false, false, true, false, false),
                "the startup-only BindCaller exception closes after SERVER_STOPPED");
        assertFalse(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                true, lambdaForm, false, false, false, true, false),
                "the startup-only JFR exception closes after SERVER_STOPPED");
        assertFalse(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                true, getClass(), false, false, false, false, true),
                "the startup-only MixinExtras exception closes after SERVER_STOPPED");
        assertTrue(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                false, getClass(), false, false, true, false, false),
                "the exact BindCaller exception remains available while the runtime is active");
        assertFalse(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                false, getClass(), false, true, false, false, false),
                "LambdaMetafactory output must retain Mixin provenance checks and pass exact host-origin policy");
        assertFalse(PostMixinObserverAgent.isVerifiedJdkGeneratedClassCandidate(
                true, getClass(), false, false, false, false, false));
    }

    @Test
    void provisionalFabricLoaderAdmissionTracksOnlyTheFirstVerifiedForkJoinPool() throws Exception {
        RuntimeClassOriginIndex provisional = incompleteFabricLoaderIndex();
        PostMixinClassFileTransformer transformer = provisionalThreadTransformer();
        ForkJoinPool loaderPool = new ForkJoinPool(1);
        ForkJoinPool unrelatedPool = new ForkJoinPool(1);
        try {
            assertTrue(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(loaderPool),
                    null,
                    new Class<?>[] {net.fabricmc.loader.impl.Phase8FabricLoaderWorkerFixture.class},
                    new StackFrame[] {stackFrame(ForkJoinPool.class, "createWorker")}));

            assertTrue(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(loaderPool),
                    null,
                    new Class<?>[] {ForkJoinPool.class},
                    new StackFrame[] {
                        stackFrame(ForkJoinPool.class, "createWorker"),
                        stackFrame(ForkJoinPool.class, "signalWork")
                    }),
                    "additional workers are admitted only through the first verified pool's JDK lifecycle");

            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(unrelatedPool),
                    null,
                    new Class<?>[] {ForkJoinPool.class},
                    new StackFrame[] {
                        stackFrame(ForkJoinPool.class, "createWorker"),
                        stackFrame(ForkJoinPool.class, "signalWork")
                    }),
                    "an unrelated pool cannot become provisional after the Loader pool is frozen");
            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(loaderPool),
                    null,
                    new Class<?>[] {ForkJoinPool.class},
                    new StackFrame[] {stackFrame(ForkJoinPool.class, "createWorker")}),
                    "a worker without the JDK worker lifecycle frame is rejected");

            assertTrue(transformer.publishCompleteModThreadOrigins(RuntimeClassOriginIndex.forTesting(8)));
            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(loaderPool),
                    null,
                    new Class<?>[] {ForkJoinPool.class},
                    new StackFrame[] {
                        stackFrame(ForkJoinPool.class, "createWorker"),
                        stackFrame(ForkJoinPool.class, "signalWork")
                    }),
                    "publishing the complete native inventory clears the provisional pool permit");
        } finally {
            loaderPool.shutdownNow();
            unrelatedPool.shutdownNow();
        }
    }

    @Test
    void provisionalFabricLoaderAdmissionRejectsWrongThreadsModCallersTargetsAndMixinFrames() throws Exception {
        RuntimeClassOriginIndex provisional = incompleteFabricLoaderIndex();
        PostMixinClassFileTransformer transformer = provisionalThreadTransformer();
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            StackFrame createWorker = stackFrame(ForkJoinPool.class, "createWorker");
            Class<?>[] loaderCaller = {net.fabricmc.loader.impl.Phase8FabricLoaderWorkerFixture.class};
            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    new Thread("wrong-provisional-thread"),
                    null,
                    loaderCaller,
                    new StackFrame[] {createWorker}),
                    "Fabric Loader code alone cannot admit a plain Thread start during discovery");
            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(pool),
                    null,
                    new Class<?>[] {ModThreadTarget.class},
                    new StackFrame[] {createWorker}),
                    "a Mod caller cannot borrow a verified Fabric Loader caller frame");
            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(pool),
                    new ModThreadTarget(),
                    loaderCaller,
                    new StackFrame[] {createWorker}),
                    "a Mod Runnable target cannot be admitted as a Loader worker");

            String loaderClass = net.fabricmc.loader.impl.Phase8FabricLoaderWorkerFixture.class
                    .getName()
                    .replace('.', '/');
            transformer.mixinMethodOriginsForTesting().observe(
                    net.fabricmc.loader.impl.Phase8FabricLoaderWorkerFixture.class.getClassLoader(),
                    loaderClass,
                    mixinMergedFixture(loaderClass));
            assertFalse(transformer.isVerifiedProvisionalFabricLoaderStart(
                    provisional,
                    newWorker(pool),
                    null,
                    loaderCaller,
                    new StackFrame[] {
                        stackFrame(
                                net.fabricmc.loader.impl.Phase8FabricLoaderWorkerFixture.class,
                                "bootstrap"),
                        createWorker
                    }),
                    "a Mixin handler frame cannot gain authority from its enclosing Loader artifact");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void provisionalRemapperFrameRequiresTheExactBootstrapJdkClassIdentity() {
        RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(8);
        PostMixinClassFileTransformer.ProvisionalStackFrame expected =
                new PostMixinClassFileTransformer.ProvisionalStackFrame(
                        "java.nio.file.Files",
                        "walkFileTree",
                        "(Ljava/nio/file/Path;Ljava/util/Set;ILjava/nio/file/FileVisitor;)Ljava/nio/file/Path;");
        StackFrame exactJdkFrame = syntheticStackFrame(
                java.nio.file.Files.class,
                "java.nio.file.Files",
                "walkFileTree",
                expected.descriptor());
        StackFrame lookalikeFrame = syntheticStackFrame(
                Thread.class,
                "java.nio.file.Files",
                "walkFileTree",
                expected.descriptor());

        assertTrue(PostMixinClassFileTransformer.matchesProvisionalStackFrame(
                provisional, exactJdkFrame, expected));
        assertFalse(PostMixinClassFileTransformer.matchesProvisionalStackFrame(
                provisional, lookalikeFrame, expected),
                "a matching StackFrame class-name string cannot substitute for the bootstrap Files class identity");
    }

    @Test
    void platformLambdaHostsRequireExactBootLayerJrtBytes() throws Exception {
        Class<?> manifestDigester = Class.forName(
                "sun.security.util.ManifestDigester", false, ClassLoader.getPlatformClassLoader());
        assertTrue(manifestDigester.getClassLoader() == null
                        || manifestDigester.getClassLoader() == ClassLoader.getPlatformClassLoader(),
                "the fixture must be a JDK bootstrap or platform class");
        assertTrue(PostMixinClassFileTransformer.isTrustedJrtLambdaHost(manifestDigester));
        assertFalse(PostMixinClassFileTransformer.isTrustedJrtLambdaHost(getClass()),
                "an application class cannot gain platform authority from its package or module name");
    }

    @Test
    void provisionalClassOriginSnapshotAllowsOnlyJdkLambdaOutputFromCapturedBridgeBytes() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(65_536);
        provisional.recordClassPathOrigin(getClass().getClassLoader(), origin);
        provisional.recordInfrastructureSource(origin, getClass().getClassLoader());
        PostMixinClassFileTransformer transformer = provisionalThreadTransformer();
        transformer.installInitialThreadOriginIndex(provisional);

        assertFalse(transformer.shouldRejectClassDefinition(
                MethodHandles.lookup(), new byte[] {1}, 2, false, true, false),
                "a direct JDK factory may define output only for a host class whose startup bytes were frozen");
        assertTrue(transformer.shouldRejectClassDefinition(
                MethodHandles.lookup(), new byte[] {1}, 2, false, false, false),
                "a captured host alone cannot authorize arbitrary hidden-class generation");
        assertFalse(provisional.modOriginsCaptured(), "the bootstrap snapshot must not claim Mod discovery is complete");
    }

    @Test
    void invokedynamicMetafactoryVerifierAcceptsOnlyThePinnedJdkAdapterFrames() throws Exception {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        Class<?> classDefiner = Class.forName("java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null);
        Class<?> innerFactory = Class.forName("java.lang.invoke.InnerClassLambdaMetafactory", false, null);
        Class<?> lambdaFactory = Class.forName("java.lang.invoke.LambdaMetafactory", false, null);
        Class<?> directHandleHolder = Class.forName("java.lang.invoke.DirectMethodHandle$Holder", false, null);
        Class<?> invokersHolder = Class.forName("java.lang.invoke.Invokers$Holder", false, null);
        Class<?> bootstrapInvoker = Class.forName("java.lang.invoke.BootstrapMethodInvoker", false, null);
        Class<?> callSite = Class.forName("java.lang.invoke.CallSite", false, null);
        Class<?> methodHandleNatives = Class.forName("java.lang.invoke.MethodHandleNatives", false, null);
        List<StackFrame> frames = List.of(
                stackFrame(classDefiner, "defineClass"),
                stackFrame(classDefiner, "defineClassAsLookup"),
                stackFrame(MethodHandles.Lookup.class, "defineHiddenClass"),
                stackFrame(innerFactory, "generateInnerClass"),
                stackFrame(innerFactory, "spinInnerClass"),
                stackFrame(innerFactory, "buildCallSite"),
                stackFrame(lambdaFactory, "metafactory"),
                stackFrame(directHandleHolder, "invokeStatic"),
                stackFrame(invokersHolder, "invokeExact_MT"),
                stackFrame(bootstrapInvoker, "invoke"),
                stackFrame(callSite, "makeSite"),
                stackFrame(methodHandleNatives, "linkCallSiteImpl"),
                stackFrame(methodHandleNatives, "linkCallSite"),
                stackFrame(lookup.lookupClass(), "provisionalClassOriginSnapshotAllowsOnlyJdkLambdaOutputFromCapturedBridgeBytes"));

        assertTrue(invokeJdkLambdaMetafactoryVerifier(lookup, frames));
        List<StackFrame> injectedModFrame = new java.util.ArrayList<>(frames);
        injectedModFrame.add(9, stackFrame(ThreadStartInstrumentationTest.class, "forgedBootstrapAdapter"));
        assertFalse(invokeJdkLambdaMetafactoryVerifier(lookup, injectedModFrame),
                "a Mod frame inserted between the exact JDK adapter and bootstrap is not an invokedynamic chain");
        List<StackFrame> wrongHolderMethod = new java.util.ArrayList<>(frames);
        wrongHolderMethod.set(8, stackFrame(invokersHolder, "invoke_MT"));
        assertFalse(invokeJdkLambdaMetafactoryVerifier(lookup, wrongHolderMethod),
                "another MethodHandle invoker cannot substitute for the pinned exactInvoker adapter");

        List<StackFrame> directFactoryFrames = new java.util.ArrayList<>(frames.subList(0, 7));
        directFactoryFrames.add(stackFrame(RuntimeClassOriginIndexTest.class, "loadClassloaderServices"));
        assertTrue(invokeJdkLambdaMetafactoryVerifier(lookup, directFactoryFrames),
                "a direct factory call from a known class in the same frozen artifact can use its Lookup");
        directFactoryFrames.set(7, stackFrame(ThreadStartInstrumentationTest.class, "loadClassloaderServices"));
        assertTrue(invokeJdkLambdaMetafactoryVerifier(lookup, directFactoryFrames),
                "a direct factory call from the exact Lookup host remains authenticated");
        directFactoryFrames.set(7, stackFrame(Thread.class, "run"));
        assertFalse(invokeJdkLambdaMetafactoryVerifier(lookup, directFactoryFrames),
                "a bootstrap class cannot invoke LambdaMetafactory with an unrelated application Lookup");

        MethodHandles.Lookup bootstrapLookup = MethodHandles.publicLookup().in(java.util.Comparator.class);
        assertEquals(java.util.Comparator.class, bootstrapLookup.lookupClass());
        assertFalse(invokeDirectLambdaMetafactoryCaller(
                bootstrapLookup, stackFrame(directHandleHolder, "invokeStatic")),
                "a bootstrap MethodHandle adapter cannot masquerade as a direct caller of LambdaMetafactory");

        List<StackFrame> lambdaFormNameSpoof = new java.util.ArrayList<>(frames.subList(0, 7));
        lambdaFormNameSpoof.add(stackFrame(Thread.class, "invokeStatic"));
        lambdaFormNameSpoof.add(stackFrame(ThreadStartInstrumentationTest.class, "invokeExact_MT"));
        lambdaFormNameSpoof.addAll(frames.subList(9, frames.size()));
        assertFalse(invokeJdkLambdaMetafactoryVerifier(lookup, lambdaFormNameSpoof),
                "matching LambdaForm method labels cannot substitute for bootstrap hidden class identity");
    }

    private boolean invokeJdkLambdaMetafactoryVerifier(
            MethodHandles.Lookup lookup, List<StackFrame> frames) throws Exception {
        Class<?> gateClass = new GateClassLoader(getClass().getClassLoader()).loadClass(BOOTSTRAP_GATE_CLASS);
        java.lang.reflect.Method verifier = gateClass.getDeclaredMethod(
                "isDirectJdkLambdaMetafactoryDefinition", MethodHandles.Lookup.class, List.class);
        verifier.setAccessible(true);
        return (boolean) verifier.invoke(null, lookup, frames);
    }

    private boolean invokeDirectLambdaMetafactoryCaller(MethodHandles.Lookup lookup, StackFrame frame)
            throws Exception {
        Class<?> gateClass = new GateClassLoader(getClass().getClassLoader()).loadClass(BOOTSTRAP_GATE_CLASS);
        java.lang.reflect.Method verifier = gateClass.getDeclaredMethod(
                "isDirectLambdaMetafactoryCaller", MethodHandles.Lookup.class, StackFrame.class);
        verifier.setAccessible(true);
        return (boolean) verifier.invoke(null, lookup, frame);
    }

    private RuntimeClassOriginIndex incompleteFabricLoaderIndex() {
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTestingWithIncompleteModInventory(16_384);
        index.installFabricLoaderApiClassForTesting(RuntimeClassOriginIndexTest.class);
        return index;
    }

    private static PostMixinClassFileTransformer provisionalThreadTransformer() {
        return new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> {});
    }

    private static ForkJoinWorkerThread newWorker(ForkJoinPool pool) {
        return ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(pool);
    }

    private static StackFrame stackFrame(Class<?> owner, String methodName) {
        String descriptor = switch (owner.getName() + "." + methodName) {
            case "net.fabricmc.loader.impl.util.log.Log.init" ->
                    "(Lnet/fabricmc/loader/impl/util/log/LogHandler;)V";
            case "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider.setupLogHandler" ->
                    "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V";
            case "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider.initialize" ->
                    "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V";
            case "net.fabricmc.loader.impl.launch.knot.Knot.init" ->
                    "([Ljava/lang/String;)Ljava/lang/ClassLoader;";
            case "net.fabricmc.loader.impl.launch.knot.Knot.launch" ->
                    "([Ljava/lang/String;Lnet/fabricmc/api/EnvType;)V";
            case "net.fabricmc.loader.impl.launch.knot.KnotServer.main" -> "([Ljava/lang/String;)V";
            case "java.lang.invoke.MethodHandles$Lookup$ClassDefiner.defineClass" ->
                    "(ZLjava/lang/Object;)Ljava/lang/Class;";
            case "java.lang.invoke.MethodHandles$Lookup$ClassDefiner.defineClassAsLookup" ->
                    "(Z)Ljava/lang/invoke/MethodHandles$Lookup;";
            case "java.lang.invoke.MethodHandles$Lookup.defineHiddenClass" ->
                    "([BZ[Ljava/lang/invoke/MethodHandles$Lookup$ClassOption;)Ljava/lang/invoke/MethodHandles$Lookup;";
            case "java.lang.invoke.InnerClassLambdaMetafactory.generateInnerClass" -> "()Ljava/lang/Class;";
            case "java.lang.invoke.InnerClassLambdaMetafactory.spinInnerClass" -> "()Ljava/lang/Class;";
            case "java.lang.invoke.InnerClassLambdaMetafactory.buildCallSite" ->
                    "()Ljava/lang/invoke/CallSite;";
            case "java.lang.invoke.LambdaMetafactory.metafactory" ->
                    "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                            + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;"
                            + "Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;";
            case "java.lang.invoke.DirectMethodHandle$Holder.invokeStatic" ->
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
            case "java.lang.invoke.Invokers$Holder.invokeExact_MT" ->
                    "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)"
                            + "Ljava/lang/Object;";
            case "java.lang.invoke.BootstrapMethodInvoker.invoke" ->
                    "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/Object;"
                            + "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/Object;";
            case "java.lang.invoke.CallSite.makeSite" ->
                    "(Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                            + "Ljava/lang/Object;Ljava/lang/Class;)Ljava/lang/invoke/CallSite;";
            case "java.lang.invoke.MethodHandleNatives.linkCallSiteImpl" ->
                    "(Ljava/lang/Class;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;"
                            + "Ljava/lang/invoke/MethodType;Ljava/lang/Object;[Ljava/lang/Object;)"
                            + "Ljava/lang/invoke/MemberName;";
            case "java.lang.invoke.MethodHandleNatives.linkCallSite" ->
                    "(Ljava/lang/Object;ILjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;"
                            + "Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/invoke/MemberName;";
            default -> "()V";
        };
        return (StackFrame) Proxy.newProxyInstance(
                StackFrame.class.getClassLoader(),
                new Class<?>[] {StackFrame.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getDeclaringClass" -> owner;
                    case "getClassName" -> owner.getName();
                    case "getMethodName" -> methodName;
                    case "getDescriptor" -> descriptor;
                    case "getMethodType" -> MethodType.methodType(void.class);
                    case "getByteCodeIndex", "getLineNumber" -> 0;
                    case "getFileName" -> null;
                    case "isNativeMethod" -> false;
                    case "toStackTraceElement" -> new StackTraceElement(owner.getName(), methodName, null, 0);
                    case "toString" -> owner.getName() + "." + methodName;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == arguments[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static StackFrame syntheticStackFrame(
            Class<?> declaringClass, String displayedClassName, String methodName, String descriptor) {
        return (StackFrame) Proxy.newProxyInstance(
                StackFrame.class.getClassLoader(),
                new Class<?>[] {StackFrame.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "getDeclaringClass" -> declaringClass;
                    case "getClassName" -> displayedClassName;
                    case "getMethodName" -> methodName;
                    case "getDescriptor" -> descriptor;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static byte[] mixinMergedFixture(String internalName) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, "bootstrap", "()V", null, null);
        org.objectweb.asm.AnnotationVisitor annotation = method.visitAnnotation(
                "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", false);
        annotation.visit("mixin", "dev.rsfabric.phase8.UntrustedMixinFixture");
        annotation.visitEnd();
        method.visitCode();
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 1);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void observerCallbacksRejectCrossGateReentrancy() throws Throwable {
        reentrancyGate = new GateClassLoader(getClass().getClassLoader()).loadClass(BOOTSTRAP_GATE_CLASS);
        nestedHiddenRejection.set(null);
        nestedThreadRejection.set(null);
        MethodHandle threadObserver = MethodHandles.lookup().findStatic(
                ThreadStartInstrumentationTest.class,
                "defineHiddenClassFromThreadObserver",
                MethodType.methodType(void.class, Thread.class, Runnable.class));
        MethodHandle hiddenObserver = MethodHandles.lookup().findStatic(
                ThreadStartInstrumentationTest.class,
                "startThreadFromHiddenClassObserver",
                MethodType.methodType(
                        void.class,
                        MethodHandles.Lookup.class,
                        byte[].class,
                        String.class,
                        int.class,
                        boolean.class,
                        boolean.class,
                        Class.class,
                        boolean.class,
                        boolean.class,
                        boolean.class));

        MethodHandle classDefinitionAuthorizer = MethodHandles.empty(MethodType.methodType(
                void.class,
                Object.class,
                MethodHandles.Lookup.class,
                byte[].class,
                String.class,
                int.class,
                boolean.class,
                Object.class,
                boolean.class,
                boolean.class,
                boolean.class,
                boolean.class,
                boolean.class));
        MethodHandle classDefinitionCanceler = MethodHandles.empty(MethodType.methodType(void.class, Object.class));
        reentrancyGate.getMethod(
                        "install",
                        MethodHandle.class,
                        MethodHandle.class,
                        MethodHandle.class,
                        MethodHandle.class)
                .invoke(null, threadObserver, hiddenObserver, classDefinitionAuthorizer, classDefinitionCanceler);
        reentrancyGate.getMethod("beforeThreadStart", Thread.class, Runnable.class)
                .invoke(null, Thread.currentThread(), null);
        assertReentrantRejection(nestedHiddenRejection.get(), "reentrant hidden-class definition");

        reentrancyGate.getMethod("beforeHiddenClassDefinition", MethodHandles.Lookup.class, byte[].class)
                .invoke(null, MethodHandles.lookup(), new byte[0]);
        assertReentrantRejection(nestedThreadRejection.get(), "reentrant Thread.start");
        reentrancyGate = null;
    }

    public static void defineHiddenClassFromThreadObserver(Thread thread, Runnable target) {
        invokeNestedGate(
                "beforeHiddenClassDefinition",
                new Class<?>[] {MethodHandles.Lookup.class, byte[].class},
                nestedHiddenRejection,
                MethodHandles.lookup(),
                new byte[0]);
    }

    public static void startThreadFromHiddenClassObserver(
            MethodHandles.Lookup lookup,
            byte[] classBytes,
            String className,
            int classFlags,
            boolean directJdkLambdaForm,
            boolean directJdkLambdaMetafactory,
            Class<?> directLambdaMetafactoryCaller,
            boolean directJdkBindCaller,
            boolean directJdkJfrEventHandler,
            boolean directMixinExtrasLocalRef) {
        invokeNestedGate(
                "beforeThreadStart",
                new Class<?>[] {Thread.class, Runnable.class},
                nestedThreadRejection,
                new Thread("phase8-cross-gate-reentrancy"),
                null);
    }

    private static void invokeNestedGate(
            String methodName, Class<?>[] parameterTypes, AtomicReference<Throwable> outcome, Object... arguments) {
        try {
            reentrancyGate.getMethod(methodName, parameterTypes).invoke(null, arguments);
            outcome.set(new AssertionError("cross-gate reentrancy unexpectedly returned"));
        } catch (InvocationTargetException rejected) {
            outcome.set(rejected.getCause());
        } catch (ReflectiveOperationException failure) {
            outcome.set(failure);
        }
    }

    private static void assertReentrantRejection(Throwable failure, String expectedText) {
        assertTrue(failure instanceof IllegalStateException, "cross-gate call failed for the wrong reason: " + failure);
        assertTrue(failure.getMessage().contains(expectedText), "cross-gate rejection message was unexpected");
    }

    private static final class GateClassLoader extends ClassLoader {
        GateClassLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded == null && name.equals(BOOTSTRAP_GATE_CLASS)) {
                    String resource = name.replace('.', '/') + ".class";
                    try (InputStream input = getParent().getResourceAsStream(resource)) {
                        if (input == null) {
                            throw new ClassNotFoundException("missing bootstrap gate class bytes: " + resource);
                        }
                        byte[] bytes = input.readAllBytes();
                        loaded = defineClass(name, bytes, 0, bytes.length);
                    } catch (IOException failure) {
                        throw new ClassNotFoundException("could not read bootstrap gate class bytes", failure);
                    }
                } else if (loaded == null) {
                    loaded = super.loadClass(name, false);
                }
                if (resolve) {
                    resolveClass(loaded);
                }
                return loaded;
            }
        }
    }

    @Test
    void runtimeDefinitionsDuringTheStartupInventoryWindowAreRejected() throws Exception {
        CountDownLatch captureEntered = new CountDownLatch(1);
        CountDownLatch releaseCapture = new CountDownLatch(1);
        AtomicReference<String> violationKind = new AtomicReference<>();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationKind.set(kind + ":" + subject));
        Thread armer = new Thread(() -> transformer.armRuntimeGuardForTesting(null, (instrumentation, maximumEntries) -> {
                    captureEntered.countDown();
                    await(releaseCapture);
                    return RuntimeClassOriginIndex.forTesting(maximumEntries);
                }), "phase8-guard-armer");
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");

        try {
            armer.start();
            assertTrue(captureEntered.await(5, TimeUnit.SECONDS), "guard inventory did not reach its barrier");
            byte[] transformed = transformer.transform(
                    null,
                    getClass().getClassLoader(),
                    "dev/rsfabric/generated/Phase8ArmRaceTarget",
                    null,
                    null,
                    new byte[] {1});

            assertArrayEquals(new byte[] {0}, transformed);
            assertTrue(violationKind.get().startsWith("unplanned-class-definition:"));
        } finally {
            releaseCapture.countDown();
            armer.join(5_000);
            restoreRuntimeUnsafe(priorUnsafe);
        }
        assertFalse(armer.isAlive(), "guard arming thread did not leave the capture barrier");
    }

    @Test
    void postArmDefinitionMustMatchTheExactClassfileFromItsKnownArtifact() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        ClassLoader startupLoader = getClass().getClassLoader();
        String internalName = "dev/rsfabric/frontend/observer/Phase8AdmissionFixture";
        byte[] archivedBytes;
        try (InputStream input = getClass().getResourceAsStream("Phase8AdmissionFixture.class")) {
            if (input == null) {
                throw new IOException("the exact-admission fixture class bytes are unavailable");
            }
            archivedBytes = input.readAllBytes();
        }
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(origin.toUri().toURL(), (Certificate[]) null), null, startupLoader, null);
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");

        try {
            AtomicReference<String> acceptedViolation = new AtomicReference<>();
            PostMixinClassFileTransformer acceptingTransformer = transformerForArtifact(
                    origin, startupLoader, acceptedViolation);
            acceptingTransformer.armRuntimeGuardForTesting(null);
            assertNull(acceptingTransformer.transform(
                    null, startupLoader, internalName, null, protectionDomain, archivedBytes));
            assertEquals(null, acceptedViolation.get(), "the exact archived bytes remain admissible");

            AtomicReference<String> rejectedViolation = new AtomicReference<>();
            PostMixinClassFileTransformer rejectingTransformer = transformerForArtifact(
                    origin, startupLoader, rejectedViolation);
            rejectingTransformer.armRuntimeGuardForTesting(null);
            byte[] alteredBytes = archivedBytes.clone();
            alteredBytes[alteredBytes.length - 1] ^= 1;

            assertArrayEquals(new byte[] {0}, rejectingTransformer.transform(
                    null, startupLoader, internalName, null, protectionDomain, alteredBytes));
            assertEquals("unplanned-class-definition:dev.rsfabric.frontend.observer.Phase8AdmissionFixture",
                    rejectedViolation.get(),
                    "same name, code source, and ClassLoader cannot authorize changed incoming bytes");
        } finally {
            restoreRuntimeUnsafe(priorUnsafe);
        }
    }

    @Test
    void knownArtifactAndLoaderDefinitionsDuringArmingUseTheProvisionalProfile() throws Exception {
        CountDownLatch captureEntered = new CountDownLatch(1);
        CountDownLatch releaseCapture = new CountDownLatch(1);
        Path origin = Files.createDirectories(temporaryDirectory.resolve("startup-artifact"));
        Path entry = origin.resolve("dev/rsfabric/generated/Phase8KnownArmRaceTarget.class");
        Files.createDirectories(entry.getParent());
        Files.write(entry, new byte[] {1});
        ClassLoader startupLoader = getClass().getClassLoader();
        RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTesting(8);
        provisional.recordStartupOrigin(origin);
        provisional.recordModOrigin(origin);
        provisional.recordStartupLoader(startupLoader, origin);
        AtomicReference<String> violationKind = new AtomicReference<>();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationKind.set(kind + ":" + subject));
        transformer.installThreadOriginIndexForTesting(provisional);
        Thread armer = new Thread(() -> transformer.armRuntimeGuardForTesting(null, (instrumentation, maximumEntries) -> {
                    captureEntered.countDown();
                    await(releaseCapture);
                    return RuntimeClassOriginIndex.forTesting(maximumEntries);
                }), "phase8-known-guard-armer");
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");

        try {
            armer.start();
            assertTrue(captureEntered.await(5, TimeUnit.SECONDS), "guard inventory did not reach its barrier");
            URL originUrl = origin.toUri().toURL();
            ProtectionDomain protectionDomain = new ProtectionDomain(
                    new CodeSource(originUrl, (Certificate[]) null), null, startupLoader, null);

            assertNull(transformer.transform(
                    null,
                    startupLoader,
                    "dev/rsfabric/generated/Phase8KnownArmRaceTarget",
                    null,
                    protectionDomain,
                    new byte[] {1}));
            assertEquals(null, violationKind.get(), "a known startup artifact remains allowed during arming");
        } finally {
            releaseCapture.countDown();
            armer.join(5_000);
            restoreRuntimeUnsafe(priorUnsafe);
        }
        assertFalse(armer.isAlive(), "guard arming thread did not leave the capture barrier");
    }

    @Test
    void alteredKnownArtifactBytesAreNotRememberedDuringGuardArming() throws Exception {
        CountDownLatch captureEntered = new CountDownLatch(1);
        CountDownLatch releaseCapture = new CountDownLatch(1);
        Path origin = Files.createDirectories(temporaryDirectory.resolve("phase8-known-artifact"));
        String internalName = "dev/rsfabric/generated/Phase8AlteredKnownArmRaceTarget";
        Path entry = origin.resolve(internalName + ".class");
        Files.createDirectories(entry.getParent());
        Files.write(entry, new byte[] {1});
        ClassLoader startupLoader = getClass().getClassLoader();
        RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTesting(8);
        provisional.recordStartupOrigin(origin);
        provisional.recordStartupLoader(startupLoader, origin);
        AtomicReference<String> violationKind = new AtomicReference<>();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationKind.set(kind + ":" + subject));
        transformer.installThreadOriginIndexForTesting(provisional);
        Thread armer = new Thread(() -> transformer.armRuntimeGuardForTesting(null, (instrumentation, maximumEntries) -> {
                    captureEntered.countDown();
                    await(releaseCapture);
                    return RuntimeClassOriginIndex.forTesting(maximumEntries);
                }), "phase8-known-altered-guard-armer");
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");

        try {
            armer.start();
            assertTrue(captureEntered.await(5, TimeUnit.SECONDS), "guard inventory did not reach its barrier");
            ProtectionDomain protectionDomain = new ProtectionDomain(
                    new CodeSource(origin.toUri().toURL(), (Certificate[]) null), null, startupLoader, null);

            assertArrayEquals(new byte[] {0}, transformer.transform(
                    null, startupLoader, internalName, null, protectionDomain, new byte[] {2}));
            assertEquals(
                    "unplanned-class-definition:dev.rsfabric.generated.Phase8AlteredKnownArmRaceTarget",
                    violationKind.get());
        } finally {
            releaseCapture.countDown();
            armer.join(5_000);
            restoreRuntimeUnsafe(priorUnsafe);
        }
        assertFalse(armer.isAlive(), "guard arming thread did not leave the capture barrier");
    }

    @Test
    void failedPreArmDefinitionAttemptCannotBypassPostArmByteVerification() throws Exception {
        Path origin = Files.createDirectories(temporaryDirectory.resolve("phase8-prearm-attempt"));
        String internalName = "dev/rsfabric/generated/Phase8FailedPreArmDefinition";
        Path entry = origin.resolve(internalName + ".class");
        Files.createDirectories(entry.getParent());
        Files.write(entry, new byte[] {1});
        ClassLoader startupLoader = getClass().getClassLoader();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(origin);
        index.recordStartupLoader(startupLoader, origin);
        AtomicReference<String> violationKind = new AtomicReference<>();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationKind.set(kind + ":" + subject));
        transformer.installThreadOriginIndexForTesting(index);
        URL originUrl = origin.toUri().toURL();
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(originUrl, (Certificate[]) null), null, startupLoader, null);

        assertNull(transformer.transform(
                null, startupLoader, internalName, null, protectionDomain, new byte[] {1}),
                "a transform callback before SERVER_STARTED does not prove successful class definition");
        transformer.armRuntimeGuardForTesting(null);

        assertArrayEquals(new byte[] {0}, transformer.transform(
                null, startupLoader, internalName, null, protectionDomain, new byte[] {2}));
        assertEquals(
                "unplanned-class-definition:dev.rsfabric.generated.Phase8FailedPreArmDefinition",
                violationKind.get(),
                "the retry must be checked against frozen archive bytes after runtime-guard arming");
    }

    @Test
    void retransformationsOfPlatformClassesAreRejectedBeforeNamespaceFiltering() {
        AtomicReference<String> violationKind = new AtomicReference<>();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationKind.set(kind + ":" + subject));
        transformer.armRuntimeGuardForTesting(null);

        byte[] transformed = transformer.transform(
                null,
                ClassLoader.getPlatformClassLoader(),
                "java/lang/String",
                String.class,
                null,
                new byte[] {1});

        assertArrayEquals(new byte[] {0}, transformed);
        assertEquals("class-retransformation:java.lang.String", violationKind.get());
    }

    @Test
    void throwingRuntimeViolationSinkFailsClassTransformationClosed() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> {
                    throw new IllegalStateException("native observer is unavailable");
                });
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");
        try {
            transformer.armRuntimeGuardForTesting(null);
            byte[] transformed = transformer.transform(
                    null,
                    getClass().getClassLoader(),
                    "dev/rsfabric/generated/Phase8ThrowingSinkTarget",
                    null,
                    null,
                    new byte[] {1});

            assertArrayEquals(new byte[] {0}, transformed);
            assertEquals("true", System.getProperty("rsfabric.runtime.unsafe"));
        } finally {
            restoreRuntimeUnsafe(priorUnsafe);
        }
    }

    @Test
    void finalClassDefinerPathGatesHiddenBytesBeforeJdkDefinition() throws Exception {
        byte[] original;
        try (InputStream input = MethodHandles.Lookup.class.getResourceAsStream(
                "MethodHandles$Lookup$ClassDefiner.class")) {
            if (input == null) {
                throw new IOException("the Java runtime did not expose MethodHandles.Lookup.ClassDefiner bytes");
            }
            original = input.readAllBytes();
        }
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true);
        transformer.beginHiddenClassGateInstallation();
        byte[] transformed;
        try {
            transformed = transformer.transform(
                    null,
                    null,
                    "java/lang/invoke/MethodHandles$Lookup$ClassDefiner",
                    Class.forName("java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null),
                    null,
                    original);
        } finally {
            transformer.finishHiddenClassGateInstallation();
        }

        AtomicInteger finalDefinitionGated = new AtomicInteger();
        AtomicInteger finalDefinitionCleanedUp = new AtomicInteger();
        AtomicInteger gateCallIndex = new AtomicInteger(-1);
        AtomicInteger javaLangAccessDefinitionIndex = new AtomicInteger(-1);
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            private String currentMethod;
            private String currentDescriptor;
            private int instructionIndex;

            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                currentMethod = name;
                currentDescriptor = descriptor;
                instructionIndex = 0;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        instructionIndex++;
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/RuntimeThreadStartGate")
                                && methodName.equals("beforeClassDefinition")
                                && methodDescriptor.equals(
                                        "(Ljava/lang/Object;Ljava/lang/invoke/MethodHandles$Lookup;[BLjava/lang/String;IZLjava/lang/Object;)V")
                                && currentMethod.equals("defineClass")
                                && currentDescriptor.equals("(ZLjava/lang/Object;)Ljava/lang/Class;")) {
                            finalDefinitionGated.incrementAndGet();
                            gateCallIndex.set(instructionIndex);
                        } else if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/RuntimeThreadStartGate")
                                && methodName.equals("afterClassDefinition")
                                && methodDescriptor.equals("(Ljava/lang/Object;)V")
                                && currentMethod.equals("defineClass")
                                && currentDescriptor.equals("(ZLjava/lang/Object;)Ljava/lang/Class;")) {
                            finalDefinitionCleanedUp.incrementAndGet();
                        } else if (opcode == Opcodes.INVOKEINTERFACE
                                && owner.equals("jdk/internal/access/JavaLangAccess")
                                && methodName.equals("defineClass")) {
                            javaLangAccessDefinitionIndex.set(instructionIndex);
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        instructionIndex++;
                    }

                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        instructionIndex++;
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDescriptor) {
                        instructionIndex++;
                    }
                };
            }
        }, 0);

        assertEquals(1, finalDefinitionGated.get(), "the final class definition method must be gated exactly once");
        assertTrue(finalDefinitionCleanedUp.get() >= 2,
                "the final definition method must cancel unconsumed tickets on return and exceptional exit");
        assertTrue(gateCallIndex.get() > 0, "the gate must receive the stored Lookup, bytes, and class flags");
        assertTrue(javaLangAccessDefinitionIndex.get() > gateCallIndex.get(),
                "the gate must run before JavaLangAccess defines the class");
    }

    @Test
    void onlyKnownStartupCallsitesUsingTheJdkLambdaMetafactoryCanCreateLateHiddenClasses() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(origin);
        index.recordModOrigin(origin);
        index.recordStartupLoader(getClass().getClassLoader(), origin);
        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());
        transformer.installThreadOriginIndexForTesting(index);
        transformer.armRuntimeGuardForTesting(null);
        MethodHandles.Lookup knownLookup = MethodHandles.lookup();

        assertFalse(transformer.shouldRejectClassDefinition(
                knownLookup,
                new byte[] {1},
                2,
                false,
                false,
                true),
                "the exact JDK BindCaller path is admitted for native template verification");
        assertEquals(0, violationCount.get(), "the native-verified JDK template path is not a violation");

        assertTrue(transformer.shouldRejectClassDefinition(
                knownLookup,
                new byte[] {1},
                2,
                false,
                true,
                false),
                "an unpinned Mod cannot use its own Lookup to request hidden lambda generation");
        assertTrue(transformer.shouldRejectClassDefinition(
                knownLookup,
                new byte[] {1},
                2,
                false,
                false,
                false),
                "a startup host is not enough when the gate did not observe the direct JDK LambdaMetafactory call chain");
        MethodHandles.Lookup platformLookup = MethodHandles.publicLookup();
        assertTrue(platformLookup.lookupClass().getClassLoader() == null
                        || platformLookup.lookupClass().getClassLoader() == ClassLoader.getPlatformClassLoader(),
                "the public lookup host must represent a platform class");
        assertFalse(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                4,
                false,
                false,
                false,
                true),
                "the bootstrap JFR handler exception is admitted only when the gate proves its named-class path");
        assertTrue(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                2,
                false,
                false,
                false,
                true),
                "the named JFR handler exception cannot admit a hidden class");
        assertFalse(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                2,
                false,
                true,
                false),
                "a class whose bytes resolve to the exact boot-layer JRT module can host its JDK lambda output");
        index.captureLoadedClasses(new Class<?>[] {platformLookup.lookupClass()});
        assertFalse(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                2,
                false,
                true,
                false),
                "a bootstrap host recorded by identity in the startup inventory is trusted for its JDK lambda factory");
        assertFalse(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                2,
                true,
                false,
                false),
                "only the bootstrap gate may mark the exact JDK LambdaForm chain");
        assertTrue(transformer.shouldRejectClassDefinition(
                knownLookup,
                new byte[] {1},
                2,
                true,
                false,
                false),
                "the LambdaForm exception is limited to bootstrap lookup hosts");
        assertTrue(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                2,
                false,
                false,
                false),
                "a platform lookup alone must not bypass the LambdaMetafactory caller check");
        assertTrue(transformer.shouldRejectClassDefinition(
                knownLookup,
                new byte[] {1},
                2,
                false,
                false,
                false));
        assertTrue(transformer.shouldRejectClassDefinition(
                platformLookup,
                new byte[] {1},
                4,
                false,
                false,
                false),
                "a direct nonhidden definition through a bootstrap Lookup is not seen by the normal loader guard");
        assertEquals(1, violationCount.get(), "unverified hidden classes must invalidate the runtime once");
    }

    @Test
    void namedPlatformLoaderDefinitionsAreRejectedBeforeTransformerAdmission() throws Exception {
        ClassLoader platformLoader = ClassLoader.getPlatformClassLoader();
        Class<?> platformHost = Class.forName(
                "com.sun.security.auth.module.UnixSystem", false, platformLoader);
        assertTrue(platformHost.getClassLoader() == platformLoader);
        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());
        transformer.armRuntimeGuardForTesting(null);

        assertTrue(transformer.shouldRejectClassDefinition(
                MethodHandles.lookup().in(platformHost),
                new byte[] {1},
                0,
                false,
                false,
                false,
                false));
        assertEquals(1, violationCount.get(), "platform-loader named definitions must invalidate the runtime once");
    }

    @Test
    void terminalGateRejectsNamedDefinitionsEvenForARecordedTrustedLookupHost() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(origin);
        index.recordStartupLoader(getClass().getClassLoader(), origin);
        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());
        transformer.installThreadOriginIndexForTesting(index);
        transformer.armRuntimeGuardForTesting(null);
        transformer.disarmRuntimeGuard();

        assertTrue(RuntimeClassOriginIndex.hasTrustedNonModStartupClass(
                index.postStopArtifactOriginsSnapshot(), getClass()));
        assertTrue(transformer.shouldRejectClassDefinition(
                MethodHandles.lookup(), new byte[] {1}, 0, false, false, false, false));
        assertEquals(0, violationCount.get(), "terminal class rejection must not callback into stopped Rust");
    }

    @Test
    void terminalTransformerRecoversAndRejectsClassDefinitionsWithNoHookName() throws Exception {
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());
        transformer.installThreadOriginIndexForTesting(index);
        transformer.armRuntimeGuardForTesting(null);
        transformer.disarmRuntimeGuard();

        byte[] threadClass;
        try (InputStream input = Thread.class.getResourceAsStream("Thread.class")) {
            assertTrue(input != null);
            threadClass = input.readAllBytes();
        }

        assertArrayEquals(
                new byte[] {0},
                transformer.transform(null, null, null, null, null, threadClass),
                "a terminal callback with no supplied class name must still identify and reject the class");
        assertEquals(0, violationCount.get(), "terminal class rejection must not callback into stopped Rust");
    }

    @Test
    void terminalThreadGateChecksRunnableTargetsWhenTheCallerStackIsPureJdk() throws Exception {
        Path modOrigin = Path.of(ModThreadTarget.class.getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        AtomicInteger violationCount = new AtomicInteger();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(16);
        try (java.net.URLClassLoader modLoader = new java.net.URLClassLoader(
                new URL[] {modOrigin.toUri().toURL()}, null)) {
            Class<?> modTargetClass = Class.forName("dev.rsfabric.test.ModThreadTarget", true, modLoader);
            Runnable modTarget = (Runnable) modTargetClass.getMethod("shutdownHookTarget").invoke(null);
            assertTrue(modTarget.getClass().isHidden());
            assertTrue(RuntimeClassOriginIndex.hasOnlyBootstrapOrPlatformCallers(
                    new Class<?>[] {Thread.class, Object.class}));

            index.recordClassPathOrigin(modLoader, modOrigin);
            index.recordModOrigin(modOrigin);
            PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                    List.of("net/minecraft/"),
                    "net/minecraft/server/MinecraftServer",
                    "phase8-test",
                    32,
                    true,
                    (kind, subject) -> violationCount.incrementAndGet());
            transformer.installThreadOriginIndexForTesting(index);
            assertTrue(transformer.shouldRejectThreadStart(
                    new Thread(modTarget, "phase8-pure-jdk-mod-hook"),
                    modTarget,
                    new Class<?>[] {Thread.class, Object.class}),
                    "a pure JDK caller stack must not hide the Mod Thread/Runnable origin while active");
            assertEquals(1, violationCount.get(), "active Mod target admission must invalidate exactly once");

            PostMixinClassFileTransformer terminalTransformer = new PostMixinClassFileTransformer(
                    List.of("net/minecraft/"),
                    "net/minecraft/server/MinecraftServer",
                    "phase8-test",
                    32,
                    true,
                    (kind, subject) -> {
                        throw new AssertionError("terminal target inspection must not callback into Rust");
                    });
            terminalTransformer.installThreadOriginIndexForTesting(index);
            terminalTransformer.disarmRuntimeGuard();
            assertTrue(terminalTransformer.shouldRejectThreadStart(
                    new Thread(modTarget, "phase8-pure-jdk-mod-hook-after-stop"),
                    modTarget,
                    new Class<?>[] {Thread.class, Object.class}),
                    "the JDK shutdown-hook caller stack must not hide a Mod Runnable target");
            assertFalse(terminalTransformer.shouldRejectThreadStart(
                    new Thread("phase8-pure-jdk-empty-hook-after-stop"),
                    null,
                    new Class<?>[] {Thread.class, Object.class}),
                    "an empty JDK cleanup Thread target remains trusted after stop");
        }
    }

    @Test
    void serverStopDrainsInFlightTransformsAndDisablesLaterRuntimeAdmission() throws Exception {
        CountDownLatch violationEntered = new CountDownLatch(1);
        CountDownLatch releaseViolation = new CountDownLatch(1);
        CountDownLatch disarmStarted = new CountDownLatch(1);
        CountDownLatch disarmFinished = new CountDownLatch(1);
        CountDownLatch transformFinished = new CountDownLatch(1);
        AtomicInteger violationCount = new AtomicInteger();
        Path trustedOrigin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        RuntimeClassOriginIndex trustedIndex = RuntimeClassOriginIndex.forTesting(32);
        trustedIndex.recordStartupOrigin(trustedOrigin);
        trustedIndex.recordStartupLoader(getClass().getClassLoader(), trustedOrigin);
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> {
                    violationCount.incrementAndGet();
                    violationEntered.countDown();
                    await(releaseViolation);
                });
        transformer.installThreadOriginIndexForTesting(trustedIndex);
        transformer.armRuntimeGuardForTesting(null);
        AtomicReference<byte[]> firstTransform = new AtomicReference<>();
        Thread transformerThread = new Thread(() -> {
            firstTransform.set(transformer.transform(
                    null,
                    getClass().getClassLoader(),
                    "net/minecraft/Phase8StopRaceTarget",
                    RuntimeClassOriginIndex.class,
                    null,
                    new byte[] {1}));
            transformFinished.countDown();
        }, "phase8-in-flight-transform");
        Thread disarmer = new Thread(() -> {
            disarmStarted.countDown();
            transformer.disarmRuntimeGuard();
            disarmFinished.countDown();
        }, "phase8-guard-disarmer");
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");

        try {
            transformerThread.start();
            assertTrue(violationEntered.await(5, TimeUnit.SECONDS), "transform did not enter the violation barrier");
            disarmer.start();
            assertTrue(disarmStarted.await(5, TimeUnit.SECONDS));
            assertFalse(disarmFinished.await(100, TimeUnit.MILLISECONDS), "disarm passed an in-flight transform");
            assertFalse(transformer.runtimeGuardTerminal(),
                    "terminal publication waits until every in-flight transform callback has drained");
            releaseViolation.countDown();
            assertTrue(transformFinished.await(5, TimeUnit.SECONDS), "in-flight transform did not finish");
            assertTrue(disarmFinished.await(5, TimeUnit.SECONDS), "disarm did not drain the in-flight transform");
            assertTrue(transformer.runtimeGuardTerminal());

            assertArrayEquals(new byte[] {0}, firstTransform.get());
            assertNull(transformer.transform(
                    null,
                    getClass().getClassLoader(),
                    "net/minecraft/Phase8AfterStopTarget",
                    RuntimeClassOriginIndex.class,
                    null,
                    new byte[] {1}));
            assertTrue(transformer.shouldRejectClassDefinition(
                    MethodHandles.lookup(), new byte[] {1}, 2, false, false, false));
            assertFalse(transformer.shouldRejectClassDefinition(
                    MethodHandles.lookup(), new byte[] {1}, 2, false, true, false),
                    "post-stop trusted JDK lambdas from an inventoried non-Mod host remain available");
            assertTrue(transformer.shouldRejectClassDefinition(
                    MethodHandles.lookup(), new byte[] {1}, 0, false, false, false),
                    "post-stop named ClassDefiner calls cannot execute after Rust releases ownership");
            assertTrue(transformer.shouldRejectClassDefinition(
                    MethodHandles.publicLookup(), new byte[] {1}, 4, false, false, false, true),
                    "the JFR event-handler exception is closed after SERVER_STOPPED");
            assertFalse(transformer.signalObserverFailure("after terminal publication"));
            assertEquals(1, violationCount.get(), "no runtime callback may be emitted after SERVER_STOPPED");
        } finally {
            releaseViolation.countDown();
            transformerThread.join(5_000);
            disarmer.join(5_000);
            restoreRuntimeUnsafe(priorUnsafe);
        }
        assertFalse(transformerThread.isAlive());
        assertFalse(disarmer.isAlive());
    }

    @Test
    void missingPostStopOriginInventoryFailsClosedWithoutReenteringRust() {
        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                java.util.List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());

        assertTrue(transformer.threadStartAdmissionEnabled());
        transformer.disarmRuntimeGuard();

        assertFalse(transformer.threadStartAdmissionEnabled());
        assertTrue(transformer.shouldRejectThreadStart(
                new Thread(), new Class<?>[] {RuntimeClassOriginIndex.class}));
        assertEquals(0, violationCount.get(), "terminal thread rejection must not callback into stopped Rust");
    }

    @Test
    void postStopModThreadStartsAreRejectedButKnownNonModThreadsDoNotInvalidateRust() throws Exception {
        Path modOrigin = Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        Path trustedOrigin = Path.of(RuntimeClassOriginIndex.class
                .getProtectionDomain().getCodeSource().getLocation().toURI());
        ClassLoader trustedLoader = RuntimeClassOriginIndex.class.getClassLoader();
        RuntimeClassOriginIndex index = RuntimeClassOriginIndex.forTesting(8);
        index.recordStartupOrigin(trustedOrigin);
        index.recordStartupLoader(trustedLoader, trustedOrigin);
        index.recordModOrigin(modOrigin);
        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());
        transformer.installThreadOriginIndexForTesting(index);
        transformer.armRuntimeGuardForTesting(null);
        transformer.disarmRuntimeGuard();

        assertTrue(transformer.shouldRejectThreadStart(
                new Thread(), new Class<?>[] {ThreadStartInstrumentationTest.class}));
        assertFalse(transformer.shouldRejectThreadStart(
                new Thread(), new Class<?>[] {RuntimeClassOriginIndex.class}));
        assertEquals(0, violationCount.get(), "post-stop thread handling must not invalidate the stopped runtime");
    }

    @Test
    void armedThreadGateUsesTheFrozenServerStartupInventory() throws Exception {
        Path origin = Path.of(getClass().getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        RuntimeClassOriginIndex provisional = RuntimeClassOriginIndex.forTesting(8);
        provisional.recordStartupOrigin(origin);
        provisional.recordModOrigin(origin);
        provisional.recordStartupLoader(getClass().getClassLoader(), origin);
        AtomicReference<String> violation = new AtomicReference<>();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violation.set(kind + ":" + subject));
        transformer.installThreadOriginIndexForTesting(provisional);
        String priorUnsafe = System.getProperty("rsfabric.runtime.unsafe");

        try {
            transformer.armRuntimeGuardForTesting(null);

            assertTrue(transformer.shouldRejectThreadStart(
                    new Thread(), new Class<?>[] {getClass()}));
            assertTrue(violation.get().startsWith("unknown-thread:"));
        } finally {
            restoreRuntimeUnsafe(priorUnsafe);
        }
    }

    @Test
    void fabricKnotFreezesModOriginsAfterLoaderFreezeBeforePreLaunchEntrypoints() {
        ClassWriter originalWriter = new ClassWriter(0);
        originalWriter.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC,
                "net/fabricmc/loader/impl/launch/knot/Knot",
                null,
                "java/lang/Object",
                null);
        MethodVisitor method = originalWriter.visitMethod(
                Opcodes.ACC_PUBLIC,
                "init",
                "([Ljava/lang/String;)Ljava/lang/ClassLoader;",
                null,
                null);
        method.visitCode();
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                "net/fabricmc/loader/impl/FabricLoaderImpl",
                "INSTANCE",
                "Lnet/fabricmc/loader/impl/FabricLoaderImpl;");
        method.visitLdcInsn("preLaunch");
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "net/fabricmc/loader/impl/FabricLoaderImpl",
                "invokeEntrypoints",
                "(Ljava/lang/String;Ljava/lang/Class;Ljava/util/function/Consumer;)V",
                false);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        originalWriter.visitEnd();

        byte[] transformed = PostMixinClassFileTransformer.instrumentFabricPreLaunchInventoryCapture(
                originalWriter.toByteArray());
        AtomicInteger hookCalls = new AtomicInteger();
        AtomicInteger preLaunchEntrypointCalls = new AtomicInteger();
        int[] preLaunchLiteralInstruction = {-1};
        int[] hookInstruction = {-1};
        int[] preLaunchCallInstruction = {-1};
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("init")
                        || !descriptor.equals("([Ljava/lang/String;)Ljava/lang/ClassLoader;")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    int instructionIndex;

                    @Override
                    public void visitInsn(int opcode) {
                        instructionIndex++;
                    }

                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        instructionIndex++;
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if ("preLaunch".equals(value)) {
                            preLaunchLiteralInstruction[0] = instructionIndex;
                        }
                        instructionIndex++;
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor,
                            boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("prepareRuntimeModInventoryBeforeModPreLaunch")
                                && methodDescriptor.equals("()V")) {
                            hookCalls.incrementAndGet();
                            hookInstruction[0] = instructionIndex;
                        }
                        if (owner.equals("net/fabricmc/loader/impl/FabricLoaderImpl")
                                && methodName.equals("invokeEntrypoints")
                                && methodDescriptor.equals(
                                        "(Ljava/lang/String;Ljava/lang/Class;Ljava/util/function/Consumer;)V")) {
                            preLaunchEntrypointCalls.incrementAndGet();
                            preLaunchCallInstruction[0] = instructionIndex;
                        }
                        instructionIndex++;
                    }
                };
            }
        }, 0);

        assertEquals(1, hookCalls.get(), "Knot.init must contain one preLaunch inventory hook");
        assertEquals(1, preLaunchEntrypointCalls.get(), "the fixture must contain one preLaunch dispatch");
        assertTrue(preLaunchLiteralInstruction[0] < hookInstruction[0]);
        assertTrue(hookInstruction[0] < preLaunchCallInstruction[0]);
        ClassWriter changedClassWriter = new ClassWriter(0);
        changedClassWriter.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC,
                "net/fabricmc/loader/impl/launch/knot/Knot",
                null,
                "java/lang/Object",
                null);
        changedClassWriter.visitEnd();
        assertThrows(
                IllegalStateException.class,
                () -> PostMixinClassFileTransformer.instrumentFabricPreLaunchInventoryCapture(
                        changedClassWriter.toByteArray()),
                "a missing Fabric preLaunch lifecycle boundary must fail closed");
    }

    @Test
    void fabricLogHandlerSeedsOnlyTheExactEarlyLog4jLambdaHosts() {
        ClassWriter originalWriter = new ClassWriter(0);
        originalWriter.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC,
                "net/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider",
                null,
                "java/lang/Object",
                null);
        MethodVisitor method = originalWriter.visitMethod(
                Opcodes.ACC_PUBLIC,
                "setupLogHandler",
                "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V",
                null,
                null);
        method.visitCode();
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "net/fabricmc/loader/impl/util/log/Log",
                "init",
                "(Lnet/fabricmc/loader/impl/util/log/LogHandler;)V",
                false);
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
        originalWriter.visitEnd();

        byte[] transformed = PostMixinClassFileTransformer.instrumentFabricEarlyLambdaPairCapture(
                originalWriter.toByteArray());
        AtomicInteger hookCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        AtomicInteger loggerInitializationCalls = new AtomicInteger();
        int[] hookInstruction = {-1};
        int[] closeInstruction = {-1};
        int[] loggerInitializationInstruction = {-1};
        int[] prepareArgumentOpcode = {-1};
        int[] prepareArgumentLocal = {-1};
        int[] returnInstruction = {-1};
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("setupLogHandler")
                        || !descriptor.equals("(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    int instructionIndex;
                    int lastVariableOpcode = -1;
                    int lastVariableIndex = -1;

                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        lastVariableOpcode = opcode;
                        lastVariableIndex = variable;
                        instructionIndex++;
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor,
                            boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("prepareRuntimeLog4jLambdaSeed")
                                && methodDescriptor.equals("(Ljava/lang/Object;)V")) {
                            hookCalls.incrementAndGet();
                            hookInstruction[0] = instructionIndex;
                            prepareArgumentOpcode[0] = lastVariableOpcode;
                            prepareArgumentLocal[0] = lastVariableIndex;
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("net/fabricmc/loader/impl/util/log/Log")
                                && methodName.equals("init")
                                && methodDescriptor.equals("(Lnet/fabricmc/loader/impl/util/log/LogHandler;)V")) {
                            loggerInitializationCalls.incrementAndGet();
                            loggerInitializationInstruction[0] = instructionIndex;
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("closeRuntimeLog4jLambdaSeed")
                                && methodDescriptor.equals("()V")) {
                            closeCalls.incrementAndGet();
                            closeInstruction[0] = instructionIndex;
                        }
                        instructionIndex++;
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            returnInstruction[0] = instructionIndex;
                        }
                        instructionIndex++;
                    }
                };
            }
        }, 0);

        assertEquals(1, hookCalls.get(), "the logger setup boundary must contain exactly one pair hook");
        assertEquals(1, closeCalls.get(), "logger setup must close the cross-artifact seed before returning");
        assertEquals(1, loggerInitializationCalls.get(), "the fixture has one Log.init completion boundary");
        assertEquals(Opcodes.ALOAD, prepareArgumentOpcode[0], "the entry hook receives only its live launcher arg");
        assertEquals(1, prepareArgumentLocal[0], "the entry hook must not rely on the mutable provider local");
        assertTrue(hookInstruction[0] < loggerInitializationInstruction[0]);
        assertTrue(loggerInitializationInstruction[0] < closeInstruction[0]);
        assertTrue(closeInstruction[0] < returnInstruction[0]);

        ClassWriter changedSignature = new ClassWriter(0);
        changedSignature.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC,
                "net/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider",
                null,
                "java/lang/Object",
                null);
        changedSignature.visitMethod(
                Opcodes.ACC_PUBLIC,
                "setupLogHandler",
                "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V",
                null,
                null).visitEnd();
        changedSignature.visitEnd();
        assertThrows(
                IllegalStateException.class,
                () -> PostMixinClassFileTransformer.instrumentFabricEarlyLambdaPairCapture(
                        changedSignature.toByteArray()),
                "a changed logger setup signature must fail closed");

        ClassWriter duplicateMethod = new ClassWriter(0);
        duplicateMethod.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC,
                "net/fabricmc/loader/impl/game/minecraft/MinecraftGameProvider",
                null,
                "java/lang/Object",
                null);
        for (int index = 0; index < 2; ++index) {
            duplicateMethod.visitMethod(
                    Opcodes.ACC_PUBLIC,
                    "setupLogHandler",
                    "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V",
                    null,
                    null).visitEnd();
        }
        duplicateMethod.visitEnd();
        assertThrows(
                IllegalStateException.class,
                () -> PostMixinClassFileTransformer.instrumentFabricEarlyLambdaPairCapture(
                        duplicateMethod.toByteArray()),
                "duplicate logger setup methods must fail closed");
    }

    @Test
    void fabricEarlyLog4jStackChecksUseBinaryNamesAndExactDescriptors() throws Exception {
        Class<?> providerClass = Class.forName(
                "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", false,
                getClass().getClassLoader());
        StackFrame setupFrame = stackFrame(providerClass, "setupLogHandler");
        StackFrame initializeFrame = stackFrame(providerClass, "initialize");

        assertTrue(PostMixinClassFileTransformer.isExactFabricEarlyLambdaInventoryCallsite(setupFrame));
        assertTrue(PostMixinClassFileTransformer.isExactFabricGameProviderInitializeCallsite(initializeFrame));
        assertFalse(PostMixinClassFileTransformer.isExactFabricEarlyLambdaInventoryCallsite(
                syntheticStackFrame(
                        providerClass,
                        providerClass.getName(),
                        "setupLogHandler",
                        "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V")));
        assertFalse(PostMixinClassFileTransformer.isExactFabricGameProviderInitializeCallsite(
                syntheticStackFrame(
                        providerClass,
                        providerClass.getName(),
                        "initialize",
                        "(Ljava/lang/Object;)V")));
    }

    @Test
    void provisionalLog4jPermitRequiresTheContiguousFabricServerLaunchChain() throws Exception {
        ClassLoader loader = getClass().getClassLoader();
        Class<?> logClass = Class.forName("net.fabricmc.loader.impl.util.log.Log", false, loader);
        Class<?> providerClass = Class.forName(
                "net.fabricmc.loader.impl.game.minecraft.MinecraftGameProvider", false, loader);
        Class<?> knotClass = Class.forName("net.fabricmc.loader.impl.launch.knot.Knot", false, loader);
        Class<?> knotServerClass = Class.forName("net.fabricmc.loader.impl.launch.knot.KnotServer", false, loader);
        StackFrame[] authenticLaunch = {
            stackFrame(logClass, "init"),
            stackFrame(providerClass, "setupLogHandler"),
            stackFrame(providerClass, "initialize"),
            stackFrame(knotClass, "init"),
            stackFrame(knotClass, "launch"),
            stackFrame(knotServerClass, "main")
        };

        assertTrue(PostMixinClassFileTransformer.isExactFabricLoggerStartupFrameChain(
                authenticLaunch, 0, 1));

        StackFrame[] insertedModCaller = {
            authenticLaunch[0],
            authenticLaunch[1],
            stackFrame(ModThreadTarget.class, "run"),
            authenticLaunch[2],
            authenticLaunch[3],
            authenticLaunch[4],
            authenticLaunch[5]
        };
        assertFalse(PostMixinClassFileTransformer.isExactFabricLoggerStartupFrameChain(
                insertedModCaller, 0, 1),
                "a Mod frame between logger setup and Fabric initialize cannot borrow the pinned stack");

        StackFrame forgedProviderName = syntheticStackFrame(
                ModThreadTarget.class,
                providerClass.getName(),
                "setupLogHandler",
                "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;Z)V");
        StackFrame[] forgedOwner = authenticLaunch.clone();
        forgedOwner[1] = forgedProviderName;
        assertFalse(PostMixinClassFileTransformer.isExactFabricLoggerStartupFrameChain(
                forgedOwner, 0, 1),
                "a displayed Fabric class name cannot substitute for the actual defining Class identity");
    }

    @Test
    void threadStartGateChangesOnlyTheMethodBody() throws IOException {
        byte[] original;
        try (InputStream input = Thread.class.getResourceAsStream("Thread.class")) {
            if (input == null) {
                throw new IOException("the Java runtime did not expose Thread.class bytes");
            }
            original = input.readAllBytes();
        }

        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                java.util.List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true);
        transformer.beginThreadStartGateInstallation();
        byte[] transformed = transformer.transform(
                null, null, "java/lang/Thread", Thread.class, null, original);
        transformer.finishThreadStartGateInstallation();

        AtomicBoolean gateCallFound = new AtomicBoolean();
        AtomicBoolean targetFieldReadFound = new AtomicBoolean();
        int[] methodCount = {0};
        int[] fieldCount = {0};
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                assertEquals("java/lang/Thread", name);
            }

            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                    int access, String name, String descriptor, String signature, Object value) {
                fieldCount[0]++;
                return null;
            }

            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                methodCount[0]++;
                if (!name.equals("start") || !descriptor.equals("()V")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/RuntimeThreadStartGate")
                                && methodName.equals("beforeThreadStart")
                                && methodDescriptor.equals("(Ljava/lang/Thread;Ljava/lang/Runnable;)V")) {
                            gateCallFound.set(true);
                        }
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        if (opcode == Opcodes.GETFIELD
                                && owner.equals("java/lang/Thread")
                                && name.equals("target")
                                && descriptor.equals("Ljava/lang/Runnable;")) {
                            targetFieldReadFound.set(true);
                        }
                    }
                };
            }
        }, 0);
        int[] originalMethodCount = {0};
        int[] originalFieldCount = {0};
        new ClassReader(original).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.FieldVisitor visitField(
                    int access, String name, String descriptor, String signature, Object value) {
                originalFieldCount[0]++;
                return null;
            }

            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                originalMethodCount[0]++;
                return null;
            }
        }, 0);

        assertTrue(gateCallFound.get(), "Thread.start() must call the admission gate before start0()");
        assertTrue(targetFieldReadFound.get(), "Thread.start() must pass its Runnable for shutdown-origin checks");
        assertEquals(originalMethodCount[0], methodCount[0], "thread instrumentation must not change class shape");
        assertEquals(originalFieldCount[0], fieldCount[0], "thread instrumentation must not add instance state");
    }

    @Test
    void threadRunUsesTheRunnableSnapshotCheckedByTheNativeGate() throws Exception {
        byte[] original;
        try (InputStream input = Thread.class.getResourceAsStream("Thread.class")) {
            if (input == null) {
                throw new IOException("the Java runtime did not expose Thread.class bytes");
            }
            original = input.readAllBytes();
        }
        var instrument = PostMixinClassFileTransformer.class.getDeclaredMethod("instrumentThreadRun", byte[].class);
        instrument.setAccessible(true);
        byte[] transformed = (byte[]) instrument.invoke(null, (Object) original);

        AtomicInteger matchingMethods = new AtomicInteger();
        AtomicInteger targetFieldReads = new AtomicInteger();
        AtomicInteger nativeGateCalls = new AtomicInteger();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("run") || !descriptor.equals("()V")) {
                    return null;
                }
                matchingMethods.incrementAndGet();
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDescriptor) {
                        if (opcode == Opcodes.GETFIELD
                                && owner.equals("java/lang/Thread")
                                && fieldName.equals("target")
                                && fieldDescriptor.equals("Ljava/lang/Runnable;")) {
                            targetFieldReads.incrementAndGet();
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals(BOOTSTRAP_GATE_CLASS.replace('.', '/'))
                                && methodName.equals("beforeThreadRun")
                                && methodDescriptor.equals("(Ljava/lang/Thread;Ljava/lang/Runnable;)V")) {
                            nativeGateCalls.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);

        assertEquals(1, matchingMethods.get());
        assertEquals(1, targetFieldReads.get(),
                "Thread.run must capture target once and use the local snapshot after native validation");
        assertEquals(1, nativeGateCalls.get());
    }

    @Test
    void installedThreadAndClassDefinerGatesCannotBeRemovedAfterServerStop() throws Exception {
        byte[] threadBytes;
        try (InputStream input = Thread.class.getResourceAsStream("Thread.class")) {
            if (input == null) {
                throw new IOException("the Java runtime did not expose Thread.class bytes");
            }
            threadBytes = input.readAllBytes();
        }
        byte[] classDefinerBytes;
        try (InputStream input = MethodHandles.Lookup.class.getResourceAsStream(
                "MethodHandles$Lookup$ClassDefiner.class")) {
            if (input == null) {
                throw new IOException("the Java runtime did not expose MethodHandles.Lookup.ClassDefiner bytes");
            }
            classDefinerBytes = input.readAllBytes();
        }

        AtomicInteger violationCount = new AtomicInteger();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violationCount.incrementAndGet());
        transformer.beginThreadStartGateInstallation();
        try {
            assertTrue(transformer.transform(
                    null, null, "java/lang/Thread", Thread.class, null, threadBytes).length > 1);
        } finally {
            transformer.finishThreadStartGateInstallation();
        }
        transformer.beginHiddenClassGateInstallation();
        try {
            assertTrue(transformer.transform(
                    null,
                    null,
                    "java/lang/invoke/MethodHandles$Lookup$ClassDefiner",
                    Class.forName("java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null),
                    null,
                    classDefinerBytes).length > 1);
        } finally {
            transformer.finishHiddenClassGateInstallation();
        }
        assertTrue(transformer.threadStartGateInstalled());
        assertTrue(transformer.hiddenClassGateInstalled());

        transformer.disarmRuntimeGuard();
        assertArrayEquals(new byte[] {0}, transformer.transform(
                null, null, "java/lang/Thread", Thread.class, null, threadBytes));
        assertTrue(transformer.terminalThreadRetransformationObserved(),
                "post-stop Thread retransform attempts must hit the persistent invalid-byte gate");
        assertArrayEquals(new byte[] {0}, transformer.transform(
                null,
                null,
                "java/lang/invoke/MethodHandles$Lookup$ClassDefiner",
                Class.forName("java.lang.invoke.MethodHandles$Lookup$ClassDefiner", false, null),
                null,
                classDefinerBytes));
        assertEquals(0, violationCount.get(), "post-stop gate protection must not call into stopped Rust");
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("test barrier timed out");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("test barrier was interrupted", error);
        }
    }

    private static PostMixinClassFileTransformer transformerForArtifact(
            Path origin, ClassLoader loader, AtomicReference<String> violation) {
        RuntimeClassOriginIndex frozenIndex = RuntimeClassOriginIndex.forTesting(8);
        frozenIndex.recordClassPathOrigin(loader, origin);
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("net/minecraft/"),
                "net/minecraft/server/MinecraftServer",
                "phase8-test",
                32,
                true,
                (kind, subject) -> violation.set(kind + ":" + subject));
        transformer.installThreadOriginIndexForTesting(frozenIndex);
        return transformer;
    }

    private static void restoreRuntimeUnsafe(String priorValue) {
        if (priorValue == null) {
            System.clearProperty("rsfabric.runtime.unsafe");
        } else {
            System.setProperty("rsfabric.runtime.unsafe", priorValue);
        }
    }
}

final class Phase8AdmissionFixture {
    private Phase8AdmissionFixture() {}
}
