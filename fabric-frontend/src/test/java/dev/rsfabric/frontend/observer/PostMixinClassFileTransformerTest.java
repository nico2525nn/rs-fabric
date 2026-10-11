package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class PostMixinClassFileTransformerTest {
    private static final String TARGET_CLASS = "sample/Target";
    private static final String MIXIN_OWNER = "sample.TestMixin";

    @Test
    void recordsMethodProvenanceWithoutTransformingBytesAndKeepsLoaderObservationsSeparate() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 8);
        ClassLoader firstLoader = new ClassLoader() {};
        ClassLoader secondLoader = new ClassLoader() {};
        byte[] transformedClassBytes = transformedTargetBytes();

        assertNull(transformer.transform(
                null, firstLoader, TARGET_CLASS, null, null, transformedClassBytes));
        assertNull(transformer.transform(
                null, secondLoader, TARGET_CLASS, null, null, transformedClassBytes));

        String report = transformer.reportJson();
        assertTrue(report.contains("\"schemaVersion\":1"));
        assertTrue(report.contains("\"capturedClassCount\":2"));
        assertTrue(report.contains("\"observedMixinMethodCount\":2"));
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":true"));
        assertEquals(2, occurrences(report, "\"observedMixinMethods\":"));
        assertEquals(2, occurrences(report, "\"observedMixinClassName\":\"" + MIXIN_OWNER + "\""));
        Matcher loaderIds = Pattern.compile("\\\"loaderId\\\":\\\"([^\\\"]+)\\\"").matcher(report);
        Set<String> distinctLoaderIds = new HashSet<>();
        while (loaderIds.find()) {
            distinctLoaderIds.add(loaderIds.group(1));
        }
        assertEquals(2, distinctLoaderIds.size());
    }

    @Test
    void preservesTheIncludeFilterAndReportsAnEmptyCompleteObservation() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 8);

        assertNull(transformer.transform(
                null, getClass().getClassLoader(), "outside/Target", null, null, transformedTargetBytes()));

        String report = transformer.reportJson();
        assertTrue(report.contains("\"capturedClassCount\":0"));
        assertTrue(report.contains("\"observedMixinMethodCount\":0"));
        assertFalse(report.contains("sample.TestMixin"));
    }

    private static byte[] transformedTargetBytes() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                TARGET_CLASS, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL,
                "probe", "Ljava/lang/String;", null, "probe-marker").visitEnd();
        MethodVisitor method = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "()V", null, null);
        AnnotationVisitor annotation = method.visitAnnotation(
                "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", true);
        annotation.visit("mixin", MIXIN_OWNER);
        annotation.visitEnd();
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static int occurrences(String text, String searched) {
        int occurrences = 0;
        int index = 0;
        while ((index = text.indexOf(searched, index)) >= 0) {
            occurrences++;
            index += searched.length();
        }
        return occurrences;
    }
}
