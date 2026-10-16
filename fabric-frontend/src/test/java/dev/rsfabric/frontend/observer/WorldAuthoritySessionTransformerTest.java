package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.IllegalClassFormatException;
import java.io.InputStream;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class WorldAuthoritySessionTransformerTest {
    private static final String LEVEL_STORAGE_CLASS = "net/minecraft/world/level/storage/LevelStorage";
    private static final String MINECRAFT_DEDICATED_SERVER_CLASS =
            "net/minecraft/server/dedicated/MinecraftDedicatedServer";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String SESSION_CLASS = "net/minecraft/world/level/storage/LevelStorage$Session";
    private static final String SESSION_CONSTRUCTOR_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V";
    private static final String PATH_RESOLVER =
            "net/minecraft/world/level/storage/LevelStorage";
    private static final String REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";

    @Test
    void rewritesOnlyTheResolvedSessionPathAndKeepsTheLogicalWorldNameArgument() throws Exception {
        int descriptor = 197;
        byte[] rewritten = WorldAuthoritySessionTransformer.transformLevelStorage(
                levelStorageClass(), descriptor, true);
        List<String> calls = new ArrayList<>();
        List<String> helperCalls = new ArrayList<>();
        List<Integer> constants = new ArrayList<>();
        List<Integer> loaderIdentityConstants = new ArrayList<>();
        int[] helperDefinitions = {0};
        int[] helperReturnLocal = {-1};

        new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (REDIRECT_HELPER.equals(name)
                        && "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;".equals(descriptor)) {
                    helperDefinitions[0]++;
                }
                if (!"createSession".equals(name)) {
                    if (REDIRECT_HELPER.equals(name)) {
                        return new MethodVisitor(Opcodes.ASM9) {
                            private int lastReferenceLoad = -1;

                            @Override
                            public void visitVarInsn(int opcode, int variable) {
                                lastReferenceLoad = opcode == Opcodes.ALOAD ? variable : -1;
                            }

                            @Override
                            public void visitInsn(int opcode) {
                                if (opcode == Opcodes.ARETURN) {
                                    helperReturnLocal[0] = lastReferenceLoad;
                                }
                                lastReferenceLoad = -1;
                            }

                            @Override
                            public void visitMethodInsn(
                                    int opcode, String owner, String method, String methodDescriptor,
                                    boolean isInterface) {
                                lastReferenceLoad = -1;
                                helperCalls.add(owner + "." + method + methodDescriptor);
                            }
                        };
                    }
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        if (opcode == Opcodes.ALOAD && variable == 1) {
                            calls.add("logical-name");
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof Integer integer) {
                            constants.add(integer);
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.ICONST_0 || opcode == Opcodes.ICONST_1) {
                            loaderIdentityConstants.add(opcode);
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String method, String methodDescriptor, boolean isInterface) {
                        if (PATH_RESOLVER.equals(owner) && REDIRECT_HELPER.equals(method)) {
                            calls.add(owner + "." + method + methodDescriptor);
                        }
                        if ("java/lang/Object".equals(owner) && "getClass".equals(method)) {
                            calls.add(owner + ".getClass" + methodDescriptor);
                        }
                        if (SESSION_CLASS.equals(owner) && "<init>".equals(method)) {
                            calls.add(owner + ".<init>" + methodDescriptor);
                        }
                    }
                };
            }
        }, 0);

        assertNotNull(rewritten);
        assertEquals(1, helperDefinitions[0]);
        assertEquals(4, helperReturnLocal[0]);
        assertEquals(List.of(descriptor), constants);
        assertEquals(List.of(Opcodes.ICONST_1), loaderIdentityConstants);
        assertTrue(helperCalls.contains(
                "java/nio/file/Files.isDirectory(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"));
        assertTrue(helperCalls.contains(
                "java/nio/file/Files.isSameFile(Ljava/nio/file/Path;Ljava/nio/file/Path;)Z"));
        assertTrue(helperCalls.contains("java/lang/Boolean.toString(Z)Ljava/lang/String;"));
        assertEquals(List.of(
                "logical-name",
                "java/lang/Object.getClass()Ljava/lang/Class;",
                PATH_RESOLVER + "." + REDIRECT_HELPER + "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;",
                SESSION_CLASS + ".<init>" + SESSION_CONSTRUCTOR_DESCRIPTOR), calls);
    }

    @Test
    void refusesAnUnexpectedPinnedMinecraftBytecodeShape() {
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformLevelStorage(new byte[] {0, 1, 2}, 197));
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformLevelStorage(emptyLevelStorageClass(), 197));
    }

    @SuppressWarnings("removal")
    @Test
    void deniedHaltReturnsRejectedBytesThatCannotDefineAnUnguardedLevelStorage() throws Exception {
        var transformer = new WorldAuthoritySessionTransformer(197, false);
        var definingLoader = new DefiningClassLoader();
        SecurityManager previousSecurityManager = System.getSecurityManager();
        System.setSecurityManager(new SecurityManager() {
            @Override
            public void checkPermission(Permission permission) {
                if (permission instanceof RuntimePermission
                        && permission.getName().startsWith("exitVM")) {
                    throw new SecurityException("test denies Runtime.halt");
                }
            }
        });
        try {
            byte[] rejected = transformer.transform(
                    null,
                    getClass().getClassLoader(),
                    LEVEL_STORAGE_CLASS,
                    null,
                    null,
                    emptyLevelStorageClass());

            assertThrows(ClassFormatError.class, () -> definingLoader.define(rejected));
        } finally {
            System.setSecurityManager(previousSecurityManager);
        }
    }

    @Test
    void pinnedMinecraft1201LevelStorageMatchesTheSessionPathHook() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/world/level/storage/LevelStorage.class")) {
            assertNotNull(classBytes, "pinned Minecraft 1.20.1 LevelStorage class must be on the test classpath");
            byte[] rewritten = WorldAuthoritySessionTransformer.transformLevelStorage(classBytes.readAllBytes(), 197);
            assertNotNull(rewritten);
        }
    }

    @Test
    void pinnedMinecraft1201DedicatedServerMatchesThePrivateReadinessHooks() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/MinecraftDedicatedServer.class")) {
            assertNotNull(classBytes,
                    "pinned Minecraft 1.20.1 MinecraftDedicatedServer class must be on the test classpath");
            byte[] original = classBytes.readAllBytes();
            byte[] rewritten = WorldAuthoritySessionTransformer.transformDedicatedServerStartup(original);
            assertNotNull(rewritten);
            assertTrue(rewritten.length > original.length,
                    "the pinned class must contain constructor, setup, and Done readiness injections");
        }
    }

    private static byte[] levelStorageClass() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, LEVEL_STORAGE_CLASS, null, "java/lang/Object", null);
        var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(1, 1);
        constructor.visitEnd();

        var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "createSession", CREATE_SESSION_DESCRIPTOR, null, null);
        method.visitCode();
        method.visitTypeInsn(Opcodes.NEW, SESSION_CLASS);
        method.visitInsn(Opcodes.DUP);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/nio/file/Path",
                "of",
                "(Ljava/lang/String;[Ljava/lang/String;)Ljava/nio/file/Path;",
                true);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                SESSION_CLASS,
                "<init>",
                SESSION_CONSTRUCTOR_DESCRIPTOR,
                false);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(6, 2);
        method.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] emptyLevelStorageClass() {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, LEVEL_STORAGE_CLASS, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static final class DefiningClassLoader extends ClassLoader {
        Class<?> define(byte[] bytes) {
            return defineClass(LEVEL_STORAGE_CLASS.replace('/', '.'), bytes, 0, bytes.length);
        }
    }
}
