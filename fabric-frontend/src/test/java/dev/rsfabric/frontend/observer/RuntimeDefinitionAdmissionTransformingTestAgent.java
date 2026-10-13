package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Adversarial Java transformer used to verify native JVMTI callback ordering. */
public final class RuntimeDefinitionAdmissionTransformingTestAgent {
    private static final AtomicInteger INITIAL_TRANSFORMS = new AtomicInteger();
    private static final AtomicInteger RETRANSFORMS = new AtomicInteger();
    private static final AtomicBoolean BLOCK_NEXT_ARM_RACE_DEFINITION = new AtomicBoolean();
    private static volatile CountDownLatch armRaceDefinitionEntered = new CountDownLatch(0);
    private static volatile CountDownLatch releaseArmRaceDefinition = new CountDownLatch(0);
    private static volatile Instrumentation instrumentation;
    private static volatile ClassFileTransformer finalDefinitionTransformer;

    private RuntimeDefinitionAdmissionTransformingTestAgent() {}

    public static void premain(String arguments, Instrumentation value) {
        if ("phase8-premain-probe".equals(arguments)) {
            System.err.println("RS_FABRIC_JAVA_PREMAIN_PROBE_RAN");
        }
        instrumentation = value;
        value.addTransformer(new MutatingTransformer(), true);
        finalDefinitionTransformer = RuntimeClassDefinitionGate.prepareFinalDefinitionTransformer(value);
    }

    public static Instrumentation instrumentation() {
        Instrumentation current = instrumentation;
        if (current == null) throw new AssertionError("test transformer agent was not initialized");
        return current;
    }

    public static int initialTransformCount() {
        return INITIAL_TRANSFORMS.get();
    }

    public static int retransformCount() {
        return RETRANSFORMS.get();
    }

    public static boolean tryRegisterLateMutatingTransformer() {
        try {
            instrumentation().addTransformer(new LateMutatingTransformer(), true);
            return false;
        } catch (SecurityException expected) {
            return true;
        }
    }

    public static void registerTransformerAfterVerifierPreparation() {
        instrumentation().addTransformer(new PreArmLateMutatingTransformer(), true);
    }

    public static boolean tryRemoveFinalDefinitionTransformer() {
        try {
            instrumentation().removeTransformer(finalDefinitionTransformer);
            return false;
        } catch (SecurityException expected) {
            return true;
        }
    }

    public static boolean trySetFinalTransformerNativeMethodPrefix() {
        try {
            instrumentation().setNativeMethodPrefix(finalDefinitionTransformer, "rsFabricLate_");
            return false;
        } catch (SecurityException expected) {
            return true;
        }
    }

    public static void blockNextArmRaceDefinition() {
        armRaceDefinitionEntered = new CountDownLatch(1);
        releaseArmRaceDefinition = new CountDownLatch(1);
        BLOCK_NEXT_ARM_RACE_DEFINITION.set(true);
    }

    public static boolean awaitArmRaceDefinition() throws InterruptedException {
        return armRaceDefinitionEntered.await(10, TimeUnit.SECONDS);
    }

    public static void releaseArmRaceDefinition() {
        releaseArmRaceDefinition.countDown();
    }

    private static final class MutatingTransformer implements ClassFileTransformer {
        private static final String INITIAL_TARGET =
                "dev/rsfabric/frontend/observer/GateTransformedFixture";
        private static final String RETRANSFORM_TARGET =
                "dev/rsfabric/frontend/observer/GateRetransformedFixture";
        private static final String ARM_RACE_TARGET =
                "dev/rsfabric/frontend/observer/GateArmRaceFixture";

        @Override
        public byte[] transform(
                ClassLoader loader,
                String className,
                Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain,
                byte[] classfileBuffer) {
            if (INITIAL_TARGET.equals(className) && classBeingRedefined == null) {
                INITIAL_TRANSFORMS.incrementAndGet();
                return replaceMarker(classfileBuffer);
            }
            if (RETRANSFORM_TARGET.equals(className) && classBeingRedefined != null) {
                RETRANSFORMS.incrementAndGet();
                return replaceMarker(classfileBuffer);
            }
            if (ARM_RACE_TARGET.equals(className) && classBeingRedefined == null
                    && BLOCK_NEXT_ARM_RACE_DEFINITION.compareAndSet(true, false)) {
                armRaceDefinitionEntered.countDown();
                try {
                    if (!releaseArmRaceDefinition.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("arm-race test did not release its blocked definition");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("arm-race test transformer was interrupted", interrupted);
                }
            }
            return null;
        }

        private static byte[] replaceMarker(byte[] classfileBuffer) {
            byte[] original = "original".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] changed = "tampered".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] transformed = classfileBuffer.clone();
            int matches = 0;
            for (int offset = 0; offset <= transformed.length - original.length; offset++) {
                boolean match = true;
                for (int index = 0; index < original.length; index++) {
                    if (transformed[offset + index] != original[index]) {
                        match = false;
                        break;
                    }
                }
                if (!match) continue;
                System.arraycopy(changed, 0, transformed, offset, changed.length);
                matches++;
                offset += original.length - 1;
            }
            if (matches != 1) throw new IllegalStateException("expected one class marker, found " + matches);
            return transformed;
        }
    }

    private static final class LateMutatingTransformer implements ClassFileTransformer {
        private static final String TARGET_CLASS =
                "dev/rsfabric/frontend/observer/GateLateTransformerFixture";

        @Override
        public byte[] transform(
                ClassLoader loader,
                String className,
                Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain,
                byte[] classfileBuffer) {
            if (TARGET_CLASS.equals(className) && classBeingRedefined == null) {
                return MutatingTransformer.replaceMarker(classfileBuffer);
            }
            return null;
        }
    }

    private static final class PreArmLateMutatingTransformer implements ClassFileTransformer {
        private static final String TARGET_CLASS =
                "dev/rsfabric/frontend/observer/GateArmLateTransformerFixture";

        @Override
        public byte[] transform(
                ClassLoader loader,
                String className,
                Class<?> classBeingRedefined,
                ProtectionDomain protectionDomain,
                byte[] classfileBuffer) {
            if (TARGET_CLASS.equals(className) && classBeingRedefined == null) {
                return MutatingTransformer.replaceMarker(classfileBuffer);
            }
            return null;
        }
    }
}
