package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.IllegalClassFormatException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.util.CheckClassAdapter;

final class WorldAuthoritySessionTransformerTest {
    private static final String LEVEL_STORAGE_CLASS = "net/minecraft/world/level/storage/LevelStorage";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String SESSION_CLASS = "net/minecraft/world/level/storage/LevelStorage$Session";
    private static final String SESSION_CONSTRUCTOR_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V";
    private static final String PATH_RESOLVER =
            "net/minecraft/world/level/storage/LevelStorage";
    private static final String DEDICATED_SERVER_CLASS =
            "net/minecraft/server/dedicated/MinecraftDedicatedServer";
    private static final String REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";
    private static final String SESSION_PATH_VERIFIER = "$rsfabric$verifyConstructedSessionPath$8_3";

    @Test
    void insertsAuthenticatedBindReceiptIntoPinnedDedicatedServerTransformerPath() throws Exception {
        byte[] original;
        try (InputStream classBytes = getClass().getClassLoader()
                .getResourceAsStream(DEDICATED_SERVER_CLASS + ".class")) {
            assertNotNull(classBytes, "pinned Minecraft 1.20.1 dedicated server class must be on the test classpath");
            original = classBytes.readAllBytes();
        }

        byte[] rewritten = WorldAuthoritySessionTransformer.transformDedicatedServerReadiness(original);
        StringWriter diagnostics = new StringWriter();
        CheckClassAdapter.verify(
                new ClassReader(rewritten),
                WorldAuthoritySessionTransformerTest.class.getClassLoader(),
                false,
                new PrintWriter(diagnostics));
        assertTrue(diagnostics.toString().isBlank(), diagnostics.toString());
        List<String> setupServerCalls = new ArrayList<>();
        int[] originalReturnCount = {0};
        int[] setupCallbackCount = {0};
        new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor,
                            boolean isInterface) {
                        if ("net/minecraft/server/ServerNetworkIo".equals(owner)
                                && "bind".equals(calledName)
                                && "(Ljava/net/InetAddress;I)V".equals(calledDescriptor)) {
                            setupServerCalls.add("bind");
                        }
                        if ("dev/rsfabric/bridge/AuthenticatedReadinessBridge".equals(owner)
                                && "reportVerifiedAuthenticatedBind".equals(calledName)
                                && "(Ljava/lang/Object;Ljava/lang/Object;Ljava/net/InetAddress;I)V"
                                        .equals(calledDescriptor)) {
                            setupServerCalls.add("receipt");
                        }
                        if ("dev/rsfabric/bridge/AuthenticatedReadinessBridge".equals(owner)
                                && "reportVerifiedServerSetup".equals(calledName)
                                && "(Z)V".equals(calledDescriptor)) {
                            setupCallbackCount[0]++;
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.IRETURN) originalReturnCount[0]++;
                    }
                };
            }
        }, 0);

        assertEquals(List.of("bind", "receipt"), setupServerCalls,
                "the trusted server transformer must place exactly one B callback after Minecraft's bind");
        assertTrue(originalReturnCount[0] > 0);
        assertEquals(originalReturnCount[0], setupCallbackCount[0],
                "every setupServer return must produce exactly one terminal D or S callback");
    }

    @Test
    void intermediaryDedicatedServerSetupUsesTheMappedBindAndTerminalCallbacks() throws Exception {
        byte[] rewritten = WorldAuthoritySessionTransformer.rewriteDedicatedServerReadiness(
                intermediaryDedicatedServerClass("net/minecraft/class_3242", "method_14354"),
                WorldAuthoritySessionTransformer.INTERMEDIARY_SYMBOLS);
        List<String> calls = new ArrayList<>();
        int[] terminalCallbacks = {0};
        new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"method_3823".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor,
                            boolean isInterface) {
                        if ("net/minecraft/class_3242".equals(owner)
                                && "method_14354".equals(calledName)) calls.add("bind");
                        if ("dev/rsfabric/bridge/AuthenticatedReadinessBridge".equals(owner)
                                && "reportVerifiedAuthenticatedBind".equals(calledName)) calls.add("receipt");
                        if ("dev/rsfabric/bridge/AuthenticatedReadinessBridge".equals(owner)
                                && "reportVerifiedServerSetup".equals(calledName)) terminalCallbacks[0]++;
                    }
                };
            }
        }, 0);
        assertEquals(List.of("bind", "receipt"), calls);
        assertEquals(1, terminalCallbacks[0]);

        byte[] wrongBind = intermediaryDedicatedServerClass("example/ServerNetworkIo", "method_14354");
        assertThrows(IllegalClassFormatException.class, () ->
                WorldAuthoritySessionTransformer.rewriteDedicatedServerReadiness(
                        wrongBind, WorldAuthoritySessionTransformer.INTERMEDIARY_SYMBOLS));
    }

    @Test
    void leavesDedicatedServerUntouchedWhenAuthenticatedBindIsDisabled() {
        WorldAuthoritySessionTransformer transformer = new WorldAuthoritySessionTransformer(197, false, false);
        byte[] bytes = new byte[] {1, 2, 3};
        assertNull(transformer.transform(
                null,
                ClassLoader.getSystemClassLoader(),
                DEDICATED_SERVER_CLASS,
                null,
                null,
                bytes));
    }

    @Test
    void normalizesOnlyFabricRegistrySyncMixinGeneratedNames() {
        String normalized = "handler$<fabric-registry-sync-v0>$readWorldProperties";
        assertEquals(normalized, WorldAuthoritySessionTransformer.normalizeMixinMethodName(
                "handler$zgk000$fabric-registry-sync-v0$readWorldProperties"));
        assertEquals(normalized, WorldAuthoritySessionTransformer.normalizeMixinMethodName(
                "handler$zgo000$fabric-registry-sync-v0$readWorldProperties"));
        assertEquals("handler$abc123$other-mod$readWorldProperties",
                WorldAuthoritySessionTransformer.normalizeMixinMethodName(
                        "handler$abc123$other-mod$readWorldProperties"));
    }

    @Test
    void pinsPostMixinPathAndPersistenceMethodsWhileAllowingUnrelatedMixinAdditions() throws Exception {
        String levelSaveClass = "net/minecraft/world/level/storage/LevelStorage$LevelSave";
        for (String className : List.of(SESSION_CLASS, levelSaveClass)) {
            try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(className + ".class")) {
                assertNotNull(classBytes, "pinned Minecraft world-path class must be on the test classpath");
                byte[] pinnedBytes = classBytes.readAllBytes();
                assertDoesNotThrow(
                        () -> WorldAuthoritySessionTransformer.verifyPinnedWorldPathClass(className, pinnedBytes));
                if (SESSION_CLASS.equals(className)) {
                    assertDoesNotThrow(() -> WorldAuthoritySessionTransformer.verifyPinnedWorldPathClass(
                            className, addUnrelatedMixinMembers(pinnedBytes)));
                }
                List<String[]> pathMethods = SESSION_CLASS.equals(className)
                        ? List.of(
                                new String[] {"getDirectory", "(Lnet/minecraft/util/WorldSavePath;)Ljava/nio/file/Path;"},
                                new String[] {"getWorldDirectory", "(Lnet/minecraft/registry/RegistryKey;)Ljava/nio/file/Path;"},
                                new String[] {"createSaveHandler", "()Lnet/minecraft/world/WorldSaveHandler;"})
                        : List.of(
                                new String[] {"getPath", "(Lnet/minecraft/util/WorldSavePath;)Ljava/nio/file/Path;"},
                                new String[] {"path", "()Ljava/nio/file/Path;"},
                                new String[] {"getLevelDatPath", "()Ljava/nio/file/Path;"});
                for (String[] pathMethod : pathMethods) {
                    byte[] overwritten = overwriteMethodBody(
                            pinnedBytes, pathMethod[0], pathMethod[1], Opcodes.ARETURN);
                    assertThrows(
                            IllegalClassFormatException.class,
                            () -> WorldAuthoritySessionTransformer.verifyPinnedWorldPathClass(className, overwritten));
                }
            }
        }
    }

    @Test
    void intermediarySessionRejectsUnregisteredPostMixinCodeAndFields() {
        String intermediarySession = "net/minecraft/class_32$class_5143";
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, intermediarySession, null,
                "java/lang/Object", new String[] {"java/lang/AutoCloseable"});
        writer.visitField(Opcodes.ACC_PRIVATE, "unexpectedWorldPath", "Ljava/nio/file/Path;", null, null)
                .visitEnd();
        MethodVisitor close = writer.visitMethod(Opcodes.ACC_PUBLIC, "close", "()V", null, null);
        close.visitCode();
        close.visitInsn(Opcodes.RETURN);
        close.visitMaxs(0, 1);
        close.visitEnd();
        writer.visitEnd();

        assertThrows(IllegalClassFormatException.class, () ->
                WorldAuthoritySessionTransformer.verifyPinnedWorldPathClass(
                        intermediarySession, writer.toByteArray()));
    }

    @Test
    void pinsThePostMixinSessionFactoryBeforeAddingTheDescriptorRedirect() throws Exception {
        byte[] pinned = levelStorageClass();
        assertDoesNotThrow(() -> WorldAuthoritySessionTransformer.verifyPinnedCreateSessionMethod(pinned));
        byte[] overwritten = overwriteMethodBody(
                pinned, "createSession", CREATE_SESSION_DESCRIPTOR, Opcodes.ARETURN);
        assertThrows(
                IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.verifyPinnedCreateSessionMethod(overwritten));
    }

    @Test
    void allowsAccessWideningWithoutAllowingPathCodeChanges() throws Exception {
        byte[] pinned = sessionClass();
        ClassReader reader = new ClassReader(pinned);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if ("<init>".equals(name) && SESSION_CONSTRUCTOR_DESCRIPTOR.equals(descriptor)) {
                    access = (access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PUBLIC;
                }
                return super.visitMethod(access, name, descriptor, signature, exceptions);
            }
        }, 0);
        assertDoesNotThrow(() -> WorldAuthoritySessionTransformer.verifyPinnedWorldPathClass(
                SESSION_CLASS, writer.toByteArray()));
    }

    private static byte[] sessionClass() throws Exception {
        try (InputStream classBytes = WorldAuthoritySessionTransformerTest.class
                .getClassLoader()
                .getResourceAsStream(SESSION_CLASS + ".class")) {
            assertNotNull(classBytes, "pinned Minecraft Session class must be on the test classpath");
            return classBytes.readAllBytes();
        }
    }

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
                        if (LEVEL_STORAGE_CLASS.equals(owner) && SESSION_PATH_VERIFIER.equals(method)) {
                            calls.add(owner + "." + method + methodDescriptor);
                        }
                    }
                };
            }
        }, 0);

        assertNotNull(rewritten);
        assertEquals(1, helperDefinitions[0]);
        assertEquals(4, helperReturnLocal[0]);
        assertEquals(List.of(descriptor, descriptor), constants);
        assertEquals(List.of(Opcodes.ICONST_1, Opcodes.ICONST_1, Opcodes.ICONST_1), loaderIdentityConstants);
        assertTrue(helperCalls.contains(
                "java/nio/file/Files.isDirectory(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"));
        assertTrue(helperCalls.contains(
                "java/nio/file/Files.isSameFile(Ljava/nio/file/Path;Ljava/nio/file/Path;)Z"));
        assertTrue(helperCalls.contains("java/lang/Boolean.toString(Z)Ljava/lang/String;"));
        assertEquals(List.of(
                "logical-name",
                "logical-name",
                "java/lang/Object.getClass()Ljava/lang/Class;",
                PATH_RESOLVER + "." + REDIRECT_HELPER + "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;",
                SESSION_CLASS + ".<init>" + SESSION_CONSTRUCTOR_DESCRIPTOR,
                "java/lang/Object.getClass()Ljava/lang/Class;",
                LEVEL_STORAGE_CLASS + "." + SESSION_PATH_VERIFIER
                        + "(Ljava/lang/Object;ILjava/lang/Class;Z)V"), calls);
        WorldAuthoritySessionTransformer.verifyGuardedLevelStorage(rewritten);
    }

    @Test
    void refusesAnUnexpectedPinnedMinecraftBytecodeShape() {
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformLevelStorage(new byte[] {0, 1, 2}, 197));
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformLevelStorage(emptyLevelStorageClass(), 197));
    }

    @Test
    void postMixinVerifierRejectsAClassWithoutTheInstalledSessionAndReturnGuards() throws Exception {
        assertThrows(
                IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.verifyGuardedLevelStorage(levelStorageClass()));
    }

    @Test
    void constructedSessionDirectoryMustResolveToTheHeldAuthorityInode(@TempDir Path directory) throws Exception {
        Path authority = Files.createDirectory(directory.resolve("authority"));
        Path sameInode = authority.resolve(".");
        Path decoy = Files.createDirectory(directory.resolve("decoy"));

        WorldAuthoritySessionTransformer.verifySessionPathMatchesAuthority(
                new SessionPathFixture(sameInode), authority, WorldAuthoritySessionTransformer.NAMED_SYMBOLS);
        assertThrows(
                IllegalStateException.class,
                () -> WorldAuthoritySessionTransformer.verifySessionPathMatchesAuthority(
                        new SessionPathFixture(decoy), authority, WorldAuthoritySessionTransformer.NAMED_SYMBOLS));
        assertThrows(
                IllegalStateException.class,
                () -> WorldAuthoritySessionTransformer.verifySessionPathMatchesAuthority(
                        new Object(), authority, WorldAuthoritySessionTransformer.NAMED_SYMBOLS));
    }

    @Test
    void worldPathResolversMustRemainInsideTheHeldAuthority(@TempDir Path directory) throws Exception {
        Path authority = Files.createDirectory(directory.resolve("authority"));
        Path expectedWorldFile = authority.resolve("playerdata").resolve("player.dat");
        WorldAuthoritySessionTransformer.verifyPathRemainsWithinAuthority(expectedWorldFile, authority);
        assertThrows(
                IllegalStateException.class,
                () -> WorldAuthoritySessionTransformer.verifyPathRemainsWithinAuthority(
                        directory.resolve("decoy").resolve("player.dat"), authority));
        assertThrows(
                IllegalStateException.class,
                () -> WorldAuthoritySessionTransformer.verifyPathRemainsWithinAuthority(
                        authority.resolve("..").resolve("decoy").resolve("player.dat"), authority));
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
            byte[] levelStorage = classBytes.readAllBytes();
            assertDoesNotThrow(() -> WorldAuthoritySessionTransformer.verifyPinnedCreateSessionMethod(levelStorage));
            byte[] rewritten = WorldAuthoritySessionTransformer.transformLevelStorage(levelStorage, 197);
            assertNotNull(rewritten);
            WorldAuthoritySessionTransformer.verifyGuardedLevelStorage(rewritten);
        }
    }

    @Test
    void intermediaryLevelStorageUsesPinnedSymbolsForTheDescriptorGuard() throws Exception {
        byte[] rewritten = WorldAuthoritySessionTransformer.rewriteLevelStorageClass(
                intermediaryLevelStorageClass(),
                197,
                true,
                WorldAuthoritySessionTransformer.INTERMEDIARY_SYMBOLS);
        WorldAuthoritySessionTransformer.verifyGuardedLevelStorage(rewritten);
        var calls = new ArrayList<String>();
        new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"method_52236".equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor,
                            boolean isInterface) {
                        if ("net/minecraft/class_32$class_5143".equals(owner)
                                && "<init>".equals(calledName)) calls.add("session-constructor");
                        if ("net/minecraft/class_32".equals(owner)
                                && "$rsfabric$redirectWorldSessionPath$8_3".equals(calledName)) {
                            calls.add("path-guard");
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of("path-guard", "session-constructor"), calls);
    }

    private static byte[] intermediaryDedicatedServerClass(String bindOwner, String bindMethod) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "net/minecraft/class_3176", null,
                "java/lang/Object", null);
        MethodVisitor setup = writer.visitMethod(Opcodes.ACC_PROTECTED, "method_3823", "()Z", null, null);
        setup.visitCode();
        setup.visitInsn(Opcodes.ACONST_NULL);
        setup.visitInsn(Opcodes.ACONST_NULL);
        setup.visitIntInsn(Opcodes.BIPUSH, 255);
        setup.visitMethodInsn(Opcodes.INVOKEVIRTUAL, bindOwner, bindMethod,
                "(Ljava/net/InetAddress;I)V", false);
        setup.visitInsn(Opcodes.ICONST_1);
        setup.visitInsn(Opcodes.IRETURN);
        setup.visitMaxs(0, 1);
        setup.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] intermediaryLevelStorageClass() {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "net/minecraft/class_32", null,
                "java/lang/Object", null);
        MethodVisitor createSession = writer.visitMethod(Opcodes.ACC_PUBLIC, "method_52236",
                "(Ljava/lang/String;)Lnet/minecraft/class_32$class_5143;", null, null);
        createSession.visitCode();
        createSession.visitTypeInsn(Opcodes.NEW, "net/minecraft/class_32$class_5143");
        createSession.visitInsn(Opcodes.DUP);
        createSession.visitVarInsn(Opcodes.ALOAD, 0);
        createSession.visitVarInsn(Opcodes.ALOAD, 1);
        createSession.visitInsn(Opcodes.ACONST_NULL);
        createSession.visitMethodInsn(Opcodes.INVOKESPECIAL, "net/minecraft/class_32$class_5143", "<init>",
                "(Lnet/minecraft/class_32;Ljava/lang/String;Ljava/nio/file/Path;)V", false);
        createSession.visitInsn(Opcodes.ARETURN);
        createSession.visitMaxs(5, 2);
        createSession.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] levelStorageClass() throws Exception {
        try (InputStream classBytes = WorldAuthoritySessionTransformerTest.class
                .getClassLoader()
                .getResourceAsStream(LEVEL_STORAGE_CLASS + ".class")) {
            assertNotNull(classBytes, "pinned Minecraft LevelStorage class must be on the test classpath");
            return classBytes.readAllBytes();
        }
    }

    private static byte[] overwriteMethodBody(
            byte[] classBytes, String targetName, String targetDescriptor, int returnOpcode) {
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor output = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!targetName.equals(name) || !targetDescriptor.equals(descriptor)) return output;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitEnd() {
                        output.visitCode();
                        output.visitInsn(Opcodes.ACONST_NULL);
                        output.visitInsn(returnOpcode);
                        output.visitMaxs(1, 2);
                        output.visitEnd();
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] addUnrelatedMixinMembers(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visit(
                    int version,
                    int access,
                    String name,
                    String signature,
                    String superName,
                    String[] interfaces) {
                super.visit(
                        version,
                        access,
                        name,
                        "Ljava/lang/Object;Ljava/lang/AutoCloseable;",
                        superName,
                        interfaces);
            }

            @Override
            public void visitEnd() {
                var field = super.visitField(Opcodes.ACC_PRIVATE, "fabricRegistryState", "Ljava/util/Map;", null, null);
                field.visitEnd();
                MethodVisitor addedMethod = super.visitMethod(Opcodes.ACC_PRIVATE, "fabricSaveRegistryState", "()V", null, null);
                addedMethod.visitCode();
                addedMethod.visitInsn(Opcodes.RETURN);
                addedMethod.visitMaxs(0, 1);
                addedMethod.visitEnd();
                super.visitEnd();
            }
        }, 0);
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

    private static final class SessionPathFixture {
        private final Path directory;

        private SessionPathFixture(Path directory) {
            this.directory = directory;
        }
    }
}
