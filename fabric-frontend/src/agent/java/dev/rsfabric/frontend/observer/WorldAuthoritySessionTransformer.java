package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Redirects only Minecraft's resolved world-session path to its inherited authority descriptor. */
final class WorldAuthoritySessionTransformer implements ClassFileTransformer {
    private static final String LEVEL_STORAGE_CLASS = "net/minecraft/world/level/storage/LevelStorage";
    private static final String KNOT_CLASS_LOADER_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String CREATE_SESSION_METHOD = "createSession";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String SESSION_CLASS = "net/minecraft/world/level/storage/LevelStorage$Session";
    private static final String SESSION_CONSTRUCTOR_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V";
    private static final String REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";
    private static final String REDIRECT_HELPER_DESCRIPTOR =
            "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;";
    private final int worldDirectoryFd;

    WorldAuthoritySessionTransformer(int worldDirectoryFd) {
        this.worldDirectoryFd = worldDirectoryFd;
        Path descriptorPath = Path.of("/proc/self/fd", Integer.toString(worldDirectoryFd));
        if (worldDirectoryFd < 3 || !Files.isDirectory(descriptorPath)) {
            throw new IllegalStateException(
                    "inherited world authority descriptor does not identify an open directory: fd="
                            + worldDirectoryFd);
        }
    }

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (!LEVEL_STORAGE_CLASS.equals(className)) {
            return null;
        }
        if (loader == null) {
            failClosed("Minecraft LevelStorage was presented by the bootstrap class loader");
        }
        if (classBeingRedefined != null) {
            failClosed("LevelStorage was redefined after initial definition");
        }

        try {
            // Every LevelStorage definition is transformed so an alternate
            // defining loader cannot silently bypass the path guard. Only a
            // definition whose loader is the system-resolved Fabric Knot class
            // counts as the expected Minecraft/Fabric execution path.
            boolean trustedKnotLoader = isTrustedKnotLoader(loader);
            byte[] transformed = transformLevelStorage(classfileBuffer, worldDirectoryFd, trustedKnotLoader);
            System.err.printf(
                    "RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=%d loader=%s loader_identity=%s%n",
                    worldDirectoryFd,
                    loader.getClass().getName(),
                    trustedKnotLoader ? "verified_knot" : "other");
            return transformed;
        } catch (IllegalClassFormatException error) {
            failClosed(error.getMessage());
            return null;
        }
    }

    private static boolean isTrustedKnotLoader(ClassLoader loader) {
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        try {
            Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
            return knotClass.getClassLoader() == systemLoader && loader.getClass() == knotClass;
        } catch (ClassNotFoundException | LinkageError | SecurityException error) {
            failClosed("cannot authenticate the Fabric Knot class-loader identity: " + error);
            return false;
        }
    }

    static byte[] transformLevelStorage(byte[] classfileBuffer, int worldDirectoryFd)
            throws IllegalClassFormatException {
        return transformLevelStorage(classfileBuffer, worldDirectoryFd, false);
    }

    static byte[] transformLevelStorage(
            byte[] classfileBuffer, int worldDirectoryFd, boolean verifiedKnotLoader)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Minecraft LevelStorage classfile is empty");
        }

        try {
            int[] methodMatches = {0};
            int[] constructorMatches = {0};
            int[] helperMatches = {0};
            ClassReader reader = new ClassReader(classfileBuffer);
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            ClassVisitor visitor = new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (REDIRECT_HELPER.equals(name) && REDIRECT_HELPER_DESCRIPTOR.equals(descriptor)) {
                        helperMatches[0]++;
                    }
                    if (!CREATE_SESSION_METHOD.equals(name) || !CREATE_SESSION_DESCRIPTOR.equals(descriptor)) {
                        return method;
                    }
                    methodMatches[0]++;
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            if (opcode == Opcodes.INVOKESPECIAL
                                    && SESSION_CLASS.equals(owner)
                                    && "<init>".equals(calledName)
                                    && SESSION_CONSTRUCTOR_DESCRIPTOR.equals(calledDescriptor)) {
                                constructorMatches[0]++;
                                super.visitLdcInsn(worldDirectoryFd);
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitMethodInsn(
                                        Opcodes.INVOKEVIRTUAL,
                                        "java/lang/Object",
                                        "getClass",
                                        "()Ljava/lang/Class;",
                                        false);
                                super.visitInsn(verifiedKnotLoader ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
                                super.visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        LEVEL_STORAGE_CLASS,
                                        REDIRECT_HELPER,
                                        REDIRECT_HELPER_DESCRIPTOR,
                                        false);
                            }
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if (helperMatches[0] == 0) {
                        MethodVisitor helper = super.visitMethod(
                                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                                REDIRECT_HELPER,
                                REDIRECT_HELPER_DESCRIPTOR,
                                null,
                                null);
                        addRedirectHelper(helper);
                    }
                    super.visitEnd();
                }
            };

            reader.accept(visitor, 0);
            if (methodMatches[0] != 1 || constructorMatches[0] != 1 || helperMatches[0] != 0) {
                throw new IllegalClassFormatException(
                        "Minecraft LevelStorage.createSession bytecode did not match the pinned Yarn 1.20.1 shape"
                                + " (method matches=" + methodMatches[0]
                                + ", session constructor matches=" + constructorMatches[0]
                                + ", redirect helper collisions=" + helperMatches[0] + ")");
            }
            return writer.toByteArray();
        } catch (IllegalClassFormatException error) {
            throw error;
        } catch (RuntimeException | LinkageError | StackOverflowError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "Minecraft LevelStorage classfile could not be safely transformed");
            malformed.initCause(error);
            throw malformed;
        }
    }

    private static void addRedirectHelper(MethodVisitor method) {
        method.visitCode();
        org.objectweb.asm.Label directoryOpen = new org.objectweb.asm.Label();
        org.objectweb.asm.Label sameDirectory = new org.objectweb.asm.Label();

        method.visitTypeInsn(Opcodes.NEW, "java/io/File");
        method.visitInsn(Opcodes.DUP);
        method.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn("/proc/self/fd/");
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/lang/StringBuilder",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ILOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "toString",
                "(I)Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "toString",
                "()Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/io/File",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/io/File",
                "toPath",
                "()Ljava/nio/file/Path;",
                false);
        method.visitVarInsn(Opcodes.ASTORE, 4);

        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/nio/file/LinkOption");
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/nio/file/Files",
                "isDirectory",
                "(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z",
                false);
        method.visitJumpInsn(Opcodes.IFNE, directoryOpen);
        throwIllegalState(method, "inherited world authority descriptor is no longer a directory");

        method.visitLabel(directoryOpen);
        method.visitFrame(Opcodes.F_APPEND, 1, new Object[] {"java/nio/file/Path"}, 0, null);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/nio/file/Files",
                "isSameFile",
                "(Ljava/nio/file/Path;Ljava/nio/file/Path;)Z",
                false);
        method.visitJumpInsn(Opcodes.IFNE, sameDirectory);
        throwIllegalState(method, "resolved Minecraft world path does not match inherited authority inode");

        method.visitLabel(sameDirectory);
        method.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                "java/lang/System",
                "err",
                "Ljava/io/PrintStream;");
        method.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn("RS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=");
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/lang/StringBuilder",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ILOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "toString",
                "(I)Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitLdcInsn(" loader=");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getClassLoader",
                "()Ljava/lang/ClassLoader;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Object",
                "getClass",
                "()Ljava/lang/Class;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getName",
                "()Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitLdcInsn(" loader_verified=");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitVarInsn(Opcodes.ILOAD, 3);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Boolean",
                "toString",
                "(Z)Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitLdcInsn(" world=");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(
                Opcodes.INVOKEINTERFACE,
                "java/nio/file/Path",
                "toString",
                "()Ljava/lang/String;",
                true);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/StringBuilder",
                "toString",
                "()Ljava/lang/String;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/io/PrintStream",
                "println",
                "(Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private static void throwIllegalState(MethodVisitor method, String message) {
        method.visitTypeInsn(Opcodes.NEW, "java/lang/IllegalStateException");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn(message);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                "java/lang/IllegalStateException",
                "<init>",
                "(Ljava/lang/String;)V",
                false);
        method.visitInsn(Opcodes.ATHROW);
    }

    private static void failClosed(String reason) {
        System.err.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_FAILED detail=" + reason);
        Runtime.getRuntime().halt(86);
    }
}
