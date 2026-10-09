package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class MixinMethodProvenanceIndexTest {
    private static final String TARGET_CLASS = "test/Target";

    @TempDir
    Path temporaryDirectory;

    @Test
    void observesExactMergedHandlerMethodWithoutLoadingAnnotations() {
        ClassLoader loader = new ClassLoader() {};
        MixinMethodProvenanceIndex index = new MixinMethodProvenanceIndex(8);
        index.observe(loader, TARGET_CLASS, transformedTarget("run", "()V", "test.TrustedMixin"));

        assertEquals("test.TrustedMixin", index.owner(loader, TARGET_CLASS, "run", "()V"));
        assertNull(index.owner(loader, TARGET_CLASS, "run", "(I)V"));
        assertNull(index.owner(new ClassLoader() {}, TARGET_CLASS, "run", "()V"));
        assertNull(index.sourceOrigin(loader, TARGET_CLASS, "run", "()V"));
    }

    @Test
    void capturedProvenanceSurvivesMutationOfTheWorkingCache() throws IOException, ReflectiveOperationException {
        Path artifact = temporaryDirectory.resolve("mixin-source.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(artifact))) {
            output.putNextEntry(new JarEntry("test/TrustedMixin.class"));
            output.write(new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            output.closeEntry();
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[] {artifact.toUri().toURL()}, null)) {
            MixinMethodProvenanceIndex index = new MixinMethodProvenanceIndex(8);
            index.observe(loader, TARGET_CLASS, transformedTarget("run", "()V", "test.TrustedMixin"));

            assertEquals(
                    artifact.toRealPath(),
                    index.sourceOrigin(loader, TARGET_CLASS, "run", "()V"));
            assertEquals("test.TrustedMixin", index.trustedOwner(loader, TARGET_CLASS, "run", "()V"));
            assertEquals(
                    artifact.toRealPath(),
                    index.trustedSourceOrigin(loader, TARGET_CLASS, "run", "()V"));

            Field ownersField = MixinMethodProvenanceIndex.class.getDeclaredField("owners");
            ownersField.setAccessible(true);
            ((Map<?, ?>) ownersField.get(index)).clear();

            assertEquals("test.TrustedMixin", index.owner(loader, TARGET_CLASS, "run", "()V"));
            assertEquals(
                    "test.TrustedMixin",
                    index.trustedOwner(loader, TARGET_CLASS, "run", "()V"),
                    "clearing the mutable working cache must not erase captured handler provenance");
            assertEquals(
                    artifact.toRealPath(),
                    index.trustedSourceOrigin(loader, TARGET_CLASS, "run", "()V"));
            assertNull(index.sourceOrigin(new ClassLoader() {}, TARGET_CLASS, "run", "()V"));
        }
    }

    @Test
    void missingAndConflictingMergedOwnersFailClosed() {
        ClassLoader loader = new ClassLoader() {};
        MixinMethodProvenanceIndex missing = new MixinMethodProvenanceIndex(8);
        missing.observe(loader, TARGET_CLASS, transformedTarget("ordinary", "()V", null));
        assertNull(missing.owner(loader, TARGET_CLASS, "ordinary", "()V"));

        MixinMethodProvenanceIndex conflicting = new MixinMethodProvenanceIndex(8);
        conflicting.observe(loader, TARGET_CLASS, transformedTarget("run", "()V", "test.FirstMixin"));
        conflicting.observe(loader, TARGET_CLASS, transformedTarget("run", "()V", "test.SecondMixin"));
        assertEquals(
                "<conflicting MixinMerged owners>",
                conflicting.owner(loader, TARGET_CLASS, "run", "()V"));
    }

    @Test
    void handlerInventoryIsBounded() {
        ClassLoader loader = new ClassLoader() {};
        MixinMethodProvenanceIndex bounded = new MixinMethodProvenanceIndex(1);
        assertThrows(
                IllegalStateException.class,
                () -> bounded.observe(loader, TARGET_CLASS, transformedTarget(
                        new String[] {"first", "second"}, "()V", "test.Mixin")));
    }

    private static byte[] transformedTarget(String methodName, String descriptor, String mixinOwner) {
        return transformedTarget(new String[] {methodName}, descriptor, mixinOwner);
    }

    private static byte[] transformedTarget(String[] methodNames, String descriptor, String mixinOwner) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, TARGET_CLASS, null, "java/lang/Object", null);
        for (String methodName : methodNames) {
            MethodVisitor method = writer.visitMethod(
                    Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, methodName, descriptor, null, null);
            if (mixinOwner != null) {
                AnnotationVisitor annotation = method.visitAnnotation(
                        "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;", true);
                annotation.visit("mixin", mixinOwner);
                annotation.visitEnd();
            }
            method.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }
}
