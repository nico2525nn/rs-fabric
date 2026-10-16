package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.IllegalClassFormatException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;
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
    private static final String REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";
    private static final String MINECRAFT_DEDICATED_SERVER_CLASS =
            "net/minecraft/server/dedicated/MinecraftDedicatedServer";
    private static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/util/ApiServices;"
                    + "Lnet/minecraft/server/WorldGenerationProgressListenerFactory;)V";
    private static final String SERVER_DONE_LOG_MESSAGE = "Done ({})! For help, type \"help\"";
    private static final String SLF4J_LOGGER_CLASS = "org/slf4j/Logger";
    private static final String SERVER_READY_REPORTER = "dev/rsfabric/bridge/Phase4NativeEventBridge";
    private static final String SERVER_PROPERTIES_REPORTER = "reportMinecraftServerPropertiesLoaded";
    private static final String SERVER_STARTUP_REPORTER = "reportMinecraftServerStartup";
    private static final String SERVER_DONE_REPORTER = "reportMinecraftServerDone";
    private static final String ABSTRACT_PROPERTIES_HANDLER_CLASS =
            "net/minecraft/server/dedicated/AbstractPropertiesHandler";

    @Test
    void rewritesOnlyTheResolvedSessionPathAndKeepsTheLogicalWorldNameArgument() throws Exception {
        int descriptor = 197;
        byte[] rewritten = WorldAuthoritySessionTransformer.transformLevelStorage(
                levelStorageClass(), descriptor, true);
        List<String> calls = new ArrayList<>();
        List<String> helperCalls = new ArrayList<>();
        List<Integer> constants = new ArrayList<>();
        List<Integer> loaderIdentityConstants = new ArrayList<>();
        List<Integer> postHelperStackOperations = new ArrayList<>();
        int[] helperDefinitions = {0};
        int[] helperReturnLocal = {-1};
        boolean[] pathWasDuplicatedForHelper = {false};
        boolean[] helperWasInvoked = {false};
        boolean[] resolvedPathWasProduced = {false};
        boolean[] logicalNameWasObserved = {false};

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
                        if (opcode == Opcodes.ALOAD && variable == 1 && !logicalNameWasObserved[0]) {
                            calls.add("logical-name");
                            logicalNameWasObserved[0] = true;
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
                        if (resolvedPathWasProduced[0]
                                && !helperWasInvoked[0]
                                && (opcode == Opcodes.ICONST_0 || opcode == Opcodes.ICONST_1)) {
                            loaderIdentityConstants.add(opcode);
                        }
                        if (resolvedPathWasProduced[0] && !helperWasInvoked[0] && opcode == Opcodes.DUP) {
                            pathWasDuplicatedForHelper[0] = true;
                        }
                        if (helperWasInvoked[0] && (opcode == Opcodes.SWAP || opcode == Opcodes.POP)) {
                            postHelperStackOperations.add(opcode);
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String method, String methodDescriptor, boolean isInterface) {
                        if (PATH_RESOLVER.equals(owner) && REDIRECT_HELPER.equals(method)) {
                            calls.add(owner + "." + method + methodDescriptor);
                            helperWasInvoked[0] = true;
                        }
                        if ("java/nio/file/Path".equals(owner) && "of".equals(method)) {
                            resolvedPathWasProduced[0] = true;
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
        assertVerifierAccepts(rewritten);
        assertEquals(1, helperDefinitions[0]);
        assertEquals(4, helperReturnLocal[0]);
        assertTrue(pathWasDuplicatedForHelper[0], "the original constructor Path must be duplicated for validation");
        assertEquals(List.of(Opcodes.SWAP, Opcodes.POP), postHelperStackOperations,
                "the original Path must be replaced by the validated Path");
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
    void instrumentsPinnedConstructorReturnAndUniqueMinecraftDoneLoggerCall() throws Exception {
        byte[] rewritten = WorldAuthoritySessionTransformer.transformDedicatedServerStartup(
                minecraftDedicatedServerSetupMethodClass(1));
        int[] reporterCalls = {0};
        int[] propertiesReporterCalls = {0};
        int[] directBridgeReporterCalls = {0};
        List<String> calls = new ArrayList<>();
        List<String> constructorCalls = new ArrayList<>();
        new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if ("<init>".equals(name) && SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR.equals(descriptor)) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        private boolean awaitingServerArgument;

                        @Override
                        public void visitVarInsn(int opcode, int variable) {
                            if (awaitingServerArgument && opcode == Opcodes.ALOAD && variable == 0) {
                                constructorCalls.add("this");
                                awaitingServerArgument = false;
                            }
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            if (SERVER_PROPERTIES_REPORTER.equals(value)) {
                                propertiesReporterCalls[0]++;
                                constructorCalls.add("properties-reporter");
                                awaitingServerArgument = true;
                            }
                        }

                        @Override
                        public void visitMethodInsn(
                                int opcode, String owner, String method, String methodDescriptor,
                                boolean isInterface) {
                            if ("java/lang/reflect/Method".equals(owner) && "invoke".equals(method)) {
                                constructorCalls.add("system-bridge-invoke");
                            }
                            if (SERVER_READY_REPORTER.equals(owner)
                                    && SERVER_PROPERTIES_REPORTER.equals(method)) {
                                directBridgeReporterCalls[0]++;
                            }
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) constructorCalls.add("return");
                        }
                    };
                }
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    private String awaitingServerArgument;

                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        if (awaitingServerArgument != null && opcode == Opcodes.ALOAD && variable == 0) {
                            calls.add(awaitingServerArgument);
                            awaitingServerArgument = null;
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        if (SERVER_STARTUP_REPORTER.equals(value)) {
                            calls.add("startup-reporter-target");
                            awaitingServerArgument = "startup-this";
                        }
                        if (SERVER_DONE_REPORTER.equals(value)) {
                            calls.add("done-reporter-target");
                            awaitingServerArgument = "server-this";
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String method, String methodDescriptor,
                            boolean isInterface) {
                        if (SLF4J_LOGGER_CLASS.equals(owner)
                                && "info".equals(method)
                                && "(Ljava/lang/String;Ljava/lang/Object;)V".equals(methodDescriptor)) {
                            calls.add("logger");
                        }
                        if ("java/lang/reflect/Method".equals(owner) && "invoke".equals(method)) {
                            reporterCalls[0]++;
                            calls.add("system-bridge-invoke");
                        }
                        if (SERVER_READY_REPORTER.equals(owner)
                                && (SERVER_DONE_REPORTER.equals(method) || SERVER_STARTUP_REPORTER.equals(method))) {
                            directBridgeReporterCalls[0]++;
                        }
                    }
                };
            }
        }, 0);
        assertTrue(calls.indexOf("startup-reporter-target") >= 0);
        assertEquals(1, propertiesReporterCalls[0]);
        int propertiesReporterIndex = constructorCalls.indexOf("properties-reporter");
        assertTrue(propertiesReporterIndex >= 0);
        assertEquals("this", constructorCalls.get(propertiesReporterIndex + 1));
        assertEquals("system-bridge-invoke", constructorCalls.get(propertiesReporterIndex + 2));
        assertEquals("return", constructorCalls.get(constructorCalls.size() - 1));
        assertEquals(2, reporterCalls[0]);
        assertEquals(0, directBridgeReporterCalls[0]);
        assertEquals(List.of(
                "startup-reporter-target",
                "startup-this",
                "system-bridge-invoke",
                "logger",
                "done-reporter-target",
                "server-this",
                "system-bridge-invoke"), calls);
    }

    @Test
    void rejectsAnAmbiguousOrChangedMinecraftStartupShape() {
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformDedicatedServerStartup(new byte[] {0, 1, 2}));
        byte[] missingDoneCall = minecraftDedicatedServerSetupMethodClass(0);
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformDedicatedServerStartup(missingDoneCall));
        byte[] ambiguousDoneCall = minecraftDedicatedServerSetupMethodClass(2);
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformDedicatedServerStartup(ambiguousDoneCall));
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformDedicatedServerStartup(
                        minecraftDedicatedServerClass(1, "()V")));
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformDedicatedServerStartup(
                        minecraftDedicatedServerClass(0, SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR)));
        assertThrows(IllegalClassFormatException.class,
                () -> WorldAuthoritySessionTransformer.transformDedicatedServerStartup(
                        minecraftDedicatedServerClass(2, SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR)));
    }

    @Test
    void pinnedMinecraft1201DedicatedServerMatchesTheConstructorAndDoneHooks() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/MinecraftDedicatedServer.class")) {
            assertNotNull(classBytes,
                    "pinned Minecraft 1.20.1 MinecraftDedicatedServer class must be on the test classpath");
            byte[] rewritten = WorldAuthoritySessionTransformer.transformDedicatedServerStartup(
                    classBytes.readAllBytes());
            assertNotNull(rewritten);
        }
    }

    @Test
    void pinnedPropertiesHandlerParsesOnlyVerifiedRawPromotionSnapshots() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/AbstractPropertiesHandler.class")) {
            assertNotNull(classBytes,
                    "pinned Minecraft 1.20.1 AbstractPropertiesHandler class must be on the test classpath");
            byte[] rewritten = WorldAuthoritySessionTransformer.transformAbstractPropertiesHandler(
                    classBytes.readAllBytes());
            List<String> loadCalls = new ArrayList<>();
            new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!"loadProperties".equals(name)
                            || !"(Ljava/nio/file/Path;)Ljava/util/Properties;".equals(descriptor)) {
                        return method;
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            loadCalls.add(owner + "." + calledName + calledDescriptor);
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                        }
                    };
                }
            }, 0);

            assertTrue(loadCalls.contains(
                    "dev/rsfabric/bridge/Phase4NativeEventBridge.openPromotionServerPropertiesInputStream"
                            + "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;"));
            assertTrue(loadCalls.contains(
                    "dev/rsfabric/bridge/Phase4NativeEventBridge.openPromotionServerPropertiesReader"
                            + "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;"));
            assertTrue(loadCalls.stream().noneMatch(call -> call.startsWith("java/nio/file/Files.new")),
                    "Minecraft must consume only the verified byte snapshots, including the encoding fallback");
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
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/String");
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

    private static void assertVerifierAccepts(byte[] classBytes) {
        StringWriter diagnostics = new StringWriter();
        CheckClassAdapter.verify(
                new ClassReader(classBytes),
                WorldAuthoritySessionTransformerTest.class.getClassLoader(),
                false,
                new PrintWriter(diagnostics));
        assertTrue(diagnostics.toString().isBlank(), diagnostics.toString());
    }

    private static byte[] minecraftDedicatedServerSetupMethodClass(int doneLoggerCalls) {
        return minecraftDedicatedServerClass(1, SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR, doneLoggerCalls);
    }

    private static byte[] minecraftDedicatedServerClass(int constructorCount, String constructorDescriptor) {
        return minecraftDedicatedServerClass(constructorCount, constructorDescriptor, 1);
    }

    private static byte[] minecraftDedicatedServerClass(
            int constructorCount, String constructorDescriptor, int doneLoggerCalls) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC,
                MINECRAFT_DEDICATED_SERVER_CLASS, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "LOGGER",
                "L" + SLF4J_LOGGER_CLASS + ";", null, null).visitEnd();
        for (int i = 0; i < constructorCount; i++) {
            var constructor = writer.visitMethod(
                    Opcodes.ACC_PUBLIC, "<init>", constructorDescriptor, null, null);
            constructor.visitCode();
            constructor.visitVarInsn(Opcodes.ALOAD, 0);
            constructor.visitMethodInsn(
                    Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            constructor.visitInsn(Opcodes.RETURN);
            constructor.visitMaxs(1, 9);
            constructor.visitEnd();
        }
        var method = writer.visitMethod(Opcodes.ACC_PUBLIC, "setupServer", "()Z", null, null);
        method.visitCode();
        for (int i = 0; i < doneLoggerCalls; i++) {
            method.visitFieldInsn(Opcodes.GETSTATIC, MINECRAFT_DEDICATED_SERVER_CLASS,
                    "LOGGER", "L" + SLF4J_LOGGER_CLASS + ";");
            method.visitLdcInsn(SERVER_DONE_LOG_MESSAGE);
            method.visitVarInsn(Opcodes.ALOAD, 8);
            method.visitMethodInsn(
                    Opcodes.INVOKEINTERFACE,
                    SLF4J_LOGGER_CLASS,
                    "info",
                    "(Ljava/lang/String;Ljava/lang/Object;)V",
                    true);
        }
        method.visitInsn(Opcodes.ICONST_1);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(3, 9);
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
