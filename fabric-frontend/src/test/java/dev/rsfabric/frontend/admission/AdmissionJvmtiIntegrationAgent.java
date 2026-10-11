package dev.rsfabric.frontend.admission;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;

/** Blocks one real ClassLoader definition inside the instrumented JVM sink. */
public final class AdmissionJvmtiIntegrationAgent {
    private static final String BLOCKED_CLASS =
            "dev/rsfabric/frontend/admission/fixture/AdmittedDefinition";

    private AdmissionJvmtiIntegrationAgent() {}

    public static void premain(String ignored, Instrumentation instrumentation) {
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(
                    Module module,
                    ClassLoader loader,
                    String className,
                    Class<?> classBeingRedefined,
                    ProtectionDomain protectionDomain,
                    byte[] classfileBuffer) {
                if (classBeingRedefined == null && BLOCKED_CLASS.equals(className)) {
                    int waitResult = AdmissionJvmtiIntegrationTest.nativeBlockTransform();
                    if (waitResult != 0) {
                        AdmissionJvmtiIntegrationTest.recordTransformFailure(
                                new IllegalStateException("native transformer barrier failed: " + waitResult));
                        return null;
                    }
                    try {
                        AdmissionJvmtiIntegrationTest.defineNestedWhileDraining();
                    } catch (Throwable failure) {
                        AdmissionJvmtiIntegrationTest.recordTransformFailure(failure);
                    }
                }
                return null;
            }
        }, false);
    }
}
