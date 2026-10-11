package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class MixinMergedMethodReaderTest {
    private static final String MIXIN_MERGED_ANNOTATION =
            "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";

    @Test
    void readsOnlyMixinMergedMethodOwnersAndPreservesDescriptors() {
        byte[] bytes = classBytes(
                annotated("rsfabric$getState", "()J", "dev.example.StateMixin"),
                annotated("rsfabric$setState", "(J)V", "dev.example.StateMixin"),
                ordinary("unrelated", "()V"));

        MixinMergedMethodReader.Result result = MixinMergedMethodReader.read(bytes, 8);

        assertEquals(List.of(
                        new MixinMergedMethodReader.ObservedMethod(
                                "rsfabric$getState", "()J", "dev.example.StateMixin"),
                        new MixinMergedMethodReader.ObservedMethod(
                                "rsfabric$setState", "(J)V", "dev.example.StateMixin")),
                result.methods());
        assertEquals(0, result.omittedMethodCount());
    }

    @Test
    void failsClosedForMissingOrConflictingOwnerMetadata() {
        byte[] missing = classBytes(annotated("missing", "()V"));
        byte[] conflicting = classBytes(annotated(
                "conflict", "()V", "dev.example.FirstMixin", "dev.example.SecondMixin"));
        byte[] duplicatedElement = duplicateOwnerElementClassBytes();

        MixinMergedMethodReader.ObservedMethod missingOwner =
                MixinMergedMethodReader.read(missing, 8).methods().get(0);
        MixinMergedMethodReader.Result conflictingOwners = MixinMergedMethodReader.read(conflicting, 8);

        assertNull(missingOwner.mixinClassName());
        assertEquals(1, MixinMergedMethodReader.read(missing, 8).invalidOwnerCount());
        assertTrue(conflictingOwners.methods().stream()
                .allMatch(method -> method.mixinClassName() == null));
        assertEquals(1, conflictingOwners.invalidOwnerCount());
        assertNull(MixinMergedMethodReader.read(duplicatedElement, 8).methods().get(0).mixinClassName());
        assertEquals(1, MixinMergedMethodReader.read(duplicatedElement, 8).invalidOwnerCount());
    }

    @Test
    void boundsPerClassResultsAndReportsOmissions() {
        byte[] bytes = classBytes(
                annotated("first", "()V", "dev.example.Mixin"),
                annotated("second", "()V", "dev.example.Mixin"),
                annotated("third", "()V", "dev.example.Mixin"));

        MixinMergedMethodReader.Result result = MixinMergedMethodReader.read(bytes, 2);

        assertEquals(2, result.methods().size());
        assertEquals(1, result.omittedMethodCount());
    }

    @Test
    void boundsSerializedMethodFieldsAndFailsClosedForOversizedOwners() {
        String oversizedField = "x".repeat(2050);
        MixinMergedMethodReader.Result oversizedName = MixinMergedMethodReader.read(
                classBytes(annotated(oversizedField, "()V", "dev.example.Mixin")), 8);
        MixinMergedMethodReader.Result oversizedOwner = MixinMergedMethodReader.read(
                classBytes(annotated("run", "()V", oversizedField)), 8);

        assertTrue(oversizedName.methods().isEmpty());
        assertEquals(1, oversizedName.omittedMethodCount());
        assertEquals(1, oversizedOwner.methods().size());
        assertNull(oversizedOwner.methods().get(0).mixinClassName());
        assertEquals(1, oversizedOwner.invalidOwnerCount());
    }

    @Test
    void skipsBytesWithoutMixinMergeMetadata() {
        byte[] bytes = classBytes(ordinary("ordinary", "()V"));

        MixinMergedMethodReader.Result result = MixinMergedMethodReader.read(bytes, 1);

        assertTrue(result.methods().isEmpty());
        assertEquals(0, result.omittedMethodCount());
        assertFalse(new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)
                .contains(MIXIN_MERGED_ANNOTATION));
    }

    @Test
    void malformedMixinMetadataIsReportedWithoutBreakingClassDefinition() {
        byte[] malformedBytes = MIXIN_MERGED_ANNOTATION.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), "sample/Probe", "probe", 8);

        assertNull(transformer.transform(
                null, getClass().getClassLoader(), "sample/Malformed", null, null, malformedBytes));

        String report = transformer.reportJson();
        assertTrue(report.contains("\"schemaVersion\":1"));
        assertTrue(report.contains("\"mixinMethodParseFailureCount\":1"));
        assertTrue(report.contains("\"invalidObservedMixinOwnerCount\":0"));
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":false"));
        assertTrue(report.contains("\"observedMixinMethods\":[]"));
    }

    private static byte[] classBytes(Method... methods) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                "sample/Target", null, "java/lang/Object", null);
        for (Method method : methods) {
            MethodVisitor visitor = writer.visitMethod(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                    method.name(), method.descriptor(), null, null);
            if (method.annotated()) {
                if (method.owners().isEmpty()) {
                    visitor.visitAnnotation(MIXIN_MERGED_ANNOTATION, true).visitEnd();
                } else {
                    for (String owner : method.owners()) {
                        AnnotationVisitor annotation = visitor.visitAnnotation(MIXIN_MERGED_ANNOTATION, true);
                        annotation.visit("mixin", owner);
                        annotation.visitEnd();
                    }
                }
            }
            visitor.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] duplicateOwnerElementClassBytes() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                "sample/DuplicateOwnerElement", null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "()V", null, null);
        AnnotationVisitor annotation = method.visitAnnotation(MIXIN_MERGED_ANNOTATION, true);
        annotation.visit("mixin", "dev.example.Mixin");
        annotation.visit("mixin", "dev.example.Mixin");
        annotation.visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static Method annotated(String name, String descriptor, String... owners) {
        return new Method(name, descriptor, List.of(owners), true);
    }

    private static Method ordinary(String name, String descriptor) {
        return new Method(name, descriptor, List.of(), false);
    }

    private record Method(String name, String descriptor, List<String> owners, boolean annotated) {}
}
