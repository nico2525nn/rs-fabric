package dev.rsfabric.frontend.observer;

import dev.rsfabric.bridge.M3RuntimeProfileAdmission;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Latches the exact Rust time Mixin evidence observed in this server process. */
final class M3RustTimeTransformAdmission {
    private static final String TARGET_CLASS = "net/minecraft/class_3218";
    private static final String TARGET_LOADER = "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String TARGET_MIXIN = "dev.rsfabric.frontend.mixin.ServerWorldTimeAuthorityMixin";
    private static final String TARGET_METHOD_SUFFIX = "$rsfabric$applyRustOwnedWorldTime";
    private static final String TARGET_METHOD_DESCRIPTOR =
            "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";
    private static final AtomicBoolean targetClassObserved = new AtomicBoolean();

    private M3RustTimeTransformAdmission() {}

    static void resetForNewProcess() {
        targetClassObserved.set(false);
        M3RuntimeProfileAdmission.resetForNewProcess();
    }

    static String evidenceFor(
            String internalName,
            String loaderClass,
            boolean initialDefinition,
            int classFileMajorVersion,
            List<MixinMergedMethodReader.ObservedMethod> observedMethods,
            boolean parseFailed,
            int omittedMethodCount,
            int invalidOwnerCount) {
        if (!TARGET_CLASS.equals(internalName)
                || !TARGET_LOADER.equals(loaderClass)
                || !initialDefinition
                || classFileMajorVersion != 61
                || observedMethods == null
                || parseFailed
                || omittedMethodCount != 0
                || invalidOwnerCount != 0) {
            return null;
        }
        long matchingMethods = observedMethods.stream()
                .filter(method -> TARGET_MIXIN.equals(method.mixinClassName()))
                .filter(method -> method.name().startsWith("handler$"))
                .filter(method -> method.name().endsWith(TARGET_METHOD_SUFFIX))
                .filter(method -> TARGET_METHOD_DESCRIPTOR.equals(method.descriptor()))
                .count();
        return matchingMethods == 1 ? M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_SHA256 : null;
    }

    static void recordObservation(
            ClassObservation observation,
            boolean initialDefinition,
            MixinMergedMethodReader.Result result,
            boolean parseFailed,
            int reservedMethodCount) {
        if (!Boolean.getBoolean(M3RuntimeProfileAdmission.REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY)
                || !TARGET_CLASS.equals(observation.internalName())) {
            return;
        }
        String evidence = evidenceFor(
                observation.internalName(),
                observation.loaderClass(),
                initialDefinition,
                observation.classFileMajorVersion(),
                observation.observedMixinMethods(),
                parseFailed,
                result == null ? -1 : result.omittedMethodCount(),
                result == null ? -1 : result.invalidOwnerCount());
        boolean firstObservation = targetClassObserved.compareAndSet(false, true);
        boolean admitted = firstObservation && evidence != null && reservedMethodCount == result.methods().size();
        if (admitted) {
            System.setProperty(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY, evidence);
        } else {
            System.clearProperty(M3RuntimeProfileAdmission.TIME_TRANSFORM_EVIDENCE_PROPERTY);
        }
        System.err.printf(
                "RS_FABRIC_M3_RUST_TIME_TRANSFORM_ADMISSION state=%s class_sha256=%s semantic_evidence_sha256=%s observed_methods=%d%n",
                admitted ? "verified" : "java_fallback",
                observation.sha256(),
                admitted ? evidence : "none",
                observation.observedMixinMethods().size());
    }
}
