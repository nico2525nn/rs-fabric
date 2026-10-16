package dev.rsfabric.bridge;

import java.lang.StackWalker;
import java.util.concurrent.atomic.AtomicBoolean;

/** Authenticated bridge for a source-backed generated-class runtime requirement. */
public final class Phase8GeneratedClassRequirementBridge {
    private static final String PROBE_PROPERTY = "rsfabric.phase8.sourceRequirementProbe";
    private static final String RUNTIME_GUARD_PROPERTY = "rsfabric.observer.runtimeGuard";
    private static final String OBSERVER_AGENT = "dev.rsfabric.frontend.observer.PostMixinObserverAgent";
    private static final String FIXTURE = "dev.rsfabric.frontend.Phase4EventProbeMod";
    private static final String KNOT_CLASS_LOADER = "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String GENERATED_LOCAL_REF =
            "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalBooleanRefImpl";
    private static final Object SOURCE_REQUIREMENT_CAPABILITY = new Object();
    private static final AtomicBoolean CAPABILITY_ISSUED = new AtomicBoolean();
    private static final AtomicBoolean REQUIREMENT_REPORTED = new AtomicBoolean();
    private static final Phase8GeneratedClassRequirementScope SCOPE =
            new Phase8GeneratedClassRequirementScope();
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private Phase8GeneratedClassRequirementBridge() {}

    /** Gives the loaded system observer agent its one unforgeable report capability. */
    public static Object registerPhase8SourceRequirementCapability() {
        Class<?> caller = CALLER_WALKER.getCallerClass();
        if (!probeEnabled()
                || caller.getClassLoader() != ClassLoader.getSystemClassLoader()
                || !OBSERVER_AGENT.equals(caller.getName())
                || !CAPABILITY_ISSUED.compareAndSet(false, true)) {
            throw new SecurityException("Phase 8 source-receipt authority registration was not made by the observer agent");
        }
        return SOURCE_REQUIREMENT_CAPABILITY;
    }

    /** Closes Rust dispatch only after the observer reports a consumed, completed definition receipt. */
    public static long reportPhase8GeneratedClassRequirement(
            Object capability, String generatedInternalName, String definitionSha256) {
        Class<?> caller = CALLER_WALKER.getCallerClass();
        if (capability != SOURCE_REQUIREMENT_CAPABILITY
                || caller.getClassLoader() != ClassLoader.getSystemClassLoader()
                || !OBSERVER_AGENT.equals(caller.getName())
                || !probeEnabled()
                || !GENERATED_LOCAL_REF.equals(generatedInternalName)
                || definitionSha256 == null
                || !definitionSha256.matches("[0-9a-f]{64}")) {
            throw new SecurityException("Phase 8 requirement did not carry the exact pinned LocalBooleanRef receipt");
        }
        Long activeSequence = Phase4NativeEventBridge.activeRustDispatchSequence();
        long sequence = activeSequence == null ? 0 : activeSequence;
        if (sequence != SCOPE.requireCurrent(sequence)
                || sequence < 41
                || !REQUIREMENT_REPORTED.compareAndSet(false, true)) {
            throw new SecurityException(
                    "Phase 8 LocalBooleanRef definition was outside its fixture-scoped Rust dispatch thread");
        }
        String subject = GENERATED_LOCAL_REF + "@rust-sequence=" + sequence + "#sha256=" + definitionSha256;
        Phase4NativeEventBridge.reportGeneratedClassRuntimeRequirement(subject);
        return sequence;
    }

    /** Opens the one fixture scope in which the generated LocalBooleanRef may report a receipt. */
    public static Object beginPhase8GeneratedClassRequirementScope(long expectedSequence) {
        Class<?> caller = CALLER_WALKER.getCallerClass();
        Long activeSequence = Phase4NativeEventBridge.activeRustDispatchSequence();
        if (!probeEnabled()
                || !FIXTURE.equals(caller.getName())
                || !isActiveKnotClassLoader(caller.getClassLoader())
                || activeSequence == null
                || expectedSequence != activeSequence
                || expectedSequence != 41) {
            throw new SecurityException(
                    "Phase 8 receipt scope was not opened by the pinned fixture during Rust sequence 41");
        }
        return SCOPE.open(expectedSequence);
    }

    /** Closes the fixture scope even if class generation or invocation fails. */
    public static void endPhase8GeneratedClassRequirementScope(Object scope) {
        Class<?> caller = CALLER_WALKER.getCallerClass();
        if (!FIXTURE.equals(caller.getName()) || !isActiveKnotClassLoader(caller.getClassLoader())) {
            throw new SecurityException("Phase 8 receipt scope was not closed by the pinned fixture");
        }
        SCOPE.close(scope);
    }

    private static boolean probeEnabled() {
        return Boolean.getBoolean(PROBE_PROPERTY) && Boolean.getBoolean(RUNTIME_GUARD_PROPERTY);
    }

    private static boolean isActiveKnotClassLoader(ClassLoader loader) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> knotLoader = Class.forName(KNOT_CLASS_LOADER, false, systemLoader);
            return knotLoader.getClassLoader() == systemLoader
                    && loader != null
                    && knotLoader.isInstance(loader)
                    && loader.getClass() == knotLoader;
        } catch (ClassNotFoundException error) {
            return false;
        }
    }
}
