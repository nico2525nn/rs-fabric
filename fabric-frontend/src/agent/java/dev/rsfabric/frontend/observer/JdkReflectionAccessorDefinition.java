package dev.rsfabric.frontend.observer;

import java.util.HashSet;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Structural validation for the named accessors emitted by the pinned JDK 17 reflection generator. */
final class JdkReflectionAccessorDefinition {
    private static final String GENERATED_PREFIX = "jdk/internal/reflect/Generated";
    private static final String CONSTRUCTOR_PREFIX = GENERATED_PREFIX + "ConstructorAccessor";
    private static final String METHOD_PREFIX = GENERATED_PREFIX + "MethodAccessor";
    private static final String SERIALIZATION_CONSTRUCTOR_PREFIX =
            GENERATED_PREFIX + "SerializationConstructorAccessor";
    private static final String ACCESSOR_DESCRIPTOR = "([Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String INVOKER_DESCRIPTOR = "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;";

    private JdkReflectionAccessorDefinition() {}

    static void warmup() {
        warmupShape(
                "jdk/internal/reflect/GeneratedConstructorAccessor1",
                "jdk/internal/reflect/ConstructorAccessorImpl",
                "newInstance",
                ACCESSOR_DESCRIPTOR);
        warmupShape(
                "jdk/internal/reflect/GeneratedMethodAccessor1",
                "jdk/internal/reflect/MethodAccessorImpl",
                "invoke",
                INVOKER_DESCRIPTOR);
        warmupShape(
                "jdk/internal/reflect/GeneratedSerializationConstructorAccessor1",
                "jdk/internal/reflect/SerializationConstructorAccessorImpl",
                "newInstance",
                ACCESSOR_DESCRIPTOR);
    }

    private static void warmupShape(
            String internalName, String superName, String methodName, String methodDescriptor) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V1_5, Opcodes.ACC_PUBLIC, internalName, null, superName, new String[0]);
        MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();
        MethodVisitor accessor = writer.visitMethod(Opcodes.ACC_PUBLIC, methodName, methodDescriptor, null, null);
        accessor.visitCode();
        accessor.visitInsn(Opcodes.ACONST_NULL);
        accessor.visitInsn(Opcodes.ARETURN);
        accessor.visitMaxs(1, 3);
        accessor.visitEnd();
        writer.visitEnd();
        if (!hasGeneratedShape(internalName, writer.toByteArray())) {
            throw new IllegalStateException("JDK reflection accessor verifier failed its warmup shape");
        }
    }

    static boolean isGeneratedName(String internalName) {
        return generatedKind(internalName) != null;
    }

    static boolean hasGeneratedShape(String internalName, byte[] classBytes) {
        String kind = generatedKind(internalName);
        if (kind == null || classBytes == null || classBytes.length < 64 || classBytes.length > 65_535) {
            return false;
        }

        String expectedSuper = switch (kind) {
            case "constructor" -> "jdk/internal/reflect/ConstructorAccessorImpl";
            case "method" -> "jdk/internal/reflect/MethodAccessorImpl";
            case "serialization-constructor" -> "jdk/internal/reflect/SerializationConstructorAccessorImpl";
            default -> throw new IllegalStateException("unknown JDK accessor kind: " + kind);
        };
        String expectedMethod = kind.equals("method") ? "invoke" : "newInstance";
        String expectedDescriptor = kind.equals("method") ? INVOKER_DESCRIPTOR : ACCESSOR_DESCRIPTOR;
        Shape shape = new Shape(internalName, expectedSuper, expectedMethod, expectedDescriptor);
        try {
            new ClassReader(classBytes).accept(shape, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return shape.isValid();
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static String generatedKind(String internalName) {
        if (internalName == null) {
            return null;
        }
        String prefix;
        String kind;
        if (internalName.startsWith(SERIALIZATION_CONSTRUCTOR_PREFIX)) {
            prefix = SERIALIZATION_CONSTRUCTOR_PREFIX;
            kind = "serialization-constructor";
        } else if (internalName.startsWith(CONSTRUCTOR_PREFIX)) {
            prefix = CONSTRUCTOR_PREFIX;
            kind = "constructor";
        } else if (internalName.startsWith(METHOD_PREFIX)) {
            prefix = METHOD_PREFIX;
            kind = "method";
        } else {
            return null;
        }
        if (internalName.length() == prefix.length() || internalName.charAt(prefix.length()) < '1'
                || internalName.charAt(prefix.length()) > '9') {
            return null;
        }
        for (int index = prefix.length(); index < internalName.length(); ++index) {
            char digit = internalName.charAt(index);
            if (digit < '0' || digit > '9') {
                return null;
            }
        }
        return kind;
    }

    private static final class Shape extends ClassVisitor {
        private final String expectedName;
        private final String expectedSuper;
        private final String expectedMethod;
        private final String expectedMethodDescriptor;
        private final Set<String> methods = new HashSet<>();
        private boolean valid = true;
        private int classCount;

        Shape(String expectedName, String expectedSuper, String expectedMethod, String expectedMethodDescriptor) {
            super(Opcodes.ASM9);
            this.expectedName = expectedName;
            this.expectedSuper = expectedSuper;
            this.expectedMethod = expectedMethod;
            this.expectedMethodDescriptor = expectedMethodDescriptor;
        }

        boolean isValid() {
            return valid && classCount == 1
                    && methods.equals(Set.of("<init>()V", expectedMethod + expectedMethodDescriptor));
        }

        @Override
        public void visit(
                int version, int access, String name, String signature, String superName, String[] interfaces) {
            ++classCount;
            valid &= version == Opcodes.V1_5
                    && access == Opcodes.ACC_PUBLIC
                    && expectedName.equals(name)
                    && signature == null
                    && expectedSuper.equals(superName)
                    && interfaces != null
                    && interfaces.length == 0;
        }

        @Override
        public FieldVisitor visitField(
                int access, String name, String descriptor, String signature, Object value) {
            valid = false;
            return null;
        }

        @Override
        public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
            String method = name + descriptor;
            boolean expected = (method.equals("<init>()V")
                            || method.equals(expectedMethod + expectedMethodDescriptor))
                    && methods.add(method);
            valid &= expected && access == Opcodes.ACC_PUBLIC && signature == null;
            if (!expected) {
                return null;
            }
            return new MethodVisitor(Opcodes.ASM9) {
                private boolean hasCode;

                @Override
                public void visitCode() {
                    hasCode = true;
                }

                @Override
                public void visitEnd() {
                    valid &= hasCode;
                }
            };
        }

        @Override
        public void visitSource(String source, String debug) {
            valid = false;
        }

        @Override
        public void visitOuterClass(String owner, String name, String descriptor) {
            valid = false;
        }

        @Override
        public void visitAttribute(org.objectweb.asm.Attribute attribute) {
            valid = false;
        }

        @Override
        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            valid = false;
            return null;
        }

        @Override
        public void visitNestHost(String nestHost) {
            valid = false;
        }

        @Override
        public void visitNestMember(String nestMember) {
            valid = false;
        }

        @Override
        public void visitPermittedSubclass(String permittedSubclass) {
            valid = false;
        }
    }
}
