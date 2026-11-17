package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.rsfabric.bridge.M3RuntimeProfileAdmission;
import java.util.List;
import org.junit.jupiter.api.Test;

final class M3RustTimeTransformAdmissionTest {
    private static final String CLASS_NAME = "net/minecraft/class_3218";
    private static final String LOADER_CLASS = "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String MIXIN = "dev.rsfabric.frontend.mixin.ServerWorldTimeAuthorityMixin";
    private static final String METHOD =
            "handler$zia000$rs_fabric_frontend_probe$rsfabric$applyRustOwnedWorldTime";
    private static final String DESCRIPTOR =
            "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";

    @Test
    void producesTheStableSemanticEvidenceForTheExactObservedTimeMixin() {
        assertEquals(
                "abb53ac3b24cb8fffc3cf091bea2f1c0149b54f5fc7fcd0ba5f6892fb02ab9c0",
                M3RustTimeTransformAdmission.evidenceFor(
                        CLASS_NAME,
                        LOADER_CLASS,
                        true,
                        61,
                        List.of(new MixinMergedMethodReader.ObservedMethod(METHOD, DESCRIPTOR, MIXIN)),
                        false,
                        0,
                        0));
    }

    @Test
    void rejectsRuntimeTransformEvidenceWhenAnyTargetIdentityOrObservationIsIncomplete() {
        var method = new MixinMergedMethodReader.ObservedMethod(METHOD, DESCRIPTOR, MIXIN);

        assertNull(evidence("net/minecraft/class_3219", LOADER_CLASS, true, 61, List.of(method), false, 0, 0));
        assertNull(evidence(CLASS_NAME, "foreign.Loader", true, 61, List.of(method), false, 0, 0));
        assertNull(evidence(CLASS_NAME, LOADER_CLASS, false, 61, List.of(method), false, 0, 0));
        assertNull(evidence(CLASS_NAME, LOADER_CLASS, true, 60, List.of(method), false, 0, 0));
        assertNull(evidence(CLASS_NAME, LOADER_CLASS, true, 61, List.of(method), true, 0, 0));
        assertNull(evidence(CLASS_NAME, LOADER_CLASS, true, 61, List.of(method), false, 1, 0));
        assertNull(evidence(CLASS_NAME, LOADER_CLASS, true, 61, List.of(method), false, 0, 1));
        assertNull(evidence(
                CLASS_NAME,
                LOADER_CLASS,
                true,
                61,
                List.of(method, method),
                false,
                0,
                0));
        assertNull(evidence(
                CLASS_NAME,
                LOADER_CLASS,
                true,
                61,
                List.of(new MixinMergedMethodReader.ObservedMethod(METHOD, DESCRIPTOR, "foreign.Mixin")),
                false,
                0,
                0));
    }

    private static String evidence(
            String className,
            String loaderClass,
            boolean initialDefinition,
            int classFileMajorVersion,
            List<MixinMergedMethodReader.ObservedMethod> observedMethods,
            boolean parseFailed,
            int omittedMethodCount,
            int invalidOwnerCount) {
        return M3RustTimeTransformAdmission.evidenceFor(
                className,
                loaderClass,
                initialDefinition,
                classFileMajorVersion,
                observedMethods,
                parseFailed,
                omittedMethodCount,
                invalidOwnerCount);
    }
}
