package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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
        assertEquals(2, occurrences(report, "\"internalName\":\"" + TARGET_CLASS + "\""));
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

    @Test
    void reportsClassObservationOverflowInsteadOfClaimingCompleteness() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 1);
        byte[] classBytes = transformedTargetBytes();

        transformer.transform(null, getClass().getClassLoader(), TARGET_CLASS, null, null, classBytes);
        transformer.transform(null, getClass().getClassLoader(), TARGET_CLASS, null, null, classBytes);

        String report = transformer.reportJson();
        assertTrue(report.contains("\"capturedClassCount\":1"));
        assertTrue(report.contains("\"inFlightClassObservationCount\":0"));
        assertTrue(report.contains("\"droppedClassCount\":1"));
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":false"));
    }

    @Test
    void reportsGlobalMixinMethodOverflowAndKeepsCountsBounded() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 32);
        byte[] classBytes = classBytesWithAnnotatedMethods(4096);

        for (int index = 0; index < 17; index++) {
            transformer.transform(null, getClass().getClassLoader(), TARGET_CLASS, null, null, classBytes);
        }

        String report = transformer.reportJson();
        assertTrue(report.contains("\"capturedClassCount\":17"));
        assertTrue(report.contains("\"observedMixinMethodCount\":65536"));
        assertTrue(report.contains("\"droppedObservedMixinMethodCount\":4096"));
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":false"));
    }

    @Test
    void boundsCumulativeSerializedClassMetadata() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 256);
        String longClassName = "sample/" + "x".repeat(60_000);
        byte[] classBytes = transformedTargetBytes();

        for (int index = 0; index < 140; index++) {
            transformer.transform(null, getClass().getClassLoader(), longClassName, null, null, classBytes);
        }

        String report = transformer.reportJson();
        long serializedBudget = reportLong(report, "maximumClassObservationJsonUtf8Bytes");
        long reportBudget = reportLong(report, "maximumReportJsonUtf8Bytes");
        long reservedBytes = reportLong(report, "reservedClassObservationJsonUtf8Bytes");
        int serializedReportBytes = report.getBytes(StandardCharsets.UTF_8).length;
        assertEquals(8L * 1024 * 1024, serializedBudget);
        assertTrue(reservedBytes <= serializedBudget, report);
        assertTrue(serializedReportBytes <= reportBudget,
                "report UTF-8 bytes=" + serializedReportBytes);
        assertTrue(reportLong(report, "droppedClassCount") > 0, report);
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":false"));
    }

    @Test
    void skipsOversizedClassInputWithoutRetainingIt() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 4);

        transformer.transform(
                null,
                getClass().getClassLoader(),
                TARGET_CLASS,
                null,
                null,
                new byte[8 * 1024 * 1024 + 1]);

        String report = transformer.reportJson();
        assertTrue(report.contains("\"capturedClassCount\":0"));
        assertTrue(report.contains("\"droppedClassCount\":1"));
        assertTrue(report.contains("\"oversizedClassFileCount\":1"));
        assertTrue(report.contains("\"observedClassFileBytesTotal\":0"));
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":false"));
    }

    @Test
    void failsClosedWhenDeeplyNestedMixinAnnotationValuesOverflowTheParserStack() throws Exception {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 4);

        assertDoesNotThrow(() -> transformer.transform(
                null,
                getClass().getClassLoader(),
                TARGET_CLASS,
                null,
                null,
                deeplyNestedAnnotationBytes(100_000)));

        String report = transformer.reportJson();
        assertEquals(1, reportLong(report, "capturedClassCount"));
        assertEquals(1, reportLong(report, "mixinMethodParseFailureCount"));
        assertFalse(report.contains("\"mixinMethodObservationsComplete\":true"));
    }

    @Test
    void failsClosedAfterTheCumulativeClassInputProcessingBudgetIsExhausted() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 32);
        byte[] classBytes = new byte[8 * 1024 * 1024];

        for (int index = 0; index < 17; index++) {
            assertNull(transformer.transform(
                    null, getClass().getClassLoader(), TARGET_CLASS, null, null, classBytes));
        }

        String report = transformer.reportJson();
        assertEquals(16, reportLong(report, "capturedClassCount"));
        assertEquals(128L * 1024 * 1024, reportLong(report, "observedClassFileBytesTotal"));
        assertEquals(1, reportLong(report, "classFileProcessingBudgetExceededCount"));
        assertEquals(1, reportLong(report, "droppedClassCount"));
        assertFalse(report.contains("\"mixinMethodObservationsComplete\":true"));
    }

    @Test
    void marksMissingMixinOwnerAsIncompleteObservation() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"), TARGET_CLASS, "probe-marker", 8);
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                TARGET_CLASS, null, "java/lang/Object", null);
        MethodVisitor method = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "run", "()V", null, null);
        method.visitAnnotation("Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", true).visitEnd();
        method.visitEnd();
        writer.visitEnd();

        assertNull(transformer.transform(
                null, getClass().getClassLoader(), TARGET_CLASS, null, null, writer.toByteArray()));

        String report = transformer.reportJson();
        assertTrue(report.contains("\"invalidObservedMixinOwnerCount\":1"));
        assertTrue(report.contains("\"mixinMethodObservationsComplete\":false"));
    }

    @Test
    void reportsOneConsistentSnapshotWhileMixinMethodsAreReservedButUncommitted() throws Exception {
        CountDownLatch methodsReserved = new CountDownLatch(1);
        CountDownLatch allowClassObservationToFinish = new CountDownLatch(1);
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"),
                TARGET_CLASS,
                "probe-marker",
                8,
                () -> {
                    methodsReserved.countDown();
                    try {
                        if (!allowClassObservationToFinish.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("test did not release the in-flight observation");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("in-flight observation was interrupted", interrupted);
                    }
                });
        AtomicReference<Throwable> transformFailure = new AtomicReference<>();
        Thread transformThread = new Thread(() -> {
            try {
                assertNull(transformer.transform(
                        null,
                        getClass().getClassLoader(),
                        TARGET_CLASS,
                        null,
                        null,
                        transformedTargetBytes()));
            } catch (Throwable failure) {
                transformFailure.set(failure);
            }
        }, "test-post-mixin-observation");

        transformThread.start();
        String inFlightReport;
        try {
            assertTrue(methodsReserved.await(5, TimeUnit.SECONDS), "transform should reserve method capacity");
            inFlightReport = transformer.reportJson();
        } finally {
            allowClassObservationToFinish.countDown();
        }
        transformThread.join(5000);

        assertFalse(transformThread.isAlive(), "transform should finish after the test releases it");
        assertNull(transformFailure.get(), "transform should remain a passive observation");
        assertTrue(inFlightReport.contains("\"capturedClassCount\":0"));
        assertTrue(inFlightReport.contains("\"inFlightClassObservationCount\":1"));
        assertTrue(inFlightReport.contains("\"observedMixinMethodCount\":0"));
        assertTrue(inFlightReport.contains("\"mixinMethodObservationsComplete\":false"));

        String completedReport = transformer.reportJson();
        assertTrue(completedReport.contains("\"capturedClassCount\":1"));
        assertTrue(completedReport.contains("\"inFlightClassObservationCount\":0"));
        assertTrue(completedReport.contains("\"observedMixinMethodCount\":1"));
        assertTrue(completedReport.contains("\"mixinMethodObservationsComplete\":true"));
    }

    @Test
    void accountsForFatalErrorsAfterReservationsAndRethrowsThem() {
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                List.of("sample/"),
                TARGET_CLASS,
                "probe-marker",
                8,
                () -> {
                    throw new AssertionError("injected failure after method reservation");
                });

        assertThrows(AssertionError.class, () -> transformer.transform(
                null,
                getClass().getClassLoader(),
                TARGET_CLASS,
                null,
                null,
                transformedTargetBytes()));

        String report = transformer.reportJson();
        assertEquals(0, reportLong(report, "capturedClassCount"));
        assertEquals(0, reportLong(report, "inFlightClassObservationCount"));
        assertEquals(1, reportLong(report, "droppedClassCount"));
        assertEquals(1, reportLong(report, "droppedObservedMixinMethodCount"));
        assertEquals(0, reportLong(report, "observedMixinMethodCount"));
        assertEquals(0, reportLong(report, "reservedClassObservationJsonUtf8Bytes"));
        assertFalse(report.contains("\"mixinMethodObservationsComplete\":true"));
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

    private static byte[] classBytesWithAnnotatedMethods(int methodCount) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                TARGET_CLASS, null, "java/lang/Object", null);
        for (int index = 0; index < methodCount; index++) {
            MethodVisitor method = writer.visitMethod(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT,
                    "mixin$" + index,
                    "()V",
                    null,
                    null);
            AnnotationVisitor annotation = method.visitAnnotation(
                    "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", true);
            annotation.visit("mixin", MIXIN_OWNER);
            annotation.visitEnd();
            method.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] deeplyNestedAnnotationBytes(int depth) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(12 * depth + 256);
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(0xCAFEBABE);
            output.writeShort(0);
            output.writeShort(61);
            output.writeShort(11);
            writeUtf8(output, "sample/Target"); // #1
            output.writeByte(7);
            output.writeShort(1); // #2: this class
            writeUtf8(output, "java/lang/Object"); // #3
            output.writeByte(7);
            output.writeShort(3); // #4: super class
            writeUtf8(output, "run"); // #5
            writeUtf8(output, "()V"); // #6
            writeUtf8(output, "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;"); // #7
            writeUtf8(output, "mixin"); // #8
            writeUtf8(output, MIXIN_OWNER); // #9
            writeUtf8(output, "RuntimeVisibleAnnotations"); // #10
            output.writeShort(0x0401); // public abstract class
            output.writeShort(2);
            output.writeShort(4);
            output.writeShort(0); // interfaces
            output.writeShort(0); // fields
            output.writeShort(1); // methods
            output.writeShort(0x0401); // public abstract method
            output.writeShort(5);
            output.writeShort(6);
            output.writeShort(1); // method attributes
            output.writeShort(10);
            output.writeInt(11 + 3 * depth);
            output.writeShort(1); // annotations
            output.writeShort(7);
            output.writeShort(1); // element-value pairs
            output.writeShort(8);
            for (int index = 0; index < depth; index++) {
                output.writeByte('[');
                output.writeShort(1);
            }
            output.writeByte('s');
            output.writeShort(9);
            output.writeShort(0); // class attributes
        }
        return bytes.toByteArray();
    }

    private static void writeUtf8(DataOutputStream output, String value) throws IOException {
        output.writeByte(1);
        output.writeUTF(value);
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

    private static long reportLong(String report, String fieldName) {
        Matcher value = Pattern.compile("\\\"" + Pattern.quote(fieldName) + "\\\":([0-9]+)")
                .matcher(report);
        assertTrue(value.find(), "report is missing numeric field " + fieldName);
        return Long.parseLong(value.group(1));
    }
}
