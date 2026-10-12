package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Creates an intermediary-named class so Fabric Loader's live dev remapper must rewrite it. */
public final class NestedModRemapWitnessGenerator {
    private static final String WITNESS_INTERNAL_NAME = "dev/rsfabric/nestedprobe/RemapWitness";

    private NestedModRemapWitnessGenerator() {}

    public static void main(String[] arguments) throws IOException, NoSuchAlgorithmException {
        if (arguments.length != 1) {
            throw new IllegalArgumentException("expected the generated witness output directory");
        }
        Path outputRoot = Path.of(arguments[0]).toAbsolutePath().normalize();
        Path classFile = outputRoot.resolve(WITNESS_INTERNAL_NAME + ".class");
        Path digestFile = outputRoot.resolve("META-INF/rs-fabric-nested-probe-input-sha256.txt");
        Files.createDirectories(classFile.getParent());
        Files.createDirectories(digestFile.getParent());

        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER,
                WITNESS_INTERNAL_NAME, null, "java/lang/Object", null);
        MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PRIVATE, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();
        MethodVisitor identity = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "identity", "(Lnet/minecraft/class_3176;)Lnet/minecraft/class_3176;", null, null);
        identity.visitCode();
        identity.visitVarInsn(Opcodes.ALOAD, 0);
        identity.visitInsn(Opcodes.ARETURN);
        identity.visitMaxs(1, 1);
        identity.visitEnd();
        writer.visitEnd();

        byte[] classBytes = writer.toByteArray();
        Files.write(classFile, classBytes);
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(classBytes);
        Files.writeString(digestFile, HexFormat.of().formatHex(digest) + "\n", StandardCharsets.US_ASCII);
    }
}
