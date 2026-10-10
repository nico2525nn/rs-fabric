package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.StackWalker.StackFrame;
import java.net.URI;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Set;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Exact compatibility boundary for the pinned MixinExtras 0.5.5 LocalRef generator. */
final class MixinExtrasLocalRefDefinition {
    private static final String GENERATED_PACKAGE =
            "com/llamalad7/mixinextras/sugar/impl/ref/generated/";
    private static final String GENERATED_DUMMY =
            "com.llamalad7.mixinextras.sugar.impl.ref.generated.GeneratedImplDummy";
    private static final String[] GENERATED_TYPES = {
        "LocalRef", "LocalBooleanRef", "LocalByteRef", "LocalCharRef", "LocalDoubleRef", "LocalFloatRef",
        "LocalIntRef", "LocalLongRef", "LocalShortRef"
    };
    private static final String[] PINNED_ENTRIES = {
        "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy.class",
        "com/llamalad7/mixinextras/utils/ClassGenUtils.class",
        "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator.class",
        "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefUtils.class",
        "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefRuntime.class",
        "com/llamalad7/mixinextras/sugar/impl/LocalSugarApplicator.class",
        "com/llamalad7/mixinextras/sugar/impl/SugarInjector.class",
        "com/llamalad7/mixinextras/sugar/impl/SugarWrapperImpl.class",
        "com/llamalad7/mixinextras/wrapper/InjectorWrapperImpl.class",
        "com/llamalad7/mixinextras/wrapper/WrapperInjectionInfo.class",
        "com/llamalad7/mixinextras/injector/LateInjectionApplicatorExtension.class",
    };
    private static final String[] PINNED_SHA256 = {
        "5ca5e16a338dfa1eadb17b8a593e47661627edce17234476465b995e196a21a9",
        "dcb95243deb993d2e5dcf6f9431135e0c6ce508e29bbd5768009471b3f1fb76d",
        "ce376967f40f886741d5e45219a7de66ec39c170b1fdaaf14f990a36fdb422ec",
        "5b9952c02d1a1e2560b5ab39230e6f1b23f281932e3402adcf18f4e2c0239d0f",
        "792498e070f9abb4fb2500ced19640025ee337c0d9f69dc6af3a5024c5706a46",
        "3bc2abbe332285ee93373e7f47588437e8da0bb03416a1c5a6c428458acc612b",
        "dd0ecdbcac845a615e3f625fcfce66eb059f56d97be20aa71f6830855448302d",
        "16852bcefa803d96767c000b9012ba20c8f13a4a44181a141651c4e1cf47de31",
        "06ab7d4ed636f65072e586eede050c34a64105fbb9762dc8ed613168cd0a643e",
        "9070d74fdd1cffff91d1560441284e076bd7bdca9a1a4625b37f142139221291",
        "1f4d0b9963d0e3c9e9faa362e7e6bea61cb706952b36455db83f0a0f0d2ffc17",
    };
    private static final String[][] CALL_CHAIN = {
        {"com.llamalad7.mixinextras.utils.ClassGenUtils", "lambda$static$1",
            "(Ljava/lang/reflect/Method;Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V"},
        {"com.llamalad7.mixinextras.utils.ClassGenUtils", "defineClass",
            "(Lorg/objectweb/asm/tree/ClassNode;Ljava/lang/invoke/MethodHandles$Lookup;)V"},
        {"com.llamalad7.mixinextras.sugar.impl.ref.LocalRefClassGenerator", "getForType",
            "(Lorg/objectweb/asm/Type;)Ljava/lang/String;"},
        {"com.llamalad7.mixinextras.sugar.impl.LocalSugarApplicator", "initAndLoadLocalRef",
            "(Lorg/spongepowered/asm/mixin/injection/struct/Target;"
                + "Lorg/spongepowered/asm/mixin/injection/struct/InjectionNodes$InjectionNode;"
                + "ILcom/llamalad7/mixinextras/injector/StackExtension;)V"},
        {"com.llamalad7.mixinextras.sugar.impl.LocalSugarApplicator", "inject",
            "(Lorg/spongepowered/asm/mixin/injection/struct/Target;"
                + "Lorg/spongepowered/asm/mixin/injection/struct/InjectionNodes$InjectionNode;"
                + "Lcom/llamalad7/mixinextras/injector/StackExtension;)V"},
        {"com.llamalad7.mixinextras.sugar.impl.SugarInjector", "transformHandlerCalls", "(Ljava/util/Map;)V"},
        {"com.llamalad7.mixinextras.sugar.impl.SugarWrapperImpl", "granularInject",
            "(Lcom/llamalad7/mixinextras/wrapper/InjectorWrapperImpl$HandlerCallCallback;)V"},
        {"com.llamalad7.mixinextras.wrapper.InjectorWrapperImpl", "doInject", "()V"},
        {"com.llamalad7.mixinextras.wrapper.WrapperInjectionInfo", "lateInject", "()V"},
        {"com.llamalad7.mixinextras.injector.LateInjectionApplicatorExtension", "postApply",
            "(Lorg/spongepowered/asm/mixin/transformer/ext/ITargetClassContext;)V"},
    };
    private static final Set<String> LOCAL_REF_INTERFACES = Set.of(
            "com/llamalad7/mixinextras/sugar/ref/LocalRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalBooleanRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalByteRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalCharRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalDoubleRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalFloatRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalIntRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalLongRef",
            "com/llamalad7/mixinextras/sugar/ref/LocalShortRef");

    private MixinExtrasLocalRefDefinition() {}

    static void warmup() {
        try {
            MessageDigest.getInstance("SHA-256").digest(new byte[0]);
            InputStream input = PostMixinClassFileTransformer.class.getResourceAsStream(
                    "/dev/rsfabric/frontend/observer/PostMixinClassFileTransformer.class");
            if (input == null) {
                throw new IllegalStateException("observer class bytes are unavailable for verifier warmup");
            }
            byte[] bytes;
            try (input) {
                bytes = input.readAllBytes();
            }
            new ClassReader(bytes).accept(new ParserWarmup(), ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException | NoSuchAlgorithmException failure) {
            throw new IllegalStateException("MixinExtras LocalRef verifier could not warm up", failure);
        }
    }

    static boolean isAuthorizedDefinition(
            MethodHandles.Lookup lookup,
            String className,
            byte[] classBytes,
            int classFlags,
            boolean directMixinExtrasLocalRef,
            StackFrame[] frames) {
        String internalName = internalNameForBinaryName(className);
        if (!directMixinExtrasLocalRef
                || lookup == null
                || classBytes == null
                || frames == null
                || classFlags != 4
                || classBytes.length < 128
                || classBytes.length > 8192
                || !isGeneratedName(internalName)) {
            return false;
        }
        Class<?> host = lookup.lookupClass();
        ClassLoader loader = host.getClassLoader();
        if (loader == null || !GENERATED_DUMMY.equals(host.getName())) {
            return false;
        }
        if (!hasExactCallChain(frames, loader)) {
            return false;
        }
        if (!hasPinnedArtifactClasses(host, loader)) {
            return false;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            if (!internalName.equals(reader.getClassName())) {
                return false;
            }
            ShapeVerifier verifier = new ShapeVerifier(internalName);
            reader.accept(verifier, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return verifier.isValid();
        } catch (IllegalArgumentException malformedClass) {
            return false;
        }
    }

    private static boolean hasExactCallChain(StackFrame[] frames, ClassLoader loader) {
        int start = findFrame(
                frames,
                0,
                "java.lang.invoke.MethodHandles$Lookup$ClassDefiner",
                "defineClass",
                "(ZLjava/lang/Object;)Ljava/lang/Class;",
                null);
        if (start < 0) {
            return false;
        }
        int cursor = start + 1;
        if (matchesFrame(
                frames,
                cursor,
                "java.lang.invoke.MethodHandles$Lookup$ClassDefiner",
                "defineClass",
                "(Z)Ljava/lang/Class;",
                null)) {
            ++cursor;
        }
        String[][] reflectionChain = {
            {"java.lang.invoke.MethodHandles$Lookup", "defineClass", "([B)Ljava/lang/Class;"},
            {"jdk.internal.reflect.NativeMethodAccessorImpl", "invoke0",
                "(Ljava/lang/reflect/Method;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
            {"jdk.internal.reflect.NativeMethodAccessorImpl", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
            {"jdk.internal.reflect.DelegatingMethodAccessorImpl", "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
            {"java.lang.reflect.Method", "invoke", "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;"},
        };
        for (String[] expected : reflectionChain) {
            if (!matchesFrame(frames, cursor, expected[0], expected[1], expected[2], null)) {
                return false;
            }
            ++cursor;
        }
        for (String[] expected : CALL_CHAIN) {
            if ("com.llamalad7.mixinextras.utils.ClassGenUtils".equals(expected[0])
                    && "defineClass".equals(expected[1])) {
                if (cursor >= frames.length
                        || !matchesExactLambdaFrame(
                                frames[cursor],
                                loader,
                                "com.llamalad7.mixinextras.utils.ClassGenUtils",
                                "define",
                                "(Ljava/lang/String;[BLjava/lang/invoke/MethodHandles$Lookup;)V")) {
                    return false;
                }
                ++cursor;
            } else if ("com.llamalad7.mixinextras.injector.LateInjectionApplicatorExtension".equals(expected[0])
                    && "postApply".equals(expected[1])) {
                if (cursor >= frames.length
                        || !matchesExactLambdaFrame(
                                frames[cursor],
                                loader,
                                "com.llamalad7.mixinextras.injector.LateInjectionApplicatorExtension",
                                "run",
                                "()V")) {
                    return false;
                }
                ++cursor;
            }
            if (!matchesFrame(frames, cursor, expected[0], expected[1], expected[2], loader)) {
                return false;
            }
            ++cursor;
        }
        return true;
    }

    private static boolean matchesExactLambdaFrame(
            StackFrame frame, ClassLoader loader, String nestHostName, String methodName, String descriptor) {
        Class<?> declaringClass = frame.getDeclaringClass();
        if (declaringClass.getClassLoader() != loader
                || !declaringClass.isHidden()
                || !declaringClass.getName().startsWith(nestHostName + "$$Lambda$")
                || !frame.getMethodName().equals(methodName)
                || !frame.getDescriptor().equals(descriptor)) {
            return false;
        }
        Class<?> nestHost = declaringClass.getNestHost();
        return nestHost.getClassLoader() == loader && nestHost.getName().equals(nestHostName);
    }

    private static int findFrame(
            StackFrame[] frames,
            int start,
            String className,
            String methodName,
            String descriptor,
            ClassLoader loader) {
        for (int index = start; index < frames.length; ++index) {
            if (matchesFrame(frames, index, className, methodName, descriptor, loader)) {
                return index;
            }
        }
        return -1;
    }

    private static boolean matchesFrame(
            StackFrame[] frames,
            int index,
            String className,
            String methodName,
            String descriptor,
            ClassLoader requiredLoader) {
        if (index < 0 || index >= frames.length) {
            return false;
        }
        StackFrame frame = frames[index];
        Class<?> declaringClass = frame.getDeclaringClass();
        return declaringClass.getName().equals(className)
                && declaringClass.getClassLoader() == requiredLoader
                && frame.getMethodName().equals(methodName)
                && frame.getDescriptor().equals(descriptor);
    }

    private static boolean hasPinnedArtifactClasses(Class<?> host, ClassLoader loader) {
        URI artifactLocation = codeSourceLocation(host);
        if (artifactLocation == null) {
            return false;
        }
        String hostInternalName = GENERATED_DUMMY.replace('.', '/');
        for (int index = 0; index < PINNED_ENTRIES.length; ++index) {
            String entry = PINNED_ENTRIES[index];
            String binaryName = entry.substring(0, entry.length() - ".class".length()).replace('/', '.');
            Class<?> type;
            try {
                type = Class.forName(binaryName, false, loader);
            } catch (ClassNotFoundException failure) {
                return false;
            }
            if (type.getClassLoader() != loader
                    || !sameCodeSource(artifactLocation, codeSourceLocation(type))
                    || !entry.equals(hostInternalName + ".class") && type == host) {
                return false;
            }
            byte[] expected = decodeSha256(PINNED_SHA256[index]);
            try (InputStream input = type.getResourceAsStream("/" + entry)) {
                if (input == null || !MessageDigest.isEqual(expected, sha256(input.readAllBytes()))) {
                    return false;
                }
            } catch (IOException | NoSuchAlgorithmException failure) {
                return false;
            }
        }
        return true;
    }

    private static URI codeSourceLocation(Class<?> type) {
        if (type == null || type.getProtectionDomain() == null) {
            return null;
        }
        CodeSource source = type.getProtectionDomain().getCodeSource();
        return source == null || source.getLocation() == null ? null : URI.create(source.getLocation().toExternalForm());
    }

    private static boolean sameCodeSource(URI expected, URI candidate) {
        return candidate != null && expected.normalize().equals(candidate.normalize());
    }

    private static byte[] sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static byte[] decodeSha256(String hexadecimal) {
        byte[] decoded = new byte[hexadecimal.length() / 2];
        for (int index = 0; index < decoded.length; ++index) {
            int high = Character.digit(hexadecimal.charAt(index * 2), 16);
            int low = Character.digit(hexadecimal.charAt(index * 2 + 1), 16);
            if (high < 0 || low < 0) {
                return new byte[0];
            }
            decoded[index] = (byte) ((high << 4) | low);
        }
        return decoded;
    }

    static boolean isGeneratedName(String internalName) {
        if (internalName == null || !internalName.startsWith(GENERATED_PACKAGE)) {
            return false;
        }
        String suffix = internalName.substring(GENERATED_PACKAGE.length());
        for (String type : GENERATED_TYPES) {
            if ((type + "Impl").equals(suffix)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasGeneratedShape(String internalName, byte[] classBytes) {
        if (!isGeneratedName(internalName) || classBytes == null || classBytes.length < 128 || classBytes.length > 8192) {
            return false;
        }
        try {
            ClassReader reader = new ClassReader(classBytes);
            if (!internalName.equals(reader.getClassName())) {
                return false;
            }
            ShapeVerifier verifier = new ShapeVerifier(internalName);
            reader.accept(verifier, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return verifier.isValid();
        } catch (IllegalArgumentException malformedClass) {
            return false;
        }
    }

    private static String internalNameForBinaryName(String binaryName) {
        if (binaryName == null || binaryName.indexOf('/') >= 0 || binaryName.indexOf('[') >= 0) {
            return null;
        }
        return binaryName.replace('.', '/');
    }

    private static String valueDescriptor(String internalName) {
        String suffix = internalName.substring(GENERATED_PACKAGE.length(), internalName.length() - "Impl".length());
        return switch (suffix) {
            case "LocalRef" -> "Ljava/lang/Object;";
            case "LocalBooleanRef" -> "Z";
            case "LocalByteRef" -> "B";
            case "LocalCharRef" -> "C";
            case "LocalDoubleRef" -> "D";
            case "LocalFloatRef" -> "F";
            case "LocalIntRef" -> "I";
            case "LocalLongRef" -> "J";
            case "LocalShortRef" -> "S";
            default -> null;
        };
    }

    private static String expectedInterface(String internalName) {
        String type = internalName.substring(GENERATED_PACKAGE.length(), internalName.length() - "Impl".length());
        return "com/llamalad7/mixinextras/sugar/ref/" + type;
    }

    private static final class ParserWarmup extends ClassVisitor {
        ParserWarmup() {
            super(Opcodes.ASM9);
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
            return new DiscardMethodVisitor();
        }
    }

    private static final class DiscardMethodVisitor extends MethodVisitor {
        DiscardMethodVisitor() {
            super(Opcodes.ASM9);
        }
    }

    private static final class ShapeVerifier extends ClassVisitor {
        private final String expectedName;
        private final String expectedValueDescriptor;
        private final Set<String> interfaces = new HashSet<>();
        private final Set<String> fields = new HashSet<>();
        private final Set<String> methods = new HashSet<>();
        private boolean valid = true;
        private int classCount;

        ShapeVerifier(String expectedName) {
            super(Opcodes.ASM9);
            this.expectedName = expectedName;
            this.expectedValueDescriptor = valueDescriptor(expectedName);
            this.valid = expectedValueDescriptor != null;
        }

        boolean isValid() {
            return valid
                    && classCount == 1
                    && interfaces.contains(expectedInterface(expectedName))
                    && Set.of("value:" + expectedValueDescriptor, "state:B").equals(fields)
                    && Set.of(
                            "<init>()V",
                            "get()" + expectedValueDescriptor,
                            "set(" + expectedValueDescriptor + ")V",
                            "init(" + expectedValueDescriptor + ")V",
                            "dispose()" + expectedValueDescriptor,
                            "toString()Ljava/lang/String;").equals(methods);
        }

        @Override
        public void visit(
                int version, int access, String name, String signature, String superName, String[] interfaces) {
            ++classCount;
            valid &= version == Opcodes.V1_8
                    && access == (Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL | Opcodes.ACC_SUPER)
                    && expectedName.equals(name)
                    && signature == null
                    && "java/lang/Object".equals(superName)
                    && interfaces != null;
            if (interfaces != null) {
                for (String candidate : interfaces) {
                    valid &= LOCAL_REF_INTERFACES.contains(candidate) && this.interfaces.add(candidate);
                }
            }
        }

        @Override
        public FieldVisitor visitField(
                int access, String name, String descriptor, String signature, Object value) {
            valid &= access == Opcodes.ACC_PRIVATE && signature == null && value == null;
            if ("value".equals(name)) {
                valid &= expectedValueDescriptor.equals(descriptor);
            } else if ("state".equals(name)) {
                valid &= "B".equals(descriptor);
            } else {
                valid = false;
            }
            fields.add(name + ":" + descriptor);
            return null;
        }

        @Override
        public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
            valid &= access == Opcodes.ACC_PUBLIC && signature == null
                    && (exceptions == null || exceptions.length == 0);
            String key = name + descriptor;
            methods.add(key);
            boolean expected = methods.size() <= 6 && isExpectedMethod(name, descriptor);
            valid &= expected;
            return new MethodShapeVerifier(this, expectedName, expectedValueDescriptor, name, descriptor, expected);
        }

        @Override
        public void visitOuterClass(String owner, String name, String descriptor) {
            valid = false;
        }

        @Override
        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            valid = false;
            return null;
        }

        @Override
        public void visitAttribute(org.objectweb.asm.Attribute attribute) {
            valid = false;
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

        @Override
        public void visitInnerClass(String name, String outerName, String innerName, int access) {
            valid = false;
        }

        private boolean isExpectedMethod(String name, String descriptor) {
            return "<init>".equals(name) && "()V".equals(descriptor)
                    || "get".equals(name) && ("()" + expectedValueDescriptor).equals(descriptor)
                    || "set".equals(name) && ("(" + expectedValueDescriptor + ")V").equals(descriptor)
                    || "init".equals(name) && ("(" + expectedValueDescriptor + ")V").equals(descriptor)
                    || "dispose".equals(name) && ("()" + expectedValueDescriptor).equals(descriptor)
                    || "toString".equals(name) && "()Ljava/lang/String;".equals(descriptor);
        }
    }

    private static final class MethodShapeVerifier extends MethodVisitor {
        private final ShapeVerifier owner;
        private final String className;
        private final String valueDescriptor;
        private final String methodName;
        private final String methodDescriptor;
        private final boolean expectedMethod;
        private boolean codeVisited;
        private int instructionCount;

        MethodShapeVerifier(
                ShapeVerifier owner,
                String className,
                String valueDescriptor,
                String methodName,
                String methodDescriptor,
                boolean expectedMethod) {
            super(Opcodes.ASM9);
            this.owner = owner;
            this.className = className;
            this.valueDescriptor = valueDescriptor;
            this.methodName = methodName;
            this.methodDescriptor = methodDescriptor;
            this.expectedMethod = expectedMethod;
        }

        @Override
        public void visitCode() {
            codeVisited = true;
        }

        @Override
        public void visitInsn(int opcode) {
            instructionCount++;
            owner.valid &= opcode == Opcodes.NOP
                    || opcode == Opcodes.ACONST_NULL
                    || opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.DCONST_1
                    || opcode == Opcodes.POP || opcode == Opcodes.DUP || opcode == Opcodes.SWAP
                    || opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN;
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            instructionCount++;
            owner.valid &= opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH;
        }

        @Override
        public void visitVarInsn(int opcode, int variable) {
            instructionCount++;
            owner.valid &= variable <= 2
                    && (opcode >= Opcodes.ILOAD && opcode <= Opcodes.ALOAD
                            || opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            instructionCount++;
            owner.valid = false;
        }

        @Override
        public void visitFieldInsn(int opcode, String ownerName, String name, String descriptor) {
            instructionCount++;
            owner.valid &= (opcode == Opcodes.GETFIELD || opcode == Opcodes.PUTFIELD)
                    && className.equals(ownerName)
                    && ("value".equals(name) && valueDescriptor.equals(descriptor)
                            || "state".equals(name) && "B".equals(descriptor));
        }

        @Override
        public void visitMethodInsn(int opcode, String ownerName, String name, String descriptor, boolean isInterface) {
            instructionCount++;
            boolean objectConstructor = opcode == Opcodes.INVOKESPECIAL && !isInterface
                    && "java/lang/Object".equals(ownerName) && "<init>".equals(name) && "()V".equals(descriptor);
            boolean stringValueOf = opcode == Opcodes.INVOKESTATIC && !isInterface
                    && "java/lang/String".equals(ownerName) && "valueOf".equals(name)
                    && ("(Ljava/lang/Object;)Ljava/lang/String;".equals(descriptor)
                            || "(Z)Ljava/lang/String;".equals(descriptor)
                            || "(B)Ljava/lang/String;".equals(descriptor)
                            || "(C)Ljava/lang/String;".equals(descriptor)
                            || "(D)Ljava/lang/String;".equals(descriptor)
                            || "(F)Ljava/lang/String;".equals(descriptor)
                            || "(I)Ljava/lang/String;".equals(descriptor)
                            || "(J)Ljava/lang/String;".equals(descriptor)
                            || "(S)Ljava/lang/String;".equals(descriptor));
            boolean localRefRuntime = opcode == Opcodes.INVOKESTATIC && !isInterface
                    && "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefRuntime".equals(ownerName)
                    && ("checkState".equals(name) && "(B)V".equals(descriptor)
                            || "localRefToString".equals(name)
                                    && "(Ljava/lang/String;Ljava/lang/String;B)Ljava/lang/String;".equals(descriptor));
            owner.valid &= objectConstructor || stringValueOf || localRefRuntime;
        }

        @Override
        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
            instructionCount++;
            owner.valid &= opcode == Opcodes.IFEQ || opcode == Opcodes.IFNE || opcode == Opcodes.GOTO;
        }

        @Override
        public void visitLdcInsn(Object value) {
            instructionCount++;
            owner.valid &= value instanceof String && ((String) value).length() <= 128;
        }

        @Override
        public void visitIincInsn(int variable, int increment) {
            instructionCount++;
            owner.valid = false;
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, org.objectweb.asm.Label dflt, org.objectweb.asm.Label... labels) {
            instructionCount++;
            owner.valid = false;
        }

        @Override
        public void visitLookupSwitchInsn(
                org.objectweb.asm.Label dflt, int[] keys, org.objectweb.asm.Label[] labels) {
            instructionCount++;
            owner.valid = false;
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
            instructionCount++;
            owner.valid = false;
        }

        @Override
        public void visitInvokeDynamicInsn(
                String name,
                String descriptor,
                org.objectweb.asm.Handle bootstrapMethodHandle,
                Object... bootstrapMethodArguments) {
            instructionCount++;
            owner.valid = false;
        }

        @Override
        public void visitTryCatchBlock(
                org.objectweb.asm.Label start,
                org.objectweb.asm.Label end,
                org.objectweb.asm.Label handler,
                String type) {
            owner.valid = false;
        }

        @Override
        public org.objectweb.asm.AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            owner.valid = false;
            return null;
        }

        @Override
        public void visitAttribute(org.objectweb.asm.Attribute attribute) {
            owner.valid = false;
        }

        @Override
        public void visitEnd() {
            owner.valid &= expectedMethod && codeVisited && instructionCount > 0
                    && !"<clinit>".equals(methodName)
                    && methodDescriptor != null;
        }
    }
}
