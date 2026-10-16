package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.io.InputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Adversarial Java transformer used to verify native JVMTI callback ordering. */
public final class RuntimeDefinitionAdmissionTransformingTestAgent {
    private static final String STARTUP_JNI_HELPER_PROPERTY =
            "rsfabric.definitionAdmission.startupJniHelper";
    private static final String MUTATING_JVMTI_AGENT_PROPERTY =
            "rsfabric.definitionAdmission.mutatingJvmtiAgent";
    private static final AtomicInteger INITIAL_TRANSFORMS = new AtomicInteger();
    private static final AtomicInteger RETRANSFORMS = new AtomicInteger();
    private static final AtomicBoolean BLOCK_NEXT_ARM_RACE_DEFINITION = new AtomicBoolean();
    private static volatile CountDownLatch armRaceDefinitionEntered = new CountDownLatch(0);
    private static volatile CountDownLatch releaseArmRaceDefinition = new CountDownLatch(0);
    private static volatile Instrumentation instrumentation;
    private static volatile ClassFileTransformer finalDefinitionTransformer;

    private RuntimeDefinitionAdmissionTransformingTestAgent() {}

    public static void premain(String arguments, Instrumentation value) {
        if ("phase8-lambdaform-preload-probe".equals(arguments)) {
            runLambdaFormPreloadProbe(value);
        }
        registerUnwrappedDefinitionProbe();
        runStartupJniDefinitionProbe();
        if ("phase8-premain-probe".equals(arguments)) {
            System.err.println("RS_FABRIC_JAVA_PREMAIN_PROBE_RAN");
        }
        instrumentation = value;
        value.addTransformer(new MutatingTransformer(), true);
        finalDefinitionTransformer = RuntimeClassDefinitionGate.prepareFinalDefinitionTransformer(value);
    }

    private static void runLambdaFormPreloadProbe(Instrumentation value) {
        System.err.println("RS_FABRIC_LAMBDAFORM_PREMAIN_PROBE_RAN");
        value.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(
                    ClassLoader loader,
                    String className,
                    Class<?> classBeingRedefined,
                    ProtectionDomain protectionDomain,
                    byte[] classfileBuffer) {
                if (!"java/lang/invoke/LambdaForm".equals(className) || classBeingRedefined != null) return null;
                byte[] original = "LambdaForm.java".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                byte[] changed = "LambdaForm.jaxx".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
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
                    ++matches;
                    offset += original.length - 1;
                }
                if (matches != 1) {
                    throw new IllegalStateException("expected one LambdaForm SourceFile attribute, found " + matches);
                }
                return transformed;
            }
        }, false);
        try {
            Class.forName("java.lang.invoke.LambdaForm", true, null);
        } catch (ClassNotFoundException error) {
            throw new IllegalStateException("could not preload the LambdaForm trust host", error);
        }
    }

    private static void registerUnwrappedDefinitionProbe() {
        String libraryPath = System.getProperty(MUTATING_JVMTI_AGENT_PROPERTY);
        if (libraryPath == null) {
            throw new IllegalStateException("the trusted native test agent path is missing");
        }
        System.load(libraryPath);
        nativeRegisterUnwrappedDefinitionProbe();
    }

    private static native void nativeRegisterUnwrappedDefinitionProbe();

    private static void runStartupJniDefinitionProbe() {
        String helperPath = System.getProperty(STARTUP_JNI_HELPER_PROPERTY);
        if (helperPath == null) return;
        try (InputStream input = RuntimeDefinitionAdmissionTransformingTestAgent.class
                .getResourceAsStream("GateStartupJniFixture.class")) {
            if (input == null) throw new IllegalStateException("startup JNI class fixture is missing");
            System.load(helperPath);
            ClassLoader loader = new ClassLoader(
                    RuntimeDefinitionAdmissionTransformingTestAgent.class.getClassLoader()) {};
            Class<?> defined = nativeDefineClassWithNullName(loader, input.readAllBytes());
            if (defined == null || !"dev.rsfabric.frontend.observer.GateStartupJniFixture".equals(
                    defined.getName())) {
                throw new IllegalStateException("startup JNI DefineClass(name=NULL) returned the wrong class");
            }
            System.out.println("RS_FABRIC_EARLY_JNI_DEFINECLASS_OK name=" + defined.getName());
        } catch (IOException | LinkageError | RuntimeException failure) {
            throw new IllegalStateException("JNI class-definition table was not ready before Java premain", failure);
        }
    }

    private static native Class<?> nativeDefineClassWithNullName(ClassLoader loader, byte[] classBytes);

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
