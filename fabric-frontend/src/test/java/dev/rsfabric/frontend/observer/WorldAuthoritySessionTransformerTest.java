package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.IllegalClassFormatException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.util.CheckClassAdapter;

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
        List<String> reporterNames = new ArrayList<>();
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
                            public void visitFieldInsn(int opcode, String owner, String field, String fieldDescriptor) {
                                lastReferenceLoad = -1;
                                helperCalls.add(owner + "." + field + fieldDescriptor);
                            }

                            @Override
                            public void visitLdcInsn(Object value) {
                                lastReferenceLoad = -1;
                                if (value instanceof String string) helperCalls.add("constant:" + string);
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
                        if ("reportVerifiedRedirectReady".equals(value)) {
                            reporterNames.add((String) value);
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        // The Session receipt is reflected in the reporter name below.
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
        assertEquals(List.of("reportVerifiedRedirectReady"), reporterNames);
        assertTrue(helperCalls.contains(
                "java/nio/file/Files.isDirectory(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"));
        assertTrue(helperCalls.contains(
                "java/nio/file/Files.isSameFile(Ljava/nio/file/Path;Ljava/nio/file/Path;)Z"));
        assertTrue(helperCalls.contains(
                "constant:resolved Minecraft world path does not match inherited authority inode"));
        assertTrue(helperCalls.contains("constant:dev.rsfabric.bridge.Phase8ServerReadinessBridge"));
        assertTrue(helperCalls.contains("constant:abortWorldPathSession"));
        assertTrue(helperCalls.contains("java/lang/ClassLoader.getSystemClassLoader()Ljava/lang/ClassLoader;"));
        assertTrue(helperCalls.contains(
                "java/lang/Class.forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;"));
        assertTrue(helperCalls.contains(
                "java/lang/Class.getMethod(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;"));
        String systemBridgeCall =
                "java/lang/reflect/Method.invoke(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;";
        assertTrue(helperCalls.contains(systemBridgeCall));
        assertTrue(helperCalls.indexOf(systemBridgeCall)
                        < helperCalls.indexOf("java/lang/IllegalStateException.<init>(Ljava/lang/String;)V"),
                "the system-loaded authenticated bridge rejects the path before fallback logging");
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
            byte[] original = classBytes.readAllBytes();
            assertEquals(1, PinnedMinecraft1201Methods.fingerprintsForClass(
                    PinnedMinecraft1201Methods.LEVEL_STORAGE, original).size());
            byte[] rewritten = WorldAuthoritySessionTransformer.transformLevelStorage(original, 197);
            assertNotNull(rewritten);
        }
    }

    @Test
    void worldPathPinsCoverEveryMethodAndRejectAddedMethods() throws Exception {
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.LEVEL_STORAGE_SESSION,
                "net/minecraft/world/level/storage/LevelStorage$Session.class",
                "getWorldDirectory",
                "(Lnet/minecraft/registry/RegistryKey;)Ljava/nio/file/Path;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.LEVEL_STORAGE_LEVEL_SAVE,
                "net/minecraft/world/level/storage/LevelStorage$LevelSave.class",
                "getPath",
                "(Lnet/minecraft/util/WorldSavePath;)Ljava/nio/file/Path;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.SESSION_LOCK,
                "net/minecraft/world/level/storage/SessionLock.class",
                "create",
                PinnedMinecraft1201Methods.SESSION_LOCK_CREATE_DESCRIPTOR);
    }

    @Test
    void serverPropertiesNormalizationAndEffectiveValueClassesAreFullyPinned() throws Exception {
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.ABSTRACT_PROPERTIES_HANDLER,
                "net/minecraft/server/dedicated/AbstractPropertiesHandler.class",
                "loadProperties",
                "(Ljava/nio/file/Path;)Ljava/util/Properties;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.SERVER_PROPERTIES_HANDLER,
                "net/minecraft/server/dedicated/ServerPropertiesHandler.class",
                "parseDataPackSettings",
                "(Ljava/lang/String;Ljava/lang/String;)Lnet/minecraft/resource/DataPackSettings;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.SERVER_PROPERTIES_LOADER,
                "net/minecraft/server/dedicated/ServerPropertiesLoader.class",
                "getPropertiesHandler",
                "()Lnet/minecraft/server/dedicated/ServerPropertiesHandler;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.SERVER_WORLD_GEN_PROPERTIES,
                "net/minecraft/server/dedicated/ServerPropertiesHandler$WorldGenProperties.class",
                "createDimensionsRegistryHolder",
                "(Lnet/minecraft/registry/DynamicRegistryManager;)"
                        + "Lnet/minecraft/world/dimension/DimensionOptionsRegistryHolder;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.SERVER_PROPERTY_ACCESSOR,
                "net/minecraft/server/dedicated/AbstractPropertiesHandler$PropertyAccessor.class",
                "get",
                "()Ljava/lang/Object;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.SERVER_RESOURCE_PACK_PROPERTIES,
                "net/minecraft/server/MinecraftServer$ServerResourcePackProperties.class",
                "url",
                "()Ljava/lang/String;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.DATA_PACK_SETTINGS,
                "net/minecraft/resource/DataPackSettings.class",
                "getEnabled",
                "()Ljava/util/List;");
        assertWholeClassPinRejectsMethodAndMethodSetChanges(
                PinnedMinecraft1201Methods.GENERATOR_OPTIONS,
                "net/minecraft/world/gen/GeneratorOptions.class",
                "getSeed",
                "()J");
    }

    private void assertWholeClassPinRejectsMethodAndMethodSetChanges(
            String className, String resourceName, String methodName, String methodDescriptor) throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(resourceName)) {
            assertNotNull(classBytes, "pinned Minecraft class must be on the test classpath: " + resourceName);
            byte[] original = classBytes.readAllBytes();
            var baseline = PinnedMinecraft1201Methods.fingerprintsForClass(className, original);
            assertEquals(List.of(className + "#<full-class>()V"), baseline.keySet().stream().toList());
            if (PinnedMinecraft1201Methods.DATA_PACK_SETTINGS.equals(className)
                    || PinnedMinecraft1201Methods.ABSTRACT_PROPERTIES_HANDLER.equals(className)
                    || PinnedMinecraft1201Methods.SERVER_PROPERTIES_HANDLER.equals(className)
                    || PinnedMinecraft1201Methods.SERVER_PROPERTY_ACCESSOR.equals(className)
                    || PinnedMinecraft1201Methods.GENERATOR_OPTIONS.equals(className)
                    || PinnedMinecraft1201Methods.SERVER_WORLD_GEN_PROPERTIES.equals(className)
                    || PinnedMinecraft1201Methods.LEVEL_STORAGE_SESSION.equals(className)
                    || PinnedMinecraft1201Methods.SESSION_LOCK.equals(className)) {
                assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(className, original),
                        "pre-Mixin bytes are not the pinned Fabric runtime class: " + className);
            } else {
                assertTrue(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(className, original),
                        "the Minecraft 1.20.1 baseline must match its reviewed whole-class pin: " + className);
            }

            byte[] changedPathMethod = changeMethodBytecode(original, methodName, methodDescriptor);
            assertNotEquals(
                    baseline,
                    PinnedMinecraft1201Methods.fingerprintsForClass(className, changedPathMethod),
                    "a change to a path-critical method must invalidate the whole-class pin: " + methodName);

            byte[] addedMethod = addVoidMethod(original, "rsfabric$unexpectedPathMethod");
            assertNotEquals(
                    baseline,
                    PinnedMinecraft1201Methods.fingerprintsForClass(className, addedMethod),
                    "an added method must invalidate the whole-class pin: " + className);
        }
    }

    private static byte[] addVoidMethod(byte[] original, String methodName) {
        return addTypedMethod(original, methodName, "()V");
    }

    private static byte[] addTypedMethod(byte[] original, String methodName, String descriptor) {
        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitEnd() {
                MethodVisitor method = super.visitMethod(Opcodes.ACC_PUBLIC, methodName, descriptor, null, null);
                method.visitCode();
                Type returnType = Type.getReturnType(descriptor);
                switch (returnType.getSort()) {
                    case Type.VOID -> method.visitInsn(Opcodes.RETURN);
                    case Type.BOOLEAN, Type.BYTE, Type.CHAR, Type.SHORT, Type.INT -> {
                        method.visitInsn(Opcodes.ICONST_0);
                        method.visitInsn(Opcodes.IRETURN);
                    }
                    case Type.LONG -> {
                        method.visitInsn(Opcodes.LCONST_0);
                        method.visitInsn(Opcodes.LRETURN);
                    }
                    case Type.FLOAT -> {
                        method.visitInsn(Opcodes.FCONST_0);
                        method.visitInsn(Opcodes.FRETURN);
                    }
                    case Type.DOUBLE -> {
                        method.visitInsn(Opcodes.DCONST_0);
                        method.visitInsn(Opcodes.DRETURN);
                    }
                    case Type.ARRAY, Type.OBJECT -> {
                        method.visitInsn(Opcodes.ACONST_NULL);
                        method.visitInsn(Opcodes.ARETURN);
                    }
                    default -> throw new IllegalArgumentException("unsupported test return type: " + returnType);
                }
                method.visitMaxs(0, 0);
                method.visitEnd();
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    @Test
    void pinnedMinecraft1201DedicatedServerMatchesThePrivateReadinessHooks() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/MinecraftDedicatedServer.class")) {
            assertNotNull(classBytes,
                    "pinned Minecraft 1.20.1 MinecraftDedicatedServer class must be on the test classpath");
            byte[] original = classBytes.readAllBytes();
            var dedicatedServerFingerprints = PinnedMinecraft1201Methods.fingerprintsForClass(
                    PinnedMinecraft1201Methods.DEDICATED_SERVER, original);
            assertEquals(4, dedicatedServerFingerprints.size());
            assertEquals(
                    "3ef287e82a94b2d5fbabc4a7f20775850c7e20abaa7e379124b77ad5749030a9",
                    dedicatedServerFingerprints.get("net/minecraft/server/dedicated/MinecraftDedicatedServer#exit()V"));
            byte[] rewritten = WorldAuthoritySessionTransformer.transformDedicatedServerStartup(original);
            assertNotNull(rewritten);
            assertTrue(rewritten.length > original.length,
                    "the pinned class must contain constructor, setup, and Done readiness injections");
            List<String> readinessReporters = setupReadinessReporters(rewritten);
            assertEquals(3, readinessReporters.stream().filter("reportServerStartup"::equals).count());
            assertEquals(1, readinessReporters.stream()
                    .filter("reportServerDoneAndStopOnFailure"::equals)
                    .count());
            assertEquals(
                    setupServerIntegerReturnCount(original) - 1,
                    readinessReporters.stream().filter("clearServerStartupState"::equals).count(),
                    "every non-ready return must clear the thread-confined startup context");
            assertDoneReporterFollowsDoneLogAndPrecedesTheOnlyRemainingReturn(rewritten);
            assertServerBindIsProvedOnBothSidesOfThePinnedCall(rewritten);
            assertTrue(setupMethodContainsConstant(rewritten, "assertVerifiedServerNetworkBind"),
                    "the actual bind receiver, address, and port must be checked immediately before bind");
            assertTrue(setupMethodContainsConstant(rewritten, "assertServerNetworkBindCompleted"),
                    "the actual Netty channel must be checked immediately after bind returns");
            assertVerifiesWithAsm(rewritten);
        }
    }

    private static void assertServerBindIsProvedOnBothSidesOfThePinnedCall(byte[] classBytes) {
        List<String> events = new ArrayList<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if ("assertVerifiedServerNetworkBind".equals(value)) events.add("pre-bind-check");
                        if ("assertServerNetworkBindCompleted".equals(value)) events.add("post-bind-check");
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor,
                            boolean isInterface) {
                        if ("net/minecraft/server/ServerNetworkIo".equals(owner)
                                && "bind".equals(calledName)
                                && "(Ljava/net/InetAddress;I)V".equals(calledDescriptor)) {
                            events.add("netty-bind-call");
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of("pre-bind-check", "netty-bind-call", "post-bind-check"), events,
                "the preflight must bracket the exact pinned bind call with a completed-channel proof");
    }

    private static void assertDoneReporterFollowsDoneLogAndPrecedesTheOnlyRemainingReturn(byte[] classBytes) {
        List<String> events = new ArrayList<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean doneMessageSeen;

                    @Override
                    public void visitLdcInsn(Object value) {
                        if ("Done ({})! For help, type \"help\"".equals(value)) {
                            doneMessageSeen = true;
                        }
                        if ("reportServerDoneAndStopOnFailure".equals(value)) {
                            events.add("done-reporter");
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor,
                            boolean isInterface) {
                        if (doneMessageSeen
                                && "org/slf4j/Logger".equals(owner)
                                && "info".equals(calledName)
                                && "(Ljava/lang/String;Ljava/lang/Object;)V".equals(calledDescriptor)) {
                            events.add("done-log");
                            doneMessageSeen = false;
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.IRETURN) events.add("return");
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        int doneLog = events.indexOf("done-log");
        int reporter = events.indexOf("done-reporter");
        assertTrue(doneLog >= 0 && reporter > doneLog,
                "the private Done receipt must be injected after Minecraft's actual Done log call");
        assertEquals(1, events.subList(reporter + 1, events.size()).stream()
                .filter("return"::equals).count(),
                "the Done receipt must be adjacent to the sole setupServer return after the Done log");
    }

    @Test
    void pinnedMinecraftMainPreflightsTheShutdownHookBeforeStartingMinecraft() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream("net/minecraft/server/Main.class")) {
            assertNotNull(classBytes, "pinned Minecraft 1.20.1 Main class must be on the test classpath");
            byte[] original = classBytes.readAllBytes();
            assertNotEquals(
                    PinnedMinecraft1201Methods.expectedFingerprintsForClass(PinnedMinecraft1201Methods.SERVER_MAIN),
                    PinnedMinecraft1201Methods.fingerprintsForClass(
                            PinnedMinecraft1201Methods.SERVER_MAIN, original),
                    "the runtime pin must describe the selected Main control methods and fixed Fabric callbacks");
            assertEquals(6, PinnedMinecraft1201Methods.expectedFingerprintsForClass(
                    PinnedMinecraft1201Methods.SERVER_MAIN).size(),
                    "the selected Main methods include the factory and fixed GameTest/data-generation callbacks");
            assertTrue(PinnedMinecraft1201Methods.hasShutdownHookRegistration(original),
                    "the vanilla Main baseline still proves the hook ordering shape");
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.SERVER_MAIN, original),
                    "pre-Mixin Main bytes must not be admitted as the pinned Fabric runtime class");
            byte[] removedAfterRegistration = removeShutdownHookAfterRegistration(original);
            assertTrue(PinnedMinecraft1201Methods.hasShutdownHookRegistration(removedAfterRegistration),
                    "the shape-only check cannot prove that the hook remains registered later");
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.SERVER_MAIN, removedAfterRegistration),
                    "the production pin must reject Runtime.removeShutdownHook after registration");
            byte[] changedFactory = changeMethodBytecode(
                    original, "method_29734", PinnedMinecraft1201Methods.MAIN_FACTORY_METHOD_DESCRIPTOR);
            assertTrue(PinnedMinecraft1201Methods.hasShutdownHookRegistration(changedFactory));
            assertNotEquals(
                    PinnedMinecraft1201Methods.expectedFingerprintsForClass(PinnedMinecraft1201Methods.SERVER_MAIN),
                    PinnedMinecraft1201Methods.fingerprintsForClass(
                            PinnedMinecraft1201Methods.SERVER_MAIN, changedFactory));
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.SERVER_MAIN, changedFactory),
                    "the production pin must reject a changed Main server factory body");
            byte[] redirectedFactory = redirectMainFactoryHandle(original);
            assertTrue(PinnedMinecraft1201Methods.hasShutdownHookRegistration(redirectedFactory));
            assertNotEquals(
                    PinnedMinecraft1201Methods.expectedFingerprintsForClass(PinnedMinecraft1201Methods.SERVER_MAIN),
                    PinnedMinecraft1201Methods.fingerprintsForClass(
                            PinnedMinecraft1201Methods.SERVER_MAIN, redirectedFactory));
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.SERVER_MAIN, redirectedFactory),
                    "the production pin must reject a changed invokedynamic server factory handle");
            assertTrue(PinnedMinecraft1201Methods.hasShutdownHookRegistration(original),
                    "Main.main must register its own pinned Main$1 stop(true) instance");
            assertFalse(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            removeShutdownHookRegistration(original)),
                    "removing Runtime.addShutdownHook must invalidate the startup shape");
            assertFalse(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            overwriteShutdownHookLocal(original)),
                    "overwriting the saved shutdown hook before registration must invalidate the startup shape");
            assertTrue(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            branchAfterShutdownHookRegistration(original)),
                    "a branch after the already-registered hook does not bypass startup readiness");
            assertFalse(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            branchOutOfShutdownHookReadinessSpan(original)),
                    "a branch from inside server startup directly past hook registration must be rejected");
            assertFalse(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            tableSwitchOutOfShutdownHookReadinessSpan(original)),
                    "a tableswitch from inside server startup past hook registration must be rejected");
            assertFalse(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            lookupSwitchOutOfShutdownHookReadinessSpan(original)),
                    "a lookupswitch from inside server startup past hook registration must be rejected");
            assertFalse(PinnedMinecraft1201Methods.hasShutdownHookRegistration(
                            exceptionOutOfShutdownHookReadinessSpan(original)),
                    "an exception handler covering startup and hook registration must be rejected");
            byte[] rewritten = WorldAuthoritySessionTransformer.transformServerMainStartup(original);
            List<String> calls = new ArrayList<>();
            new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    if (!"main".equals(name) || !PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(descriptor)) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String method,
                                String methodDescriptor,
                                boolean isInterface) {
                            calls.add(owner + "." + method + methodDescriptor);
                        }
                    };
                }
            }, 0);
            int shutdownHookPreflight = calls.indexOf(
                    "java/lang/Class.forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
            int serverStart = calls.indexOf(
                    "net/minecraft/server/MinecraftServer.startServer(Ljava/util/function/Function;)Lnet/minecraft/server/MinecraftServer;");
            assertTrue(shutdownHookPreflight >= 0, "Main.main must pre-load Main$1 through its defining loader");
            assertTrue(serverStart > shutdownHookPreflight,
                    "the post-Mixin shutdown hook must be verified before the Minecraft server thread starts");
            assertVerifiesWithAsm(rewritten);
        }
    }

    @Test
    void mainMixinTemporaryLocalRenumberingKeepsSemanticFingerprintStable() {
        String mainKey = PinnedMinecraft1201Methods.SERVER_MAIN
                + "#main" + PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR;
        var first = PinnedMinecraft1201Methods.fingerprintMethods(
                mainWithTemporaryLocals(37, 38, false), List.of(mainKey));
        var renumbered = PinnedMinecraft1201Methods.fingerprintMethods(
                mainWithTemporaryLocals(38, 37, false), List.of(mainKey));
        var changedUseOrder = PinnedMinecraft1201Methods.fingerprintMethods(
                mainWithTemporaryLocals(38, 37, true), List.of(mainKey));
        assertEquals(first, renumbered,
                "equivalent Fabric Mixin orders may allocate callback locals in different JVM slots");
        assertNotEquals(first, changedUseOrder,
                "canonical local names must still distinguish changed callback-local data flow");
    }

    private static byte[] mainWithTemporaryLocals(
            int dataCallbackLocal, int gameTestCallbackLocal, boolean reverseUseOrder) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC,
                PinnedMinecraft1201Methods.SERVER_MAIN, null, "java/lang/Object", null);
        MethodVisitor main = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "main",
                PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR,
                null,
                null);
        main.visitCode();
        main.visitInsn(Opcodes.ACONST_NULL);
        main.visitVarInsn(Opcodes.ASTORE, dataCallbackLocal);
        main.visitInsn(Opcodes.ACONST_NULL);
        main.visitVarInsn(Opcodes.ASTORE, gameTestCallbackLocal);
        main.visitVarInsn(Opcodes.ALOAD, reverseUseOrder ? gameTestCallbackLocal : dataCallbackLocal);
        main.visitInsn(Opcodes.POP);
        main.visitVarInsn(Opcodes.ALOAD, reverseUseOrder ? dataCallbackLocal : gameTestCallbackLocal);
        main.visitInsn(Opcodes.POP);
        main.visitInsn(Opcodes.RETURN);
        main.visitMaxs(1, Math.max(dataCallbackLocal, gameTestCallbackLocal) + 1);
        main.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] removeShutdownHookRegistration(byte[] original) {
        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"main".equals(name) || !PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(descriptor)) {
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
                        if (opcode == Opcodes.INVOKEVIRTUAL
                                && "java/lang/Runtime".equals(owner)
                                && "addShutdownHook".equals(calledName)
                                && "(Ljava/lang/Thread;)V".equals(calledDescriptor)) {
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] removeShutdownHookAfterRegistration(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode registration = findShutdownHookRegistration(main);
        AbstractInsnNode hookLoad = registration.getPrevious();
        if (!(hookLoad instanceof VarInsnNode hookVariable) || hookVariable.getOpcode() != Opcodes.ALOAD) {
            throw new AssertionError("vanilla hook registration has no preceding hook local load");
        }
        InsnList removal = new InsnList();
        removal.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC, "java/lang/Runtime", "getRuntime", "()Ljava/lang/Runtime;", false));
        removal.add(new VarInsnNode(Opcodes.ALOAD, hookVariable.var));
        removal.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Runtime",
                "removeShutdownHook",
                "(Ljava/lang/Thread;)Z",
                false));
        removal.add(new InsnNode(Opcodes.POP));
        main.instructions.insert(registration, removal);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] redirectMainFactoryHandle(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        int replacements = 0;
        for (AbstractInsnNode instruction = main.instructions.getFirst(); instruction != null;
                instruction = instruction.getNext()) {
            if (!(instruction instanceof InvokeDynamicInsnNode dynamic)) continue;
            Object[] arguments = dynamic.bsmArgs.clone();
            for (int index = 0; index < arguments.length; index++) {
                if (arguments[index] instanceof Handle handle
                        && PinnedMinecraft1201Methods.SERVER_MAIN.equals(handle.getOwner())
                        && "method_29734".equals(handle.getName())
                        && PinnedMinecraft1201Methods.MAIN_FACTORY_METHOD_DESCRIPTOR.equals(handle.getDesc())) {
                    arguments[index] = new Handle(
                            handle.getTag(),
                            handle.getOwner(),
                            "method_28126",
                            "()Z",
                            handle.isInterface());
                    replacements++;
                }
            }
            if (replacements > 0) {
                main.instructions.set(instruction, new InvokeDynamicInsnNode(
                        dynamic.name, dynamic.desc, dynamic.bsm, arguments));
                break;
            }
        }
        if (replacements != 1) throw new AssertionError("vanilla Main factory handle was not unique");
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] overwriteShutdownHookLocal(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode registration = findShutdownHookRegistration(main);
        AbstractInsnNode hookLoad = registration.getPrevious();
        if (!(hookLoad instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD) {
            throw new AssertionError("vanilla hook registration has no preceding hook local load");
        }
        InsnList overwrite = new InsnList();
        overwrite.add(new InsnNode(Opcodes.ACONST_NULL));
        overwrite.add(new VarInsnNode(Opcodes.ASTORE, load.var));
        main.instructions.insertBefore(hookLoad, overwrite);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] branchAfterShutdownHookRegistration(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode registration = findShutdownHookRegistration(main);
        LabelNode skippedHook = new LabelNode();
        main.instructions.insert(registration, skippedHook);
        main.instructions.insert(new JumpInsnNode(Opcodes.GOTO, skippedHook));
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] branchOutOfShutdownHookReadinessSpan(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode serverStart = findServerStart(main);
        MethodInsnNode registration = findShutdownHookRegistration(main);
        AbstractInsnNode serverStore = serverStart.getNext().getNext();
        LabelNode afterRegistration = new LabelNode();
        main.instructions.insert(registration, afterRegistration);
        main.instructions.insert(serverStore, new JumpInsnNode(Opcodes.GOTO, afterRegistration));
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] tableSwitchOutOfShutdownHookReadinessSpan(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode serverStart = findServerStart(main);
        MethodInsnNode registration = findShutdownHookRegistration(main);
        AbstractInsnNode serverStore = serverStart.getNext().getNext();
        LabelNode afterRegistration = new LabelNode();
        main.instructions.insert(registration, afterRegistration);
        InsnList switchSequence = new InsnList();
        switchSequence.add(new InsnNode(Opcodes.ICONST_0));
        switchSequence.add(new TableSwitchInsnNode(0, 0, afterRegistration, afterRegistration));
        main.instructions.insert(serverStore, switchSequence);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] lookupSwitchOutOfShutdownHookReadinessSpan(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode serverStart = findServerStart(main);
        MethodInsnNode registration = findShutdownHookRegistration(main);
        AbstractInsnNode serverStore = serverStart.getNext().getNext();
        LabelNode afterRegistration = new LabelNode();
        main.instructions.insert(registration, afterRegistration);
        InsnList switchSequence = new InsnList();
        switchSequence.add(new InsnNode(Opcodes.ICONST_0));
        switchSequence.add(new LookupSwitchInsnNode(afterRegistration, new int[] {0},
                new LabelNode[] {afterRegistration}));
        main.instructions.insert(serverStore, switchSequence);
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static byte[] exceptionOutOfShutdownHookReadinessSpan(byte[] original) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(original).accept(type, 0);
        MethodNode main = type.methods.stream()
                .filter(method -> "main".equals(method.name)
                        && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                .findFirst()
                .orElseThrow();
        MethodInsnNode serverStart = findServerStart(main);
        MethodInsnNode registration = findShutdownHookRegistration(main);
        LabelNode protectedStart = new LabelNode();
        LabelNode protectedEnd = new LabelNode();
        LabelNode handler = new LabelNode();
        main.instructions.insertBefore(serverStart, protectedStart);
        main.instructions.insert(registration, protectedEnd);
        main.instructions.add(handler);
        main.instructions.add(new InsnNode(Opcodes.POP));
        main.instructions.add(new InsnNode(Opcodes.RETURN));
        main.tryCatchBlocks.add(new TryCatchBlockNode(
                protectedStart, protectedEnd, handler, "java/lang/Throwable"));
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        type.accept(writer);
        return writer.toByteArray();
    }

    private static MethodInsnNode findServerStart(MethodNode main) {
        for (AbstractInsnNode instruction = main.instructions.getFirst(); instruction != null;
                instruction = instruction.getNext()) {
            if (instruction instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC
                    && "net/minecraft/server/MinecraftServer".equals(call.owner)
                    && "startServer".equals(call.name)
                    && PinnedMinecraft1201Methods.START_SERVER_DESCRIPTOR.equals(call.desc)) {
                return call;
            }
        }
        throw new AssertionError("vanilla Main.main has no MinecraftServer.startServer call");
    }

    private static MethodInsnNode findShutdownHookRegistration(MethodNode main) {
        for (AbstractInsnNode instruction = main.instructions.getFirst(); instruction != null;
                instruction = instruction.getNext()) {
            if (instruction instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKEVIRTUAL
                    && "java/lang/Runtime".equals(call.owner)
                    && "addShutdownHook".equals(call.name)
                    && "(Ljava/lang/Thread;)V".equals(call.desc)) {
                return call;
            }
        }
        throw new AssertionError("vanilla Main.main has no shutdown hook registration");
    }

    private static void assertVerifiesWithAsm(byte[] classBytes) {
        StringWriter diagnostics = new StringWriter();
        CheckClassAdapter.verify(
                new ClassReader(classBytes),
                WorldAuthoritySessionTransformerTest.class.getClassLoader(),
                false,
                new PrintWriter(diagnostics));
        assertTrue(diagnostics.toString().isBlank(), diagnostics.toString());
    }

    @Test
    void pinnedMinecraft1201GracefulStopControlRejectsBytecodeChanges() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/MinecraftServer.class")) {
            assertNotNull(classBytes, "pinned Minecraft 1.20.1 MinecraftServer class must be on the test classpath");
            byte[] original = classBytes.readAllBytes();
            var originalFingerprints = PinnedMinecraft1201Methods.fingerprintsForClass(
                    PinnedMinecraft1201Methods.MINECRAFT_SERVER, original);
            assertEquals(10, originalFingerprints.size(),
                    "the direct lifecycle methods, world accessors, and world-load path must be pinned");
            for (String[] method : List.of(
                    new String[] {"stop", "(Z)V"},
                    new String[] {"runServer", "()V"},
                    new String[] {"shutdown", "()V"},
                    new String[] {"save", "(ZZZ)Z"},
                    new String[] {"saveAll", "(ZZZ)Z"},
                    new String[] {"getNetworkIo", "()Lnet/minecraft/server/ServerNetworkIo;"},
                    new String[] {"getWorlds", "()Ljava/lang/Iterable;"},
                    new String[] {"startServer", PinnedMinecraft1201Methods.START_SERVER_DESCRIPTOR},
                    new String[] {"loadWorld", "()V"})) {
                assertNotEquals(originalFingerprints, PinnedMinecraft1201Methods.fingerprintsForClass(
                                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                                changeMethodBytecode(original, method[0], method[1])),
                        "changed MinecraftServer#" + method[0] + method[1] + " must fail the post-Mixin pin");
            }
        }
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/MinecraftDedicatedServer.class")) {
            assertNotNull(classBytes);
            byte[] original = classBytes.readAllBytes();
            assertNotEquals(
                    PinnedMinecraft1201Methods.fingerprintsForClass(
                            PinnedMinecraft1201Methods.DEDICATED_SERVER, original),
                    PinnedMinecraft1201Methods.fingerprintsForClass(
                            PinnedMinecraft1201Methods.DEDICATED_SERVER,
                            changeMethodBytecode(original, "shutdown", "()V")));
        }
    }

    @Test
    void readinessCriticalWorldLoadAndSocketBindClosuresRejectMixinOverwrites() throws Exception {
        assertReadinessClosureRejectsChangedMethod(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                "net/minecraft/server/MinecraftServer.class",
                "loadWorld",
                "()V");
        assertReadinessClosureRejectsChangedMethod(
                PinnedMinecraft1201Methods.SERVER_NETWORK_IO,
                "net/minecraft/server/ServerNetworkIo.class",
                "bind",
                "(Ljava/net/InetAddress;I)V");
        for (String[] method : List.of(
                new String[] {"<init>", "(Lnet/minecraft/server/MinecraftServer;)V"},
                new String[] {"<clinit>", "()V"},
                new String[] {"stop", "()V"})) {
            assertReadinessClosureRejectsChangedMethod(
                    PinnedMinecraft1201Methods.SERVER_NETWORK_IO,
                    "net/minecraft/server/ServerNetworkIo.class",
                    method[0],
                    method[1]);
        }
    }

    @Test
    void serverNetworkIoReadinessPinLeavesGameplayAndLocalBindMethodsOpen() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/ServerNetworkIo.class")) {
            assertNotNull(classBytes);
            byte[] original = classBytes.readAllBytes();
            var baseline = PinnedMinecraft1201Methods.fingerprintsForClass(
                    PinnedMinecraft1201Methods.SERVER_NETWORK_IO, original);
            for (String[] method : List.of(
                    new String[] {"tick", "()V"},
                    new String[] {"getConnections", "()Ljava/util/List;"},
                    new String[] {"bindLocal", "()V"})) {
                byte[] changed = changeMethodBytecode(original, method[0], method[1]);
                assertEquals(baseline, PinnedMinecraft1201Methods.fingerprintsForClass(
                        PinnedMinecraft1201Methods.SERVER_NETWORK_IO, changed),
                        "ordinary gameplay/API method must remain outside the readiness pin: " + method[0]);
            }
        }
    }

    @Test
    void serverNetworkIoReadinessFieldFingerprintMatchesTheSupportedMinecraftProfile() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/ServerNetworkIo.class")) {
            assertNotNull(classBytes);
            byte[] original = classBytes.readAllBytes();
            var fingerprints = PinnedMinecraft1201Methods.fingerprintsForClass(
                    PinnedMinecraft1201Methods.SERVER_NETWORK_IO, original);
            assertEquals(
                    "d982261dd9ecc425a54dff1afe9c305705d552c94f09255c1997f4541479b137",
                    fingerprints.get("net/minecraft/server/ServerNetworkIo#<readiness-fields>()V"));
            assertEquals(
                    "bc4b590e40177ba10ffc3b7d9ce005481df8a21c467e80ef62457d2c2f4cecb8",
                    fingerprints.get("net/minecraft/server/ServerNetworkIo#<readiness-closure>()V"));
            var runtimeProfile = PinnedMinecraft1201Methods.expectedFingerprintsForClass(
                    PinnedMinecraft1201Methods.SERVER_NETWORK_IO);
            assertEquals(
                    "76c98a2ceca7f8e36317e509d32e59f5dea7a926ae7c205a16bdfdc1994f26d2",
                    runtimeProfile.get("net/minecraft/server/ServerNetworkIo#<readiness-fields>()V"));
            assertEquals(
                    "74ebe6cc186371e5411e97983ffcdab0a9beac451bf603ecb6877046cedabb08",
                    runtimeProfile.get("net/minecraft/server/ServerNetworkIo#<readiness-closure>()V"));
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.SERVER_NETWORK_IO, original),
                    "raw Loom bytes must not stand in for the verified post-Mixin runtime profile");
            assertTrue(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.SERVER_NETWORK_IO, original, fingerprints));
        }
    }

    @Test
    void serverNetworkIoRunsAndSynchronizesTheScopedExactBindBeforeMutableRegistryInsertion() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/ServerNetworkIo.class")) {
            assertNotNull(classBytes);
            byte[] rewritten = WorldAuthoritySessionTransformer.transformServerNetworkIoBind(
                    classBytes.readAllBytes());
            List<String> events = new ArrayList<>();
            new ClassReader(rewritten).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    if (!"bind".equals(name)
                            || !"(Ljava/net/InetAddress;I)V".equals(descriptor)) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitLdcInsn(Object value) {
                            if ("bindServerNetworkIoAndSync".equals(value)) events.add("scoped-bind-and-sync");
                        }

                        @Override
                        public void visitMethodInsn(
                                int opcode, String owner, String calledName, String calledDescriptor,
                                boolean isInterface) {
                            if ("io/netty/bootstrap/ServerBootstrap".equals(owner)
                                    && "bind".equals(calledName)) events.add("netty-bind");
                            if ("java/lang/reflect/Method".equals(owner)
                                    && "invoke".equals(calledName)) events.add("bridge-bind-invoke");
                            if ("io/netty/channel/ChannelFuture".equals(owner)
                                    && "syncUninterruptibly".equals(calledName)) events.add("unexpected-original-sync");
                            if ("java/util/List".equals(owner) && "add".equals(calledName)) {
                                events.add("registry-add");
                            }
                        }
                    };
                }
            }, 0);
            assertEquals(
                    List.of("scoped-bind-and-sync", "bridge-bind-invoke", "registry-add"),
                    events,
                    "the bridge must bind and synchronize before mutable registry insertion, with no "
                            + "second virtual future wait after the verified wrapper returns");
            assertVerifiesWithAsm(rewritten);
        }
    }

    @Test
    void abstractBootstrapChecksRegistrationFutureAgainstTheFactoryChannelBeforeReturning() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "io/netty/bootstrap/AbstractBootstrap.class")) {
            assertNotNull(classBytes, "pinned Netty AbstractBootstrap class must be on the test classpath");
            byte[] rewritten = WorldAuthoritySessionTransformer.transformAbstractBootstrapRegistration(
                    classBytes.readAllBytes());
            ClassNode type = new ClassNode(Opcodes.ASM9);
            new ClassReader(rewritten).accept(type, 0);
            MethodNode method = type.methods.stream()
                    .filter(candidate -> "initAndRegister".equals(candidate.name)
                            && "()Lio/netty/channel/ChannelFuture;".equals(candidate.desc))
                    .findFirst()
                    .orElseThrow();
            int factoryChannelIndex = -1;
            int beginRegistrationIndex = -1;
            int registrationIndex = -1;
            int identityGuardIndex = -1;
            int returnAfterGuardIndex = -1;
            int instructionIndex = 0;
            for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;
                    instruction = instruction.getNext(), instructionIndex++) {
                if (instruction instanceof MethodInsnNode call
                        && "io/netty/bootstrap/ChannelFactory".equals(call.owner)
                        && "newChannel".equals(call.name)) {
                    factoryChannelIndex = instructionIndex;
                }
                if (instruction instanceof MethodInsnNode call
                        && "io/netty/channel/EventLoopGroup".equals(call.owner)
                        && "register".equals(call.name)) {
                    registrationIndex = instructionIndex;
                }
                if (instruction instanceof org.objectweb.asm.tree.LdcInsnNode constant
                        && "beginServerBindRegistration".equals(constant.cst)) {
                    beginRegistrationIndex = instructionIndex;
                }
                if (instruction instanceof org.objectweb.asm.tree.LdcInsnNode constant
                        && "assertRegisteredServerChannelMatchesFactory".equals(constant.cst)) {
                    identityGuardIndex = instructionIndex;
                }
                if (instruction.getOpcode() == Opcodes.ARETURN && identityGuardIndex >= 0) {
                    returnAfterGuardIndex = instructionIndex;
                }
            }
            assertTrue(factoryChannelIndex >= 0);
            assertTrue(beginRegistrationIndex > factoryChannelIndex,
                    "the one-shot registration attempt is armed from the channel factory result");
            assertTrue(registrationIndex > beginRegistrationIndex,
                    "the event-loop register call cannot run before its receipt is armed");
            assertTrue(registrationIndex > factoryChannelIndex);
            assertTrue(identityGuardIndex > registrationIndex,
                    "the exact registration future is checked only after EventLoopGroup.register returns");
            assertTrue(returnAfterGuardIndex > identityGuardIndex,
                    "Netty cannot return to doBind until the future channel identity has been checked");

            MethodNode doBind0 = type.methods.stream()
                    .filter(candidate -> "doBind0".equals(candidate.name)
                            && ("(Lio/netty/channel/ChannelFuture;Lio/netty/channel/Channel;Ljava/net/SocketAddress;"
                                    + "Lio/netty/channel/ChannelPromise;)V").equals(candidate.desc))
                    .findFirst()
                    .orElseThrow();
            int preBindReceiptGuardIndex = -1;
            int eventLoopDispatchIndex = -1;
            instructionIndex = 0;
            for (AbstractInsnNode instruction = doBind0.instructions.getFirst(); instruction != null;
                    instruction = instruction.getNext(), instructionIndex++) {
                if (instruction instanceof org.objectweb.asm.tree.LdcInsnNode constant
                        && "assertServerChannelRegisteredBeforeBootstrapBind".equals(constant.cst)) {
                    preBindReceiptGuardIndex = instructionIndex;
                }
                if (instruction instanceof MethodInsnNode call
                        && "execute".equals(call.name)
                        && "(Ljava/lang/Runnable;)V".equals(call.desc)) {
                    eventLoopDispatchIndex = instructionIndex;
                }
            }
            assertTrue(preBindReceiptGuardIndex >= 0,
                    "AbstractBootstrap must authenticate the registration receipt before scheduling channel.bind");
            assertTrue(eventLoopDispatchIndex > preBindReceiptGuardIndex,
                    "a fabricated successful promise cannot enqueue the external socket bind");
            assertVerifiesWithAsm(rewritten);
        }
    }

    @Test
    void abstractChannelRecordsOnlyTheSuccessfulRegister0PathBeforePromiseCompletion() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "io/netty/channel/AbstractChannel$AbstractUnsafe.class")) {
            assertNotNull(classBytes, "pinned Netty AbstractUnsafe class must be on the test classpath");
            byte[] rewritten = WorldAuthoritySessionTransformer.transformAbstractChannelRegistration(
                    classBytes.readAllBytes());
            ClassNode type = new ClassNode(Opcodes.ASM9);
            new ClassReader(rewritten).accept(type, 0);
            MethodNode register0 = type.methods.stream()
                    .filter(candidate -> "register0".equals(candidate.name)
                            && "(Lio/netty/channel/ChannelPromise;)V".equals(candidate.desc))
                    .findFirst()
                    .orElseThrow();
            int receiptIndex = -1;
            int successIndex = -1;
            int instructionIndex = 0;
            for (AbstractInsnNode instruction = register0.instructions.getFirst(); instruction != null;
                    instruction = instruction.getNext(), instructionIndex++) {
                if (instruction instanceof org.objectweb.asm.tree.LdcInsnNode constant
                        && "recordServerChannelRegistration".equals(constant.cst)) {
                    receiptIndex = instructionIndex;
                }
                if (instruction instanceof MethodInsnNode call
                        && "safeSetSuccess".equals(call.name)
                        && "(Lio/netty/channel/ChannelPromise;)V".equals(call.desc)) {
                    successIndex = instructionIndex;
                }
            }
            assertTrue(receiptIndex >= 0);
            assertTrue(successIndex > receiptIndex,
                    "the channel receipt follows doRegister and precedes registration promise completion");
            assertVerifiesWithAsm(rewritten);
        }
    }

    @Test
    void dedicatedServerCannotRedirectPinnedLifecycleDispatchAndAllReadinessClassesGetLoaderGuards()
            throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/MinecraftDedicatedServer.class")) {
            assertNotNull(classBytes);
            byte[] original = classBytes.readAllBytes();
            var expected = PinnedMinecraft1201Methods.expectedFingerprintsForClass(
                    PinnedMinecraft1201Methods.DEDICATED_SERVER);
            Map<String, String> lifecycleOverrides = Map.of(
                    "loadWorld", "()V",
                    "stop", "(Z)V",
                    "runServer", "()V",
                    "save", "(ZZZ)Z",
                    "saveAll", "(ZZZ)Z",
                    "getNetworkIo", "()Lnet/minecraft/server/ServerNetworkIo;",
                    "getWorlds", "()Ljava/lang/Iterable;");
            for (Map.Entry<String, String> lifecycleOverride : lifecycleOverrides.entrySet()) {
                byte[] withVirtualOverride = addTypedMethod(
                        original, lifecycleOverride.getKey(), lifecycleOverride.getValue());
                assertEquals(
                        lifecycleOverride.getKey() + lifecycleOverride.getValue(),
                        PinnedMinecraft1201Methods.unpinnedDedicatedServerLifecycleOverride(withVirtualOverride),
                        "the virtual dispatch guard must identify " + lifecycleOverride.getKey());
                assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                        PinnedMinecraft1201Methods.DEDICATED_SERVER,
                        withVirtualOverride,
                        expected),
                        "a DedicatedServer override would redirect a pinned lifecycle call: "
                                + lifecycleOverride.getKey());
            }
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    PinnedMinecraft1201Methods.DEDICATED_SERVER,
                    changeMethodBytecode(original, "exit", "()V"),
                    expected),
                    "the DedicatedServer exit implementation closes lifecycle resources and must remain pinned");
        }

        for (String readinessClass : List.of(
                PinnedMinecraft1201Methods.LEVEL_STORAGE,
                PinnedMinecraft1201Methods.LEVEL_STORAGE_SESSION,
                PinnedMinecraft1201Methods.LEVEL_STORAGE_LEVEL_SAVE,
                PinnedMinecraft1201Methods.SESSION_LOCK,
                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                PinnedMinecraft1201Methods.SERVER_NETWORK_IO,
                PinnedMinecraft1201Methods.ABSTRACT_PROPERTIES_HANDLER,
                PinnedMinecraft1201Methods.SERVER_PROPERTIES_HANDLER,
                PinnedMinecraft1201Methods.SERVER_PROPERTIES_LOADER,
                PinnedMinecraft1201Methods.SERVER_WORLD_GEN_PROPERTIES,
                PinnedMinecraft1201Methods.SERVER_PROPERTY_ACCESSOR,
                PinnedMinecraft1201Methods.SERVER_RESOURCE_PACK_PROPERTIES,
                PinnedMinecraft1201Methods.DATA_PACK_SETTINGS,
                PinnedMinecraft1201Methods.GENERATOR_OPTIONS,
                PinnedMinecraft1201Methods.DEDICATED_SERVER,
                PinnedMinecraft1201Methods.SERVER_MAIN,
                PinnedMinecraft1201Methods.SERVER_SHUTDOWN_HOOK)) {
            assertTrue(WorldAuthoritySessionTransformer.isLoaderGuardTarget(readinessClass),
                    "Instrumentation must verify the defining Knot loader for " + readinessClass);
        }
        assertFalse(WorldAuthoritySessionTransformer.isLoaderGuardTarget("net/minecraft/server/PlayerManager"));
    }

    @Test
    void nettyBindProducerPromiseAndSocketClassesArePinnedAfterMixin() throws Exception {
        assertNettyClassPin(
                PinnedNetty4182Classes.ABSTRACT_BOOTSTRAP,
                "io/netty/bootstrap/AbstractBootstrap.class",
                "bind",
                "()Lio/netty/channel/ChannelFuture;");
        assertNettyClassPin(
                PinnedNetty4182Classes.DEFAULT_CHANNEL_PROMISE,
                "io/netty/channel/DefaultChannelPromise.class",
                "channel",
                "()Lio/netty/channel/Channel;");
        assertNettyClassPin(
                PinnedNetty4182Classes.DEFAULT_PROMISE,
                "io/netty/util/concurrent/DefaultPromise.class",
                "awaitUninterruptibly",
                "()Lio/netty/util/concurrent/Promise;");
        assertNettyClassPin(
                PinnedNetty4182Classes.NETTY_FILE_DESCRIPTOR,
                "io/netty/channel/unix/FileDescriptor.class",
                "intValue",
                "()I");
        assertNettyClassPin(
                PinnedNetty4182Classes.EPOLL_EVENT_LOOP,
                "io/netty/channel/epoll/EpollEventLoop.class",
                "add",
                "(Lio/netty/channel/epoll/AbstractEpollChannel;)V");
        assertNettyClassPin(
                PinnedNetty4182Classes.EPOLL_NATIVE,
                "io/netty/channel/epoll/Native.class",
                "epollCtlAdd",
                "(III)V");
        assertNettyClassPin(
                PinnedNetty4182Classes.NIO_EVENT_LOOP,
                "io/netty/channel/nio/NioEventLoop.class",
                "unwrappedSelector",
                "()Ljava/nio/channels/Selector;");
        for (String className : List.of(
                PinnedNetty4182Classes.SERVER_BOOTSTRAP,
                PinnedNetty4182Classes.PENDING_REGISTRATION_PROMISE,
                PinnedNetty4182Classes.REFLECTIVE_CHANNEL_FACTORY,
                PinnedNetty4182Classes.ABSTRACT_CHANNEL,
                PinnedNetty4182Classes.ABSTRACT_CHANNEL_UNSAFE,
                PinnedNetty4182Classes.DEFAULT_CHANNEL_PIPELINE,
                PinnedNetty4182Classes.DEFAULT_CHANNEL_PIPELINE_HEAD,
                PinnedNetty4182Classes.DEFAULT_PROMISE,
                PinnedNetty4182Classes.NIO_SERVER_SOCKET_CHANNEL,
                PinnedNetty4182Classes.ABSTRACT_NIO_CHANNEL,
                PinnedNetty4182Classes.ABSTRACT_NIO_MESSAGE_CHANNEL,
                PinnedNetty4182Classes.NIO_EVENT_LOOP,
                PinnedNetty4182Classes.EPOLL_SERVER_SOCKET_CHANNEL,
                PinnedNetty4182Classes.ABSTRACT_EPOLL_CHANNEL,
                PinnedNetty4182Classes.EPOLL_EVENT_LOOP,
                PinnedNetty4182Classes.EPOLL_NATIVE,
                PinnedNetty4182Classes.LINUX_SOCKET,
                PinnedNetty4182Classes.NETTY_SOCKET,
                PinnedNetty4182Classes.NETTY_FILE_DESCRIPTOR)) {
            try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(className + ".class")) {
                assertNotNull(classBytes, "pinned Netty 4.1.82.Final class must be available: " + className);
                assertTrue(PinnedNetty4182Classes.matches(className, classBytes.readAllBytes()));
                assertTrue(PinnedNetty4182Classes.isPinnedClass(className));
                assertTrue(WorldAuthoritySessionTransformer.isLoaderGuardTarget(className));
            }
        }
    }

    private void assertNettyClassPin(String className, String resourceName, String methodName, String descriptor)
            throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(resourceName)) {
            assertNotNull(classBytes, "pinned Netty class must be available: " + resourceName);
            byte[] original = classBytes.readAllBytes();
            assertTrue(PinnedNetty4182Classes.matches(className, original));
            assertFalse(PinnedNetty4182Classes.matches(
                    className, changeMethodBytecode(original, methodName, descriptor)),
                    "post-Mixin changes to " + className + "#" + methodName + descriptor + " must fail closed");
        }
    }

    private void assertReadinessClosureRejectsChangedMethod(
            String className, String resourceName, String methodName, String descriptor) throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(resourceName)) {
            assertNotNull(classBytes, "pinned Minecraft readiness class must be on the test classpath: " + resourceName);
            byte[] original = classBytes.readAllBytes();
            var baseline = PinnedMinecraft1201Methods.fingerprintsForClass(className, original);
            byte[] overwritten = changeMethodBytecode(original, methodName, descriptor);
            assertNotEquals(baseline, PinnedMinecraft1201Methods.fingerprintsForClass(className, overwritten));
            assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                    className, overwritten, baseline),
                    "the readiness pin must reject an overwritten " + className + "#" + methodName);
        }
    }

    @Test
    void pinnedMinecraftServerNormalizesMixinIdsAndLeavesGameplayCalleesOpen() throws Exception {
        var first = PinnedMinecraft1201Methods.fingerprintsForClass(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER, mixinNamedServerFixture("abc123", false, false));
        var second = PinnedMinecraft1201Methods.fingerprintsForClass(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER, mixinNamedServerFixture("def456", false, false));
        assertEquals(first, second,
                "Mixin IDs must not change pinned behavior hashes when generated method ordinals are stable");
        assertEquals(19, first.size(),
                "the direct control bodies, world accessors, fixed Fabric callbacks, and readiness closure must be pinned");
        assertFalse(first.keySet().stream().anyMatch(key -> key.contains("#tick(")),
                "ordinary server tick methods must stay outside the readiness fingerprint");
        assertTrue(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                mixinNamedServerFixture("abc123", false, false),
                first));
        assertTrue(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                mixinNamedServerFixture("def456", false, false),
                first));
        assertTrue(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                mixinNamedServerFixture("def456", true, false),
                first),
                "ordinary helpers called by a pinned Fabric callback remain under normal Mod/Mixin behavior");
        assertEquals(first, PinnedMinecraft1201Methods.fingerprintsForClass(
                        PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                        mixinNamedServerFixture("def456", true, false)),
                "changing a transitive helper body must not expand the lifecycle pin into gameplay code");
        assertTrue(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER,
                mixinNamedServerFixture("def456", false, true),
                first),
                "ordinary helpers called by runServer remain available to normal Mods");

        byte[] fixture = mixinNamedServerFixture("def456", false, false);
        byte[] changedTick = changeMethodBytecode(
                fixture, "tick", "(Ljava/util/function/BooleanSupplier;)V");
        assertEquals(first, PinnedMinecraft1201Methods.fingerprintsForClass(
                        PinnedMinecraft1201Methods.MINECRAFT_SERVER, changedTick),
                "a gameplay Mixin changing tick bytecode must not invalidate FullJava readiness");
        byte[] changedRunServer = changeMethodBytecode(fixture, "runServer", "()V");
        assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER, changedRunServer, first),
                "the direct server loop body remains pinned");
        byte[] changedCallback = changeMethodBytecode(
                fixture,
                "handler$def456$fabric-lifecycle-events-v1$afterShutdownServer",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        assertFalse(PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(
                PinnedMinecraft1201Methods.MINECRAFT_SERVER, changedCallback, first),
                "the selected fixed Fabric lifecycle callback remains pinned");
    }

    private static byte[] mixinNamedServerFixture(String mixinId, boolean changeHelper) {
        return mixinNamedServerFixture(mixinId, changeHelper, false);
    }

    private static byte[] mixinNamedServerFixture(String mixinId, boolean changeHelper, boolean changeRootHelper) {
        ClassWriter writer = new ClassWriter(0);
        String owner = PinnedMinecraft1201Methods.MINECRAFT_SERVER;
        String helperName = "handler$" + mixinId + "$fabric-lifecycle-events-v1$afterShutdownServer";
        String lambdaName = "md" + mixinId + "$lambda$serverWork$0";
        String secondLambdaName = "md" + mixinId + "$lambda$serverWork$1";
        String rootHelperName = "phase8FixtureRootHelper";
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        writeVoidMethod(writer, owner, "stop", "(Z)V", null, false);
        writeVoidMethod(writer, owner, "runServer", "()V", rootHelperName, false);
        writeVoidMethod(writer, owner, "shutdown", "()V", null, false);
        writeBooleanMethod(writer, owner, "setupServer", "()Z");
        writeReferenceMethod(writer, owner, "getNetworkIo", "()Lnet/minecraft/server/ServerNetworkIo;");
        writeReferenceMethod(writer, owner, "getWorlds", "()Ljava/lang/Iterable;");
        writeVoidMethod(writer, owner, "loadWorld", "()V", null, false);
        writeVoidMethod(writer, owner, "tick",
                "(Ljava/util/function/BooleanSupplier;)V", null, false);
        writeBooleanMethod(writer, owner, "saveAll", "(ZZZ)Z");
        MethodVisitor save = writer.visitMethod(Opcodes.ACC_PUBLIC, "save", "(ZZZ)Z", null, null);
        save.visitCode();
        save.visitInsn(Opcodes.ICONST_1);
        save.visitInsn(Opcodes.IRETURN);
        save.visitMaxs(1, 4);
        save.visitEnd();
        MethodVisitor start = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "startServer",
                PinnedMinecraft1201Methods.START_SERVER_DESCRIPTOR,
                null,
                null);
        start.visitCode();
        start.visitInsn(Opcodes.ACONST_NULL);
        start.visitInsn(Opcodes.ARETURN);
        start.visitMaxs(1, 1);
        start.visitEnd();
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-gametest-api-v1$tickWorlds",
                "(Ljava/util/function/BooleanSupplier;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                null, false);
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-lifecycle-events-v1$beforeSetupServer",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, false);
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-lifecycle-events-v1$afterSetupServer",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, false);
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-lifecycle-events-v1$beforeShutdownServer",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, false);
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-lifecycle-events-v1$onStartTick",
                "(Ljava/util/function/BooleanSupplier;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                null, false);
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-lifecycle-events-v1$onEndTick",
                "(Ljava/util/function/BooleanSupplier;Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                null, false);
        writeVoidMethod(writer, owner,
                "handler$" + mixinId + "$fabric-lifecycle-events-v1$onUnloadWorldAtShutdown",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;Ljava/util/Iterator;"
                        + "Lnet/minecraft/server/world/ServerWorld;)V",
                null, false);
        writeVoidMethod(writer, owner, "handler$" + mixinId + "$fabric-registry-sync-v0$beforeSetupServer",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V", null, false);
        MethodVisitor helper = writer.visitMethod(Opcodes.ACC_PUBLIC,
                helperName,
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V",
                null,
                null);
        helper.visitCode();
        helper.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "phase8FixtureHelperA", "()V", false);
        helper.visitLdcInsn(new Handle(Opcodes.H_INVOKESTATIC, owner, lambdaName, "()V", false));
        helper.visitInsn(Opcodes.POP);
        helper.visitLdcInsn(new Handle(Opcodes.H_INVOKESTATIC, owner, secondLambdaName, "()V", false));
        helper.visitInsn(Opcodes.POP);
        helper.visitInsn(Opcodes.RETURN);
        helper.visitMaxs(0, 2);
        helper.visitEnd();
        MethodVisitor helperA = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
                "phase8FixtureHelperA", "()V", null, null);
        helperA.visitCode();
        helperA.visitMethodInsn(Opcodes.INVOKESTATIC, owner, "phase8FixtureHelperB", "()V", false);
        helperA.visitInsn(Opcodes.RETURN);
        helperA.visitMaxs(0, 0);
        helperA.visitEnd();
        MethodVisitor helperB = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
                "phase8FixtureHelperB", "()V", null, null);
        helperB.visitCode();
        if (changeHelper) helperB.visitInsn(Opcodes.NOP);
        helperB.visitInsn(Opcodes.RETURN);
        helperB.visitMaxs(0, 0);
        helperB.visitEnd();
        MethodVisitor rootHelper = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
                rootHelperName, "()V", null, null);
        rootHelper.visitCode();
        if (changeRootHelper) rootHelper.visitInsn(Opcodes.NOP);
        rootHelper.visitMethodInsn(Opcodes.INVOKESTATIC, owner, helperName, "()V", false);
        rootHelper.visitInsn(Opcodes.RETURN);
        rootHelper.visitMaxs(0, 0);
        rootHelper.visitEnd();
        MethodVisitor lambda = writer.visitMethod(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, lambdaName, "()V", null, null);
        lambda.visitCode();
        lambda.visitInsn(Opcodes.RETURN);
        lambda.visitMaxs(0, 0);
        lambda.visitEnd();
        MethodVisitor secondLambda = writer.visitMethod(
                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC, secondLambdaName, "()V", null, null);
        secondLambda.visitCode();
        secondLambda.visitInsn(Opcodes.NOP);
        secondLambda.visitInsn(Opcodes.RETURN);
        secondLambda.visitMaxs(0, 0);
        secondLambda.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void runServerFingerprintIgnoresOnlyTheOrderOfPinnedBeforeSetupMixinCalls() {
        String methodKey = PinnedMinecraft1201Methods.MINECRAFT_SERVER + "#runServer()V";
        var lifecycleFirst = PinnedMinecraft1201Methods.fingerprintMethods(
                runServerBeforeSetupFixture(false, true), List.of(methodKey));
        var registrySyncFirst = PinnedMinecraft1201Methods.fingerprintMethods(
                runServerBeforeSetupFixture(true, true), List.of(methodKey));
        var missingLifecycle = PinnedMinecraft1201Methods.fingerprintMethods(
                runServerBeforeSetupFixture(false, false), List.of(methodKey));
        assertEquals(lifecycleFirst, registrySyncFirst,
                "Fabric may apply the two pinned beforeSetupServer Mixins in either order");
        assertNotEquals(lifecycleFirst, missingLifecycle,
                "both pinned startup callbacks must remain present in runServer");
    }

    private static byte[] runServerBeforeSetupFixture(boolean registrySyncFirst, boolean includeBothHandlers) {
        ClassWriter writer = new ClassWriter(0);
        String owner = PinnedMinecraft1201Methods.MINECRAFT_SERVER;
        String callbackDescriptor =
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V";
        String lifecycleHandler = "handler$abc000$fabric-lifecycle-events-v1$beforeSetupServer";
        String registrySyncHandler = "handler$def000$fabric-registry-sync-v0$beforeSetupServer";
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null);
        MethodVisitor runServer = writer.visitMethod(Opcodes.ACC_PUBLIC, "runServer", "()V", null, null);
        runServer.visitCode();
        runServer.visitVarInsn(Opcodes.ALOAD, 0);
        String firstHandler = registrySyncFirst ? registrySyncHandler : lifecycleHandler;
        String secondHandler = registrySyncFirst ? lifecycleHandler : registrySyncHandler;
        runServer.visitVarInsn(Opcodes.ALOAD, 0);
        runServer.visitInsn(Opcodes.ACONST_NULL);
        runServer.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, firstHandler, callbackDescriptor, false);
        if (includeBothHandlers) {
            runServer.visitVarInsn(Opcodes.ALOAD, 0);
            runServer.visitInsn(Opcodes.ACONST_NULL);
            runServer.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, secondHandler, callbackDescriptor, false);
        }
        runServer.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, "setupServer", "()Z", false);
        runServer.visitInsn(Opcodes.POP);
        runServer.visitInsn(Opcodes.RETURN);
        runServer.visitMaxs(3, 1);
        runServer.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    @Test
    void mixinNameNormalizationDoesNotRewriteForeignMethodReferences() {
        var first = PinnedMinecraft1201Methods.fingerprintMethods(
                foreignMixinNamedMethodFixture("handler$abc123$foreign$first"),
                List.of(PinnedMinecraft1201Methods.MINECRAFT_SERVER + "#runServer()V"));
        var second = PinnedMinecraft1201Methods.fingerprintMethods(
                foreignMixinNamedMethodFixture("handler$def456$foreign$second"),
                List.of(PinnedMinecraft1201Methods.MINECRAFT_SERVER + "#runServer()V"));
        assertNotEquals(first, second,
                "only method references owned by the pinned class may receive Mixin name normalization");
    }

    private static byte[] foreignMixinNamedMethodFixture(String foreignMethodName) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC,
                PinnedMinecraft1201Methods.MINECRAFT_SERVER, null, "java/lang/Object", null);
        MethodVisitor runServer = writer.visitMethod(Opcodes.ACC_PUBLIC, "runServer", "()V", null, null);
        runServer.visitCode();
        runServer.visitMethodInsn(Opcodes.INVOKESTATIC, "fixture/Foreign",
                foreignMethodName, "()V", false);
        runServer.visitInsn(Opcodes.RETURN);
        runServer.visitMaxs(0, 1);
        runServer.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void writeVoidMethod(
            ClassWriter writer,
            String owner,
            String methodName,
            String descriptor,
            String mixinHelperName,
            boolean staticMethod) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, methodName, descriptor, null, null);
        method.visitCode();
        if (mixinHelperName != null) {
            method.visitMethodInsn(
                    Opcodes.INVOKESTATIC, owner, mixinHelperName, "()V", false);
        }
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 64);
        method.visitEnd();
    }

    private static void writeBooleanMethod(ClassWriter writer, String owner, String methodName, String descriptor) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, methodName, descriptor, null, null);
        method.visitCode();
        method.visitInsn(Opcodes.ICONST_1);
        method.visitInsn(Opcodes.IRETURN);
        method.visitMaxs(1, 4);
        method.visitEnd();
    }

    private static void writeReferenceMethod(ClassWriter writer, String owner, String methodName, String descriptor) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PUBLIC, methodName, descriptor, null, null);
        method.visitCode();
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ARETURN);
        method.visitMaxs(1, 1);
        method.visitEnd();
    }

    private static byte[] changeMethodBytecode(byte[] original, String targetName, String targetDescriptor) {
        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!targetName.equals(name) || !targetDescriptor.equals(descriptor)) return method;
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        visitInsn(Opcodes.NOP);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static List<String> setupReadinessReporters(byte[] classBytes) {
        List<String> reporterNames = new ArrayList<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if (value instanceof String name
                                && ("reportServerStartup".equals(name)
                                        || "reportServerDoneAndStopOnFailure".equals(name)
                                        || "clearServerStartupState".equals(name))) {
                            reporterNames.add(name);
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode,
                            String owner,
                            String calledName,
                            String calledDescriptor,
                            boolean isInterface) {
                        // Bridge reporters are resolved reflectively from the system class loader.
                    }
                };
            }
        }, 0);
        return reporterNames;
    }

    private static int setupServerIntegerReturnCount(byte[] classBytes) {
        int[] count = {0};
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.IRETURN) count[0]++;
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return count[0];
    }

    private static boolean setupMethodContainsConstant(byte[] classBytes, String expected) {
        boolean[] found = {false};
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLdcInsn(Object value) {
                        if (expected.equals(value)) found[0] = true;
                    }
                };
            }
        }, 0);
        return found[0];
    }

    @Test
    void postMixinMethodFingerprintsRejectAnEarlyDoneOverwrite() throws Exception {
        try (InputStream classBytes = getClass().getClassLoader().getResourceAsStream(
                "net/minecraft/server/dedicated/MinecraftDedicatedServer.class")) {
            assertNotNull(classBytes);
            byte[] original = classBytes.readAllBytes();
            var originalFingerprints = PinnedMinecraft1201Methods.fingerprintsForClass(
                    PinnedMinecraft1201Methods.DEDICATED_SERVER, original);
            byte[] modified = addEarlyDoneReporter(original);
            assertNotEquals(originalFingerprints, PinnedMinecraft1201Methods.fingerprintsForClass(
                            PinnedMinecraft1201Methods.DEDICATED_SERVER, modified),
                    "an early readiness report in setupServer must fail the pinned post-Mixin check");
        }
    }

    private static byte[] addEarlyDoneReporter(byte[] original) {
        ClassReader reader = new ClassReader(original);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) return method;
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "dev/rsfabric/bridge/Phase8ServerReadinessBridge",
                                "reportServerDoneAndStopOnFailure",
                                "()V",
                                false);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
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
