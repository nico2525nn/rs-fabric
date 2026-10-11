package dev.rsfabric.frontend.admission;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Runs the native admission primitive through JDK 17's actual class-definition sinks. */
public final class AdmissionJvmtiIntegrationTest {
    private static final String FIXTURE_PACKAGE = "dev.rsfabric.frontend.admission.fixture.";
    private static volatile ByteLoader nestedLoader;
    private static volatile byte[] nestedBufferBytes;
    private static volatile byte[] nestedBootstrapBytes;
    private static volatile byte[] nestedHiddenBytes;
    private static volatile String nestedDefinitionResult;
    private static volatile Throwable transformFailure;

    private AdmissionJvmtiIntegrationTest() {}

    private static native int nativeActivate();
    private static native int nativeAwaitTransform(long timeoutMilliseconds);
    public static native int nativeBlockTransform();
    private static native int nativeStartDrain();
    private static native int nativeStartTestMutexHold();
    private static native int nativeEnableDrainAwaitContentionTest();
    private static native int nativeDrainAwaitContentionObserved();
    private static native int nativeJoinTestMutexHolder(long timeoutMilliseconds);
    private static native void nativeReleaseTestMutexHold();
    private static native int nativeAwaitClosed(long timeoutMilliseconds);
    private static native void nativeReleaseTransform();
    private static native int nativeAwaitDrain(long timeoutMilliseconds);
    private static native int nativeActiveLeases();
    private static native int nativeTerminal();
    private static native int nativeNativeBindMask();
    private static native int nativeDefinitionCounts(int index);
    private static native Class<?> nativeDefineBypass(ClassLoader loader, String name, byte[] bytes);
    private static native Class<?> nativeDefineBootstrapNested(String name, byte[] bytes);
    private static native int nativeDirectBypassRejected();

    public static void main(String[] arguments) throws Exception {
        check(arguments.length == 1, "expected native agent path");
        Path nativeAgent = Path.of(arguments[0]).toAbsolutePath().normalize();
        System.load(nativeAgent.toString());
        preloadHarnessClasses();

        byte[] admittedBytes = classBytes(FIXTURE_PACKAGE + "AdmittedDefinition");
        byte[] rejectedBytes = classBytes(FIXTURE_PACKAGE + "RejectedDefinition");
        byte[] bypassedBytes = classBytes(FIXTURE_PACKAGE + "BypassedDefinition");
        nestedBufferBytes = classBytes(FIXTURE_PACKAGE + "NestedBufferDefinition");
        nestedBootstrapBytes = classBytes(FIXTURE_PACKAGE + "BootstrapDefinition");
        nestedHiddenBytes = classBytes("dev.rsfabric.frontend.admission.HiddenDefinition");
        ByteLoader admittedLoader = new ByteLoader();
        nestedLoader = new ByteLoader();
        CountDownLatch drainWaitersReady = new CountDownLatch(2);
        CountDownLatch releaseDrainWaiters = new CountDownLatch(1);
        AtomicInteger firstDrainWaitResult = new AtomicInteger(-1);
        AtomicInteger secondDrainWaitResult = new AtomicInteger(-1);
        AtomicReference<Throwable> firstDrainWaitFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondDrainWaitFailure = new AtomicReference<>();

        check(nativeActivate() == 1, "native JVMTI admission gate did not activate");
        try {
            nativeDefineBypass(null, null, bypassedBytes);
            throw new AssertionError("unnamed bootstrap-loader JNI DefineClass bypass succeeded while admission was open");
        } catch (SecurityException expected) {
            // An unnamed bootstrap definition cannot be scoped by the JVMTI class name.
        }
        check(nativeDirectBypassRejected() == 1, "open-state unnamed bootstrap JNI bypass was not rejected");
        check(nativeActiveLeases() == 0, "open-state unnamed bootstrap bypass changed lease accounting");
        boolean malformedDefinitionRejected = false;
        try {
            new ByteLoader().defineBytes(
                    FIXTURE_PACKAGE + "SinkFailureDefinition", new byte[] {0, 1, 2, 3});
        } catch (ClassFormatError expected) {
            malformedDefinitionRejected = true;
        }
        check(malformedDefinitionRejected, "malformed class bytes unexpectedly reached the JVM as a class");
        check(nativeActiveLeases() == 0, "failed ClassLoader sink retained its admission lease");

        AtomicReference<Class<?>> admittedClass = new AtomicReference<>();
        AtomicReference<Throwable> admittedFailure = new AtomicReference<>();
        Thread admittedDefinition = new Thread(
                new DefinitionTask(admittedLoader, "AdmittedDefinition", admittedBytes,
                        admittedClass, admittedFailure),
                "admitted-class-definition");
        admittedDefinition.start();

        check(nativeAwaitTransform(5000) == 1, "definition did not reach the real Java transform callback");
        check(nativeActiveLeases() == 1, "definition sink did not retain exactly one admission lease");
        check(nativeStartDrain() == 0, "could not start asynchronous drain");
        check(nativeAwaitClosed(5000) == 1, "drain did not close admission while the sink was blocked");
        check(nativeActiveLeases() == 1, "drain lost the in-flight definition lease");

        AtomicReference<Throwable> bootstrapBypassFailure = new AtomicReference<>();
        Thread bootstrapBypass = new Thread(
                new BootstrapBypassTask(bypassedBytes, bootstrapBypassFailure),
                "draining-unnamed-bootstrap-bypass");
        bootstrapBypass.start();
        bootstrapBypass.join(5000);
        check(!bootstrapBypass.isAlive(), "draining unnamed bootstrap bypass did not finish");
        check(bootstrapBypassFailure.get() == null,
                "draining unnamed bootstrap bypass was not rejected: " + bootstrapBypassFailure.get());
        check(nativeDirectBypassRejected() == 1, "draining unnamed bootstrap JNI bypass was not rejected");
        check(nativeActiveLeases() == 1, "unnamed bootstrap bypass changed the admitted drain lease");

        AtomicReference<Throwable> rejectedFailure = new AtomicReference<>();
        Thread rejectedDefinition = new Thread(
                new DefinitionTask(new ByteLoader(), "RejectedDefinition", rejectedBytes,
                        new AtomicReference<>(), rejectedFailure),
                "rejected-class-definition");
        rejectedDefinition.start();
        rejectedDefinition.join(5000);
        check(!rejectedDefinition.isAlive(), "post-close definition thread did not finish");
        check(rejectedFailure.get() instanceof SecurityException,
                "new thread was not rejected before entering the class-definition sink");
        check(nativeActiveLeases() == 1, "rejected definition changed in-flight lease accounting");

        check(nativeStartTestMutexHold() == 1,
                "could not hold the completion mutex for the deadline regression test");
        int timedDrainResult = -1;
        long waitElapsedMilliseconds = -1;
        try {
            nativeReleaseTransform();
            admittedDefinition.join(10000);
            check(!admittedDefinition.isAlive(), "admitted definition did not leave its sink");
            check(admittedFailure.get() == null, "admitted definition failed");
            check(admittedClass.get() != null, "admitted class was not published by the JVM");
            check(transformFailure == null, "nested definition from transform failed: " + transformFailure);
            check("buffer=23,hidden=31,bootstrap=41".equals(nestedDefinitionResult),
                    "same-thread nested definitions did not complete during drain");

            long waitStartedAt = System.nanoTime();
            timedDrainResult = nativeAwaitDrain(50);
            waitElapsedMilliseconds = (System.nanoTime() - waitStartedAt) / 1_000_000L;
        } finally {
            nativeReleaseTestMutexHold();
        }
        check(timedDrainResult != 0,
                "drain completed while its completion mutex was intentionally held");
        check(waitElapsedMilliseconds < 500,
                "drain deadline was exceeded while waiting for a contended test mutex");
        check(nativeJoinTestMutexHolder(5000) == 0,
                "test completion-mutex holder did not exit cleanly");
        check(nativeEnableDrainAwaitContentionTest() == 0,
                "could not enable deterministic concurrent drain wait contention");
        Thread firstDrainWaiter = new Thread(new DrainAwaitTask(
                drainWaitersReady, releaseDrainWaiters, firstDrainWaitResult, firstDrainWaitFailure),
                "first-concurrent-drain-waiter");
        Thread secondDrainWaiter = new Thread(new DrainAwaitTask(
                drainWaitersReady, releaseDrainWaiters, secondDrainWaitResult, secondDrainWaitFailure),
                "second-concurrent-drain-waiter");
        firstDrainWaiter.start();
        secondDrainWaiter.start();
        boolean bothDrainWaitersReady = drainWaitersReady.await(5, TimeUnit.SECONDS);
        releaseDrainWaiters.countDown();
        firstDrainWaiter.join(10000);
        secondDrainWaiter.join(10000);
        check(bothDrainWaitersReady, "concurrent drain waiters did not reach the start barrier");
        check(!firstDrainWaiter.isAlive() && !secondDrainWaiter.isAlive(),
                "concurrent drain waiters did not finish");
        check(firstDrainWaitFailure.get() == null && secondDrainWaitFailure.get() == null,
                "concurrent drain wait raised an unexpected failure");
        check(firstDrainWaitResult.get() == 0 && secondDrainWaitResult.get() == 0,
                "concurrent drain wait did not reap the completed drain thread exactly once");
        check(nativeDrainAwaitContentionObserved() == 1,
                "concurrent drain waiters did not contend on the timed reaping lock");
        check(nativeTerminal() == 1, "admission did not become terminal after the final sink returned");
        check(nativeActiveLeases() == 0, "terminal admission retained an active lease");

        int hooksBeforeTerminalBypass = nativeDefinitionCounts(3);
        try {
            nativeDefineBypass(new ByteLoader(), FIXTURE_PACKAGE + "BypassedDefinition", bypassedBytes);
            throw new AssertionError("direct JNI DefineClass bypass unexpectedly succeeded");
        } catch (SecurityException expected) {
            // The JVMTI hook rejects unadmitted bytes before the VM publishes the class.
        }
        check(nativeDirectBypassRejected() == 1, "application-loader JNI bypass was not rejected");
        try {
            nativeDefineBypass(null, FIXTURE_PACKAGE + "BypassedDefinition", bypassedBytes);
            throw new AssertionError("bootstrap-loader JNI DefineClass bypass unexpectedly succeeded");
        } catch (SecurityException expected) {
            // The bootstrap-loader path obeys the same admission rule.
        }
        check(nativeDirectBypassRejected() == 1, "bootstrap-loader JNI bypass was not rejected");
        try {
            nativeDefineBypass(null, null, bypassedBytes);
            throw new AssertionError("unnamed bootstrap-loader JNI DefineClass bypass unexpectedly succeeded");
        } catch (SecurityException expected) {
            // A missing JNI class name cannot opt out of the class-file hook's admission check.
        }
        check(nativeDirectBypassRejected() == 1, "terminal unnamed bootstrap-loader JNI bypass was not rejected");
        check(nativeDefinitionCounts(3) == hooksBeforeTerminalBypass,
                "rejected direct JNI bypass reached an admitted test fixture hook");
        check(nativeDefinitionCounts(4) == 2, "unadmitted direct definitions were not both recorded");

        int bindMask = nativeNativeBindMask();
        check((bindMask & 7) == 7,
                "JVMTI NativeMethodBind did not report all three JDK 17 definition sinks");
        check(nativeDefinitionCounts(0) > 0, "ClassLoader.defineClass0 was not exercised");
        check(nativeDefinitionCounts(1) > 0, "ClassLoader.defineClass1 was not exercised");
        check(nativeDefinitionCounts(2) > 0, "ClassLoader.defineClass2 was not exercised");
        check(nativeDefinitionCounts(5) >= 2, "nested definition did not borrow the existing same-thread lease");
        check(nativeDefinitionCounts(3) >= 3, "not all admitted fixture definitions reached the JVMTI hook");
        System.out.println("JDK17_DEFINITION_ADMISSION_OK");
        System.out.println(nativeActiveLeases());
        System.out.println(nativeDefinitionCounts(0));
        System.out.println(nativeDefinitionCounts(1));
        System.out.println(nativeDefinitionCounts(2));
        System.out.println(nativeDefinitionCounts(5));
        System.out.println(nativeDefinitionCounts(3));
        System.out.println(nativeDefinitionCounts(4));
    }

    public static void defineNestedWhileDraining() throws Exception {
        Class<?> bufferClass = nestedLoader.defineBuffer(
                FIXTURE_PACKAGE + "NestedBufferDefinition", nestedBufferBytes);
        int bufferValue = ((Number) bufferClass.getMethod("value").invoke(null)).intValue();
        Class<?> hiddenClass = MethodHandles.lookup().defineHiddenClass(nestedHiddenBytes, true).lookupClass();
        int hiddenValue = ((Number) hiddenClass.getMethod("value").invoke(null)).intValue();
        Class<?> bootstrapClass = nativeDefineBootstrapNested(
                FIXTURE_PACKAGE + "BootstrapDefinition", nestedBootstrapBytes);
        int bootstrapValue = ((Number) bootstrapClass.getMethod("value").invoke(null)).intValue();
        nestedDefinitionResult = "buffer=" + bufferValue + ",hidden=" + hiddenValue
                + ",bootstrap=" + bootstrapValue;
    }

    public static void recordTransformFailure(Throwable failure) {
        transformFailure = failure;
    }

    private static void preloadHarnessClasses() throws ClassNotFoundException {
        Class.forName(AdmissionJvmtiIntegrationTest.class.getName(), true,
                AdmissionJvmtiIntegrationTest.class.getClassLoader());
        Class.forName(AdmissionJvmtiIntegrationAgent.class.getName(), true,
                AdmissionJvmtiIntegrationAgent.class.getClassLoader());
        Class.forName(ByteLoader.class.getName(), true, ByteLoader.class.getClassLoader());
        Class.forName(DefinitionTask.class.getName(), true, DefinitionTask.class.getClassLoader());
        Class.forName(BootstrapBypassTask.class.getName(), true, BootstrapBypassTask.class.getClassLoader());
        Class.forName(DrainAwaitTask.class.getName(), true, DrainAwaitTask.class.getClassLoader());
        Class.forName(SecurityException.class.getName());
        Class.forName(LinkageError.class.getName());
        Class.forName(ClassFormatError.class.getName());
        Class.forName(AssertionError.class.getName());
        Class.forName(IllegalStateException.class.getName());
        Class.forName(Method.class.getName());
        Class.forName(ByteBuffer.class.getName());
        Class.forName(MethodHandles.class.getName());
    }

    private static byte[] classBytes(String binaryName) throws IOException {
        String resource = "/" + binaryName.replace('.', '/') + ".class";
        try (InputStream input = AdmissionJvmtiIntegrationTest.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IOException("missing fixture bytes: " + resource);
            }
            return input.readAllBytes();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    public static final class ByteLoader extends ClassLoader {
        ByteLoader() {
            super(ClassLoader.getSystemClassLoader());
        }

        Class<?> defineBytes(String name, byte[] bytes) {
            return defineClass(name, bytes, 0, bytes.length);
        }

        Class<?> defineBuffer(String name, byte[] bytes) {
            ByteBuffer direct = ByteBuffer.allocateDirect(bytes.length);
            direct.put(bytes).flip();
            return defineClass(name, direct, (ProtectionDomain) null);
        }
    }

    private static final class DefinitionTask implements Runnable {
        private final ByteLoader loader;
        private final String simpleName;
        private final byte[] bytes;
        private final AtomicReference<Class<?>> result;
        private final AtomicReference<Throwable> failure;

        private DefinitionTask(
                ByteLoader loader,
                String simpleName,
                byte[] bytes,
                AtomicReference<Class<?>> result,
                AtomicReference<Throwable> failure) {
            this.loader = loader;
            this.simpleName = simpleName;
            this.bytes = bytes;
            this.result = result;
            this.failure = failure;
        }

        @Override
        public void run() {
            try {
                Class<?> defined = loader.defineBytes(FIXTURE_PACKAGE + simpleName, bytes);
                if (result != null) result.set(defined);
            } catch (Throwable error) {
                failure.set(error);
            }
        }
    }

    private static final class BootstrapBypassTask implements Runnable {
        private final byte[] bytes;
        private final AtomicReference<Throwable> failure;

        private BootstrapBypassTask(byte[] bytes, AtomicReference<Throwable> failure) {
            this.bytes = bytes;
            this.failure = failure;
        }

        @Override
        public void run() {
            try {
                nativeDefineBypass(null, null, bytes);
                failure.set(new AssertionError("unnamed bootstrap JNI DefineClass bypass succeeded"));
            } catch (SecurityException expected) {
                // The class-file hook must reject the unleased sink before publishing a class.
            } catch (Throwable unexpected) {
                failure.set(unexpected);
            }
        }
    }

    private static final class DrainAwaitTask implements Runnable {
        private final CountDownLatch ready;
        private final CountDownLatch release;
        private final AtomicInteger result;
        private final AtomicReference<Throwable> failure;

        private DrainAwaitTask(
                CountDownLatch ready,
                CountDownLatch release,
                AtomicInteger result,
                AtomicReference<Throwable> failure) {
            this.ready = ready;
            this.release = release;
            this.result = result;
            this.failure = failure;
        }

        @Override
        public void run() {
            ready.countDown();
            try {
                check(release.await(5, TimeUnit.SECONDS), "concurrent drain wait was not released");
                result.set(nativeAwaitDrain(5000));
            } catch (Throwable caught) {
                failure.set(caught);
            }
        }
    }
}
