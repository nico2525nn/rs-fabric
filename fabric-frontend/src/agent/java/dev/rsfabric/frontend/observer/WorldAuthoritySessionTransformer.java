package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicInteger;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Guards the world-session path and reports pinned dedicated-server startup milestones. */
public final class WorldAuthoritySessionTransformer implements ClassFileTransformer {
    private static final byte[] REJECTED_CLASSFILE = {0, 0, 0, 0};
    private static final String LEVEL_STORAGE_CLASS = "net/minecraft/world/level/storage/LevelStorage";
    private static final String ABSTRACT_PROPERTIES_HANDLER_CLASS =
            "net/minecraft/server/dedicated/AbstractPropertiesHandler";
    private static final String MINECRAFT_DEDICATED_SERVER_CLASS =
            "net/minecraft/server/dedicated/MinecraftDedicatedServer";
    private static final String SERVER_SETUP_METHOD = "setupServer";
    private static final String SERVER_SETUP_DESCRIPTOR = "()Z";
    private static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/util/ApiServices;"
                    + "Lnet/minecraft/server/WorldGenerationProgressListenerFactory;)V";
    private static final String SLF4J_LOGGER_CLASS = "org/slf4j/Logger";
    private static final String SERVER_DONE_LOG_MESSAGE = "Done ({})! For help, type \"help\"";
    private static final String SERVER_DONE_REPORTER = "reportMinecraftServerDone";
    private static final String SERVER_PROPERTIES_REPORTER = "reportMinecraftServerPropertiesLoaded";
    private static final String SERVER_STARTUP_REPORTER = "reportMinecraftServerStartup";
    private static final String SYSTEM_BRIDGE_CLASS = "dev.rsfabric.bridge.Phase4NativeEventBridge";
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
    private static final String REDIRECT_READY_NATIVE = "$rsfabric$signalVerifiedRedirectReady$8_3";
    private final int worldDirectoryFd;

    private static native void signalVerifiedHookReady();

    WorldAuthoritySessionTransformer(int worldDirectoryFd) {
        this(worldDirectoryFd, true);
    }

    WorldAuthoritySessionTransformer(int worldDirectoryFd, boolean validateDescriptor) {
        this.worldDirectoryFd = worldDirectoryFd;
        Path descriptorPath = Path.of("/proc/self/fd", Integer.toString(worldDirectoryFd));
        if (validateDescriptor && (worldDirectoryFd < 3 || !Files.isDirectory(descriptorPath))) {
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
        boolean levelStorage = LEVEL_STORAGE_CLASS.equals(className);
        boolean minecraftDedicatedServer = MINECRAFT_DEDICATED_SERVER_CLASS.equals(className);
        boolean abstractPropertiesHandler = ABSTRACT_PROPERTIES_HANDLER_CLASS.equals(className);
        if (!levelStorage && !minecraftDedicatedServer && !abstractPropertiesHandler) {
            return null;
        }
        try {
            if (loader == null) {
                return failClosed("Minecraft server classes were presented by the bootstrap class loader");
            }
            if (classBeingRedefined != null) {
                return failClosed("Minecraft server classes were redefined after initial definition");
            }

            // Every LevelStorage definition is transformed so an alternate
            // defining loader cannot silently bypass the path guard. Only a
            // definition whose loader is the system-resolved Fabric Knot class
            // counts as the expected Minecraft/Fabric execution path.
            boolean trustedKnotLoader = isTrustedKnotLoader(loader);
            // Transform exact dedicated-server copies even when another loader
            // presents them. The inserted reporters authenticate the live
            // receiver's defining loader before readiness; an active untrusted
            // copy fails during construction, before setup begins.
            byte[] transformed = levelStorage
                    ? transformLevelStorage(classfileBuffer, worldDirectoryFd, trustedKnotLoader)
                    : minecraftDedicatedServer
                            ? transformDedicatedServerStartup(classfileBuffer)
                            : transformAbstractPropertiesHandler(classfileBuffer);
            String bridgeIdentity = "unavailable";
            if (levelStorage && trustedKnotLoader) {
                ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
                Class<?> bridge = Class.forName(SYSTEM_BRIDGE_CLASS, true, systemLoader);
                bridge.getMethod("registerPhase8WorldAuthorityKnotLoader", ClassLoader.class)
                        .invoke(null, loader);
                bridgeIdentity = Integer.toHexString(System.identityHashCode(bridge))
                        + "@"
                        + bridge.getClassLoader();
                signalVerifiedHookReady();
            }
            System.err.printf(
                    "RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=%d loader=%s loader_identity=%s class=%s bridge_identity=%s%n",
                    worldDirectoryFd,
                    loader.getClass().getName(),
                    trustedKnotLoader ? "verified_knot" : "other",
                    className,
                    bridgeIdentity);
            return transformed;
        } catch (Throwable error) {
            String failure = levelStorage
                    ? "Minecraft LevelStorage could not be safely transformed"
                    : minecraftDedicatedServer
                            ? "MinecraftDedicatedServer startup hooks could not be safely transformed"
                            : "Minecraft AbstractPropertiesHandler input guard could not be safely transformed";
            return failClosed(failure + " (" + boundedFailureDetail(error) + ")");
        }
    }

    private static String boundedFailureDetail(Throwable error) {
        Throwable root = error;
        for (int depth = 0; depth < 4 && root.getCause() != null; depth++) {
            root = root.getCause();
        }
        String message = root.getMessage();
        String detail = root.getClass().getName()
                + (message == null || message.isBlank() ? "" : ": " + message.replace('\n', ' ').replace('\r', ' '));
        return detail.length() <= 512 ? detail : detail.substring(0, 512);
    }

    private static boolean isTrustedKnotLoader(ClassLoader loader) throws ClassNotFoundException {
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
        return knotClass.getClassLoader() == systemLoader && loader.getClass() == knotClass;
    }

    static byte[] transformDedicatedServerStartup(byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("MinecraftDedicatedServer classfile is empty");
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!MINECRAFT_DEDICATED_SERVER_CLASS.equals(reader.getClassName())) {
                throw new IllegalClassFormatException(
                        "MinecraftDedicatedServer startup hook received unexpected bytes");
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            AtomicInteger methodMatches = new AtomicInteger();
            AtomicInteger doneLogCallMatches = new AtomicInteger();
            AtomicInteger constructorMatches = new AtomicInteger();
            AtomicInteger constructorReturnMatches = new AtomicInteger();
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if ("<init>".equals(name)
                            && SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR.equals(descriptor)) {
                        if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                                || constructorMatches.incrementAndGet() != 1) {
                            throw new IllegalStateException(
                                    "MinecraftDedicatedServer property constructor is not unique and concrete");
                        }
                        return new MethodVisitor(Opcodes.ASM9, method) {
                            @Override
                            public void visitInsn(int opcode) {
                                if (opcode == Opcodes.RETURN) {
                                    constructorReturnMatches.incrementAndGet();
                                    invokeSystemBridgeObjectReporter(this.mv, SERVER_PROPERTIES_REPORTER);
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    if (!SERVER_SETUP_METHOD.equals(name) || !SERVER_SETUP_DESCRIPTOR.equals(descriptor)) {
                        return method;
                    }
                    if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                            || methodMatches.incrementAndGet() != 1) {
                        throw new IllegalStateException(
                                "MinecraftDedicatedServer.setupServer()Z is not unique and concrete");
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        private int doneLogPattern;

                        @Override
                        public void visitCode() {
                            super.visitCode();
                            invokeSystemBridgeObjectReporter(this.mv, SERVER_STARTUP_REPORTER);
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDescriptor) {
                            doneLogPattern = opcode == Opcodes.GETSTATIC
                                    && MINECRAFT_DEDICATED_SERVER_CLASS.equals(owner)
                                    && "LOGGER".equals(fieldName)
                                    && ("L" + SLF4J_LOGGER_CLASS + ";").equals(fieldDescriptor)
                                    ? 1
                                    : 0;
                            super.visitFieldInsn(opcode, owner, fieldName, fieldDescriptor);
                        }

                        @Override
                        public void visitLdcInsn(Object value) {
                            doneLogPattern = doneLogPattern == 1 && SERVER_DONE_LOG_MESSAGE.equals(value) ? 2 : 0;
                            super.visitLdcInsn(value);
                        }

                        @Override
                        public void visitVarInsn(int opcode, int variable) {
                            doneLogPattern = doneLogPattern == 2 && opcode == Opcodes.ALOAD && variable == 8
                                    ? 3
                                    : 0;
                            super.visitVarInsn(opcode, variable);
                        }

                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            boolean authenticDoneLog = doneLogPattern == 3
                                    && opcode == Opcodes.INVOKEINTERFACE
                                    && SLF4J_LOGGER_CLASS.equals(owner)
                                    && "info".equals(calledName)
                                    && "(Ljava/lang/String;Ljava/lang/Object;)V".equals(calledDescriptor)
                                    && isInterface;
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                            if (authenticDoneLog) {
                                doneLogCallMatches.incrementAndGet();
                                invokeSystemBridgeObjectReporter(this.mv, SERVER_DONE_REPORTER);
                            }
                            doneLogPattern = 0;
                        }

                        @Override
                        public void visitInsn(int opcode) {
                            doneLogPattern = 0;
                            super.visitInsn(opcode);
                        }

                        @Override
                        public void visitIntInsn(int opcode, int operand) {
                            doneLogPattern = 0;
                            super.visitIntInsn(opcode, operand);
                        }

                        @Override
                        public void visitTypeInsn(int opcode, String type) {
                            doneLogPattern = 0;
                            super.visitTypeInsn(opcode, type);
                        }

                        @Override
                        public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                            doneLogPattern = 0;
                            super.visitJumpInsn(opcode, label);
                        }

                        @Override
                        public void visitIincInsn(int variable, int increment) {
                            doneLogPattern = 0;
                            super.visitIincInsn(variable, increment);
                        }

                        @Override
                        public void visitInvokeDynamicInsn(
                                String name,
                                String descriptor,
                                org.objectweb.asm.Handle bootstrapMethodHandle,
                                Object... bootstrapMethodArguments) {
                            doneLogPattern = 0;
                            super.visitInvokeDynamicInsn(
                                    name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
                        }

                        @Override
                        public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
                            doneLogPattern = 0;
                            super.visitMultiANewArrayInsn(descriptor, dimensions);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if (constructorMatches.get() != 1
                            || constructorReturnMatches.get() != 1
                            || methodMatches.get() != 1
                            || doneLogCallMatches.get() != 1) {
                        throw new IllegalStateException(
                                "pinned MinecraftDedicatedServer constructor/Done startup shape changed");
                    }
                    super.visitEnd();
                }
            }, 0);
            return writer.toByteArray();
        } catch (IllegalClassFormatException failure) {
            throw failure;
        } catch (Throwable failure) {
            IllegalClassFormatException wrapped =
                    new IllegalClassFormatException("MinecraftDedicatedServer startup hook shape is ambiguous");
            wrapped.initCause(failure);
            throw wrapped;
        }
    }

    /** Calls the bridge copy that owns JNI state, even when Knot has an isolated duplicate. */
    private static void invokeSystemBridgeObjectReporter(MethodVisitor method, String reporterName) {
        method.visitLdcInsn(SYSTEM_BRIDGE_CLASS);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/ClassLoader",
                "getSystemClassLoader",
                "()Ljava/lang/ClassLoader;",
                false);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Class",
                "forName",
                "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                false);
        method.visitLdcInsn(reporterName);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(Object.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        method.visitInsn(Opcodes.POP);
    }

    static byte[] transformAbstractPropertiesHandler(byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Minecraft AbstractPropertiesHandler classfile is empty");
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!ABSTRACT_PROPERTIES_HANDLER_CLASS.equals(reader.getClassName())) {
                throw new IllegalClassFormatException(
                        "server properties input hook received unexpected class bytes");
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            AtomicInteger methodMatches = new AtomicInteger();
            AtomicInteger inputStreamCalls = new AtomicInteger();
            AtomicInteger bufferedReaderCalls = new AtomicInteger();
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!"loadProperties".equals(name)
                            || !"(Ljava/nio/file/Path;)Ljava/util/Properties;".equals(descriptor)) {
                        return method;
                    }
                    if ((access & Opcodes.ACC_STATIC) == 0
                            || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                            || methodMatches.incrementAndGet() != 1) {
                        throw new IllegalStateException(
                                "AbstractPropertiesHandler.loadProperties(Path) is not unique and static");
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            if (opcode == Opcodes.INVOKESTATIC
                                    && "java/nio/file/Files".equals(owner)
                                    && "newInputStream".equals(calledName)
                                    && "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;"
                                            .equals(calledDescriptor)) {
                                inputStreamCalls.incrementAndGet();
                                super.visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        "dev/rsfabric/bridge/Phase4NativeEventBridge",
                                        "openPromotionServerPropertiesInputStream",
                                        calledDescriptor,
                                        false);
                                return;
                            }
                            if (opcode == Opcodes.INVOKESTATIC
                                    && "java/nio/file/Files".equals(owner)
                                    && "newBufferedReader".equals(calledName)
                                    && "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;"
                                            .equals(calledDescriptor)) {
                                bufferedReaderCalls.incrementAndGet();
                                super.visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        "dev/rsfabric/bridge/Phase4NativeEventBridge",
                                        "openPromotionServerPropertiesReader",
                                        calledDescriptor,
                                        false);
                                return;
                            }
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if (methodMatches.get() != 1
                            || inputStreamCalls.get() != 1
                            || bufferedReaderCalls.get() != 1) {
                        throw new IllegalStateException(
                                "pinned AbstractPropertiesHandler.loadProperties(Path) read shape changed"
                                        + " (methods=" + methodMatches.get()
                                        + ", input streams=" + inputStreamCalls.get()
                                        + ", fallback readers=" + bufferedReaderCalls.get() + ")");
                    }
                    super.visitEnd();
                }
            }, 0);
            return writer.toByteArray();
        } catch (IllegalClassFormatException failure) {
            throw failure;
        } catch (Throwable failure) {
            IllegalClassFormatException wrapped = new IllegalClassFormatException(
                    "Minecraft AbstractPropertiesHandler input shape is ambiguous");
            wrapped.initCause(failure);
            throw wrapped;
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
            int[] redirectReadyNativeMatches = {0};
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
                    if (REDIRECT_READY_NATIVE.equals(name) && "()V".equals(descriptor)) {
                        redirectReadyNativeMatches[0]++;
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
                                // Replace the Path already on the constructor stack. Keep one copy
                                // for the helper, then swap/pop the original after the helper returns.
                                super.visitInsn(Opcodes.DUP);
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
                                super.visitInsn(Opcodes.SWAP);
                                super.visitInsn(Opcodes.POP);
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
                        addRedirectHelper(helper, verifiedKnotLoader);
                    }
                    if (redirectReadyNativeMatches[0] == 0) {
                        MethodVisitor readinessMethod = super.visitMethod(
                                Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_NATIVE | Opcodes.ACC_SYNTHETIC,
                                REDIRECT_READY_NATIVE,
                                "()V",
                                null,
                                null);
                        readinessMethod.visitEnd();
                    }
                    super.visitEnd();
                }
            };

            reader.accept(visitor, 0);
            if (methodMatches[0] != 1 || constructorMatches[0] != 1 || helperMatches[0] != 0
                    || redirectReadyNativeMatches[0] != 0) {
                throw new IllegalClassFormatException(
                        "Minecraft LevelStorage.createSession bytecode did not match the pinned Yarn 1.20.1 shape"
                                + " (method matches=" + methodMatches[0]
                                + ", session constructor matches=" + constructorMatches[0]
                                + ", redirect helper collisions=" + helperMatches[0]
                                + ", readiness method collisions=" + redirectReadyNativeMatches[0] + ")");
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

    private static void addRedirectHelper(MethodVisitor method, boolean verifiedKnotLoader) {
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
        if (verifiedKnotLoader) {
            method.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    LEVEL_STORAGE_CLASS,
                    REDIRECT_READY_NATIVE,
                    "()V",
                    false);
        }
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

    private static byte[] failClosed(String reason) {
        try {
            System.err.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_FAILED detail=" + reason);
        } catch (Throwable ignored) {
            // Diagnostics must never turn a rejection into a swallowed transformer exception.
        }
        try {
            Runtime.getRuntime().halt(86);
        } catch (Throwable ignored) {
            // Instrumentation treats a transformer exception as an unchanged class. Returning
            // invalid class bytes keeps the JVM from defining an unguarded LevelStorage even
            // when a SecurityManager denies exitVM or another failure blocks halt.
        }
        return REJECTED_CLASSFILE;
    }
}
