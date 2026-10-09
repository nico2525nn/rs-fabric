package dev.rsfabric.phase8;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.server.MinecraftServer;

/** One-shot live probes called from methods merged into MinecraftServer by this untrusted Mod. */
public final class Phase8MixinProbeSupport {
    private static final String PROBE_PROPERTY = "rsfabric.phase8.probe";
    public static final String DEEP_HIDDEN_CLASS_INITIALIZED_PROPERTY =
            "rsfabric.phase8.deepHiddenClassInitialized";
    private static final AtomicBoolean LIFECYCLE_TRIGGERED = new AtomicBoolean();
    private static final AtomicBoolean THREAD_TRIGGERED = new AtomicBoolean();
    private static final AtomicBoolean MIXIN_PROVENANCE_TRIGGERED = new AtomicBoolean();
    private static final AtomicBoolean DEEP_MIXIN_CLASS_DEFINITION_TRIGGERED = new AtomicBoolean();
    private static final AtomicBoolean DEEP_TERMINAL_MIXIN_THREAD_TRIGGERED = new AtomicBoolean();
    private static volatile Thread mixinStartedWorker;
    private static Map<Object, Object> savedMixinOwners;
    private static Map<Object, Object> savedMixinFrozenOwners;
    private static Instrumentation nativeOnlyInstrumentation;
    private static ClassFileTransformer nativeOnlyTransformer;
    private static Field nativeOnlyRuntimeGuardField;
    private static boolean nativeOnlyPreviousRuntimeGuard;
    private static Field nativeOnlyHiddenClassHandlerField;
    private static Object nativeOnlyPreviousHiddenClassHandler;
    private static boolean nativeOnlyTransformerRemoved;

    private Phase8MixinProbeSupport() {}

    public static void probeForgedLifecycle(MinecraftServer server) {
        if (!matchesProbe("hidden") || !LIFECYCLE_TRIGGERED.compareAndSet(false, true)) {
            return;
        }
        try {
            ServerLifecycleEvents.SERVER_STARTED.invoker().onServerStarted(server);
            throw new IllegalStateException("a suffix-spoofed Mod Mixin invoked SERVER_STARTED successfully");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !rejected.getMessage().contains(
                            "authentic Minecraft Mixin boundary")) {
                throw rejected;
            }
        }
        System.out.println(
                "RS_FABRIC_PHASE8_UNTRUSTED_LIFECYCLE_MIXIN_REJECTED suffix=fabric_lifecycle_events_v1$afterSetupServer");
    }

    public static void probeMixinThreadStart(MinecraftServer server) {
        if (!matchesProbe("mixin-thread") || !THREAD_TRIGGERED.compareAndSet(false, true)) {
            return;
        }
        Phase8DeoptimizationProbeMod.writeDurableWorldMarker(server);
        Phase8MixinThreadTarget.reset();
        Thread worker = new Thread(Phase8MixinThreadTarget.INSTANCE, "rs-fabric-phase8-untrusted-mixin-worker");
        mixinStartedWorker = worker;
        try {
            worker.start();
            throw new IllegalStateException("a Mod Mixin started a worker without runtime deoptimization");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !rejected.getMessage().contains("unverified Mod thread start was rejected")) {
                throw rejected;
            }
        }
        if (worker.isAlive() || Phase8MixinThreadTarget.bodyRan()) {
            throw new IllegalStateException("the rejected Mod Mixin worker ran before thread deoptimization");
        }
        System.out.println(
                "RS_FABRIC_PHASE8_UNTRUSTED_MIXIN_THREAD_REJECTED owner=Phase8MixinThreadStartMixin body_ran=false");
    }

    public static boolean mixinWorkerBodyRan() {
        return Phase8MixinThreadTarget.bodyRan();
    }

    public static boolean mixinWorkerAlive() {
        Thread worker = mixinStartedWorker;
        return worker != null && worker.isAlive();
    }

    public static boolean beginMixinProvenanceProbe() {
        return matchesProbe("mixin-provenance") && MIXIN_PROVENANCE_TRIGGERED.compareAndSet(false, true);
    }

    public static boolean beginDeepMixinClassDefinitionProbe() {
        return matchesProbe("mixin-deep-stack")
                && DEEP_MIXIN_CLASS_DEFINITION_TRIGGERED.compareAndSet(false, true);
    }

    public static byte[] deepHiddenClassBytes() {
        try (InputStream input = Phase8MixinProbeSupport.class.getResourceAsStream(
                "/net/minecraft/server/Phase8DeepHiddenClassFixture.class")) {
            if (input == null) {
                throw new IllegalStateException("the Phase 8 deep hidden-class bytes are absent from the Mod artifact");
            }
            return input.readAllBytes();
        } catch (IOException failure) {
            throw new IllegalStateException("could not read the Phase 8 deep hidden-class fixture", failure);
        }
    }

    public static void probeDeepTerminalMixinThreadStart() {
        if (!matchesProbe("mixin-deep-stack")
                || !DEEP_TERMINAL_MIXIN_THREAD_TRIGGERED.compareAndSet(false, true)) {
            return;
        }
        String workerName = "rs-fabric-phase8-deep-terminal-mixin-worker";
        Thread worker = new Thread(workerName);
        worker.setDaemon(true);
        try {
            deepThreadStart(worker, 192);
            throw new IllegalStateException("the native terminal Mixin stack guard allowed Thread.start");
        } catch (IllegalStateException rejected) {
            if (rejected.getMessage() == null
                    || !rejected.getMessage().contains("unverified Mod thread start was rejected before Thread.run")) {
                throw rejected;
            }
        }
        if (worker.getState() != Thread.State.NEW) {
            throw new IllegalStateException("the deep terminal Mixin thread started before rejection");
        }
        System.out.println("RS_FABRIC_PHASE8_DEEP_TERMINAL_MIXIN_THREAD_REJECTED_BEFORE_START");
    }

    private static void deepThreadStart(Thread thread, int remaining) {
        if (remaining > 0) {
            deepThreadStart(thread, remaining - 1);
            return;
        }
        thread.start();
    }

    public static void writeDurableWorldMarker(MinecraftServer server) {
        Phase8DeoptimizationProbeMod.writeDurableWorldMarker(server);
    }

    /** Simulates reflective Mod tampering with the Java provenance cache. */
    public static void clearJavaMixinProvenanceForProbe() {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field activeTransformerField = observer.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            Object transformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (transformer == null) {
                throw new IllegalStateException("runtime observer transformer is unavailable");
            }
            Field provenanceField = transformer.getClass().getDeclaredField("mixinMethodOrigins");
            provenanceField.setAccessible(true);
            Object provenance = provenanceField.get(transformer);
            Field ownersField = provenance.getClass().getDeclaredField("owners");
            ownersField.setAccessible(true);
            Object owners = ownersField.get(provenance);
            if (!(owners instanceof Map<?, ?> ownerMap) || ownerMap.isEmpty()) {
                throw new IllegalStateException("the Java Mixin provenance fixture was not populated before tampering");
            }
            @SuppressWarnings("unchecked")
            Map<Object, Object> mutableOwners = (Map<Object, Object>) ownerMap;
            savedMixinOwners = new HashMap<>(mutableOwners);
            mutableOwners.clear();
            Field frozenOwnersField = provenance.getClass().getDeclaredField("frozenOwners");
            frozenOwnersField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Object, Object> frozenOwners = (Map<Object, Object>) frozenOwnersField.get(provenance);
            if (frozenOwners == null || frozenOwners.isEmpty()) {
                throw new IllegalStateException("the frozen Java Mixin provenance fixture was not populated");
            }
            savedMixinFrozenOwners = frozenOwners;
            frozenOwnersField.set(provenance, Map.of());
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not clear the Java Mixin provenance cache", failure);
        }
        System.out.println("RS_FABRIC_PHASE8_MIXIN_JAVA_PROVENANCE_CACHES_CLEARED mutable=true frozen=true");
    }

    /** Temporarily disables Java class-definition checks so the native gate is exercised alone. */
    public static void disableJavaClassDefinitionGateForProbe() {
        try {
            Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
            Field instrumentationField = observer.getDeclaredField("instrumentation");
            instrumentationField.setAccessible(true);
            nativeOnlyInstrumentation = (Instrumentation) instrumentationField.get(null);
            Field activeTransformerField = observer.getDeclaredField("ACTIVE_TRANSFORMER");
            activeTransformerField.setAccessible(true);
            Object activeTransformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
            if (nativeOnlyInstrumentation == null
                    || !(activeTransformer instanceof ClassFileTransformer transformer)) {
                throw new IllegalStateException("the native-only Mixin fixture found no Java runtime guard");
            }
            nativeOnlyTransformer = transformer;
            nativeOnlyRuntimeGuardField = transformer.getClass().getDeclaredField("runtimeGuardEnabled");
            nativeOnlyRuntimeGuardField.setAccessible(true);
            nativeOnlyPreviousRuntimeGuard = nativeOnlyRuntimeGuardField.getBoolean(transformer);
            Class<?> bootstrapGate = Class.forName(
                    "dev.rsfabric.frontend.observer.RuntimeThreadStartGate", false, null);
            nativeOnlyHiddenClassHandlerField = bootstrapGate.getDeclaredField("hiddenClassHandler");
            nativeOnlyHiddenClassHandlerField.setAccessible(true);
            nativeOnlyPreviousHiddenClassHandler = nativeOnlyHiddenClassHandlerField.get(null);
            if (nativeOnlyPreviousHiddenClassHandler == null
                    || !nativeOnlyInstrumentation.removeTransformer(transformer)) {
                throw new IllegalStateException("the native-only Mixin fixture could not remove Java policy");
            }
            nativeOnlyTransformerRemoved = true;
            nativeOnlyRuntimeGuardField.setBoolean(transformer, false);
            nativeOnlyHiddenClassHandlerField.set(null, null);
        } catch (ReflectiveOperationException failure) {
            restoreJavaClassDefinitionGateAfterProbe();
            throw new IllegalStateException("could not disable Java class-definition policy", failure);
        } catch (RuntimeException | Error failure) {
            restoreJavaClassDefinitionGateAfterProbe();
            throw failure;
        }
        System.out.println(
                "RS_FABRIC_PHASE8_NATIVE_ONLY_MIXIN_GUARD_ACTIVE transformer_removed=true java_flag=false hidden_class_callback=null");
    }

    public static void restoreJavaClassDefinitionGateAfterProbe() {
        try {
            if (savedMixinOwners != null) {
                Class<?> observer = ClassLoader.getSystemClassLoader().loadClass(
                        "dev.rsfabric.frontend.observer.PostMixinObserverAgent");
                Field activeTransformerField = observer.getDeclaredField("ACTIVE_TRANSFORMER");
                activeTransformerField.setAccessible(true);
                Object transformer = ((AtomicReference<?>) activeTransformerField.get(null)).get();
                Field provenanceField = transformer.getClass().getDeclaredField("mixinMethodOrigins");
                provenanceField.setAccessible(true);
                Object provenance = provenanceField.get(transformer);
                Field ownersField = provenance.getClass().getDeclaredField("owners");
                ownersField.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<Object, Object> owners = (Map<Object, Object>) ownersField.get(provenance);
                owners.putAll(savedMixinOwners);
                savedMixinOwners = null;
                Field frozenOwnersField = provenance.getClass().getDeclaredField("frozenOwners");
                frozenOwnersField.setAccessible(true);
                frozenOwnersField.set(provenance, savedMixinFrozenOwners);
                savedMixinFrozenOwners = null;
            }
            if (nativeOnlyHiddenClassHandlerField != null) {
                nativeOnlyHiddenClassHandlerField.set(null, nativeOnlyPreviousHiddenClassHandler);
                nativeOnlyHiddenClassHandlerField = null;
                nativeOnlyPreviousHiddenClassHandler = null;
            }
            if (nativeOnlyRuntimeGuardField != null) {
                nativeOnlyRuntimeGuardField.setBoolean(nativeOnlyTransformer, nativeOnlyPreviousRuntimeGuard);
                nativeOnlyRuntimeGuardField = null;
            }
            if (nativeOnlyTransformerRemoved) {
                nativeOnlyInstrumentation.addTransformer(nativeOnlyTransformer, true);
                nativeOnlyTransformerRemoved = false;
            }
            nativeOnlyInstrumentation = null;
            nativeOnlyTransformer = null;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("could not restore Java class-definition policy", failure);
        }
        System.out.println("RS_FABRIC_PHASE8_MIXIN_JAVA_PROVENANCE_RESTORED");
    }

    private static boolean matchesProbe(String expectedProbe) {
        return expectedProbe.equals(System.getProperty(PROBE_PROPERTY));
    }
}
