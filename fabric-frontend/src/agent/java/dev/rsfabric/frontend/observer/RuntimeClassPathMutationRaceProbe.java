package dev.rsfabric.frontend.observer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Test-only live race proving Knot's URL classpath sink waits for snapshot publication. */
public final class RuntimeClassPathMutationRaceProbe {
    private static final String PROBE_PROPERTY = "rsfabric.observer.runtimeOriginSnapshotProbe";
    // Inventory capture hashes the full resolved classpath and can exceed ten seconds on a cold disk.
    private static final long TIMEOUT_SECONDS = 120;
    private static final CountDownLatch captureLockHeld = new CountDownLatch(1);
    private static final CountDownLatch mutationAttemptStarted = new CountDownLatch(1);
    private static final CountDownLatch mutationFinished = new CountDownLatch(1);

    private static volatile Object launcher;
    private static volatile Method mutationMethod;
    private static volatile URL mutationUrl;
    private static volatile Thread mutationThread;
    private static volatile Throwable mutationOutcome;

    private RuntimeClassPathMutationRaceProbe() {}

    /** Called by capture after taking the delegate monitor and before reading the classpath. */
    public static void start(ClassLoader knotTargetLoader, Path source) {
        if (!Boolean.getBoolean(PROBE_PROPERTY)) return;
        if (knotTargetLoader == null || source == null
                || !knotTargetLoader.getClass().getName().equals("net.fabricmc.loader.impl.launch.knot.KnotClassLoader")) {
            throw new IllegalArgumentException("runtime classpath mutation race requires the active Knot URL sink");
        }
        synchronized (RuntimeClassPathMutationRaceProbe.class) {
            if (mutationThread != null) {
                throw new IllegalStateException("runtime classpath mutation race was started more than once");
            }
            try {
                launcher = knotTargetLoader;
                mutationMethod = knotTargetLoader.getClass().getMethod("addUrlFwd", URL.class);
                mutationMethod.setAccessible(true);
                if (!mutationMethod.getReturnType().equals(void.class)) {
                    throw new IllegalStateException("pinned Knot URL forwarding method changed");
                }
                mutationUrl = source.toUri().toURL();
                mutationThread = new Thread(RuntimeClassPathMutationRaceProbe::attemptMutation,
                        "rs-fabric-classpath-snapshot-race");
                mutationThread.setDaemon(true);
                mutationThread.start();
            } catch (ReflectiveOperationException | java.net.MalformedURLException error) {
                throw new IllegalStateException("could not start the pinned Knot URL mutation race", error);
            }
        }
    }

    /** Invoked while the snapshot owns the exact delegate monitor used by Knot mutators. */
    static void verifyMutationWaitsForCaptureLock() {
        if (!Boolean.getBoolean(PROBE_PROPERTY) || mutationThread == null) return;
        captureLockHeld.countDown();
        try {
            if (!mutationAttemptStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("concurrent classpath mutation did not reach the capture lock");
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                if (mutationFinished.getCount() == 0) {
                    throw new IllegalStateException(
                            "Knot URL mutation finished before snapshot released its delegate lock: "
                                    + mutationOutcome,
                            mutationOutcome);
                }
                if (mutationThread.getState() == Thread.State.BLOCKED) {
                    return;
                }
                Thread.sleep(1);
            }
            throw new IllegalStateException("concurrent classpath mutation did not block on the capture monitor");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while proving classpath mutation serialization", error);
        }
    }

    /** Called from the preLaunch fixture after publication and before its other direct mutation checks. */
    public static void assertMutationWasDeniedAfterCapture() {
        if (!Boolean.getBoolean(PROBE_PROPERTY)) return;
        try {
            if (!mutationFinished.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("concurrent classpath mutation did not finish after snapshot publication");
            }
            Throwable outcome = mutationOutcome;
            if (!(outcome instanceof IllegalStateException denied)
                    || denied.getMessage() == null
                    || !denied.getMessage().contains("RS_FABRIC_RUNTIME_CLASS_PATH_ADDITION_DENIED")) {
                throw new IllegalStateException("concurrent classpath mutation was not denied by the sealed snapshot", outcome);
            }
            synchronized (RuntimeClassPathMutationRaceProbe.class) {
                launcher = null;
                mutationMethod = null;
                mutationUrl = null;
                mutationThread = null;
                mutationOutcome = null;
            }
            System.out.println("RS_FABRIC_RUNTIME_CLASS_PATH_CONCURRENT_MUTATION_OK serialized=true denied=true");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while checking concurrent classpath mutation", error);
        }
    }

    private static void attemptMutation() {
        try {
            if (!captureLockHeld.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("runtime classpath mutation race never observed snapshot capture");
            }
            mutationAttemptStarted.countDown();
            mutationMethod.invoke(launcher, mutationUrl);
            mutationOutcome = new IllegalStateException("concurrent classpath mutation unexpectedly succeeded");
        } catch (InvocationTargetException error) {
            mutationOutcome = error.getCause() == null ? error : error.getCause();
        } catch (Throwable error) {
            mutationOutcome = error;
        } finally {
            mutationFinished.countDown();
        }
    }
}
