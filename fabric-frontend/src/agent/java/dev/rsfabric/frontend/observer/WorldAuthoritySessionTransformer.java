package dev.rsfabric.frontend.observer;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

/** Redirects only Minecraft's resolved world-session path to its inherited authority descriptor. */
final class WorldAuthoritySessionTransformer implements ClassFileTransformer {
    private static final byte[] REJECTED_CLASSFILE = {0, 0, 0, 0};
    private static final PrintStream DIAGNOSTIC_STREAM =
            new PrintStream(new FileOutputStream(FileDescriptor.err), true);
    private static final String LEVEL_STORAGE_CLASS = PinnedMinecraft1201Methods.LEVEL_STORAGE;
    private static final String MINECRAFT_SERVER_CLASS = PinnedMinecraft1201Methods.MINECRAFT_SERVER;
    private static final String MINECRAFT_DEDICATED_SERVER_CLASS =
            PinnedMinecraft1201Methods.DEDICATED_SERVER;
    private static final String SERVER_MAIN_CLASS = PinnedMinecraft1201Methods.SERVER_MAIN;
    private static final String SERVER_SHUTDOWN_HOOK_CLASS = PinnedMinecraft1201Methods.SERVER_SHUTDOWN_HOOK;
    private static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            PinnedMinecraft1201Methods.SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR;
    private static final String SLF4J_LOGGER_CLASS = "org/slf4j/Logger";
    private static final String SERVER_NETWORK_IO_CLASS = PinnedMinecraft1201Methods.SERVER_NETWORK_IO;
    private static final String SERVER_NETWORK_IO_GETTER_DESCRIPTOR =
            "()Lnet/minecraft/server/ServerNetworkIo;";
    private static final String SERVER_NETWORK_BIND_DESCRIPTOR = "(Ljava/net/InetAddress;I)V";
    private static final String DEDICATED_LOAD_WORLD_DESCRIPTOR = "()V";
    private static final String SERVER_DONE_LOG_MESSAGE = "Done ({})! For help, type \"help\"";
    private static final String SERVER_READINESS_BRIDGE_CLASS =
            "dev.rsfabric.bridge.Phase8ServerReadinessBridge";
    private static final String KNOT_CLASS_LOADER_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String CREATE_SESSION_METHOD = "createSession";
    private static final String CREATE_SESSION_DESCRIPTOR = PinnedMinecraft1201Methods.CREATE_SESSION_DESCRIPTOR;
    private static final String SESSION_CLASS = "net/minecraft/world/level/storage/LevelStorage$Session";
    private static final String SESSION_CONSTRUCTOR_DESCRIPTOR =
            "(Lnet/minecraft/world/level/storage/LevelStorage;Ljava/lang/String;Ljava/nio/file/Path;)V";
    private static final String REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";
    private static final String REDIRECT_HELPER_DESCRIPTOR =
            "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;";
    private final int worldDirectoryFd;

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
        if (!isLoaderGuardTarget(className)) {
            return null;
        }
        try {
            if (loader == null) {
                return failClosed("Minecraft server class was presented by the bootstrap class loader");
            }
            if (classBeingRedefined != null) {
                return failClosed("Minecraft server class was redefined after initial definition");
            }
            if (!isTrustedKnotLoader(loader)) {
                ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
                Class<?> expectedKnotLoader = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
                return failClosed("Minecraft server class " + className
                        + " was presented by a non-Knot defining loader: actual="
                        + loader.getClass().getName()
                        + ", actualLoaderDefiner=" + loader.getClass().getClassLoader()
                        + ", expected=" + expectedKnotLoader.getName()
                        + ", expectedDefiner=" + expectedKnotLoader.getClassLoader()
                        + ", definitionRequest=" + classDefinitionRequestStack());
            }
            // The Instrumentation callback is only a loader-identity guard. The exact
            // post-Mixin bytes are pinned and rewritten in Knot's getPostMixinClassByteArray
            // return hook, before they reach any class-definition path.
            return null;
        } catch (Throwable error) {
            logTransformError(className, error);
            return failClosed("Minecraft server class loader identity could not be verified");
        }
    }

    static boolean isLoaderGuardTarget(String className) {
        return PinnedNetty4182Classes.isPinnedClass(className)
                || LEVEL_STORAGE_CLASS.equals(className)
                || PinnedMinecraft1201Methods.LEVEL_STORAGE_SESSION.equals(className)
                || PinnedMinecraft1201Methods.LEVEL_STORAGE_LEVEL_SAVE.equals(className)
                || PinnedMinecraft1201Methods.SESSION_LOCK.equals(className)
                || MINECRAFT_SERVER_CLASS.equals(className)
                || SERVER_NETWORK_IO_CLASS.equals(className)
                || PinnedMinecraft1201Methods.ABSTRACT_PROPERTIES_HANDLER.equals(className)
                || PinnedMinecraft1201Methods.SERVER_PROPERTIES_HANDLER.equals(className)
                || PinnedMinecraft1201Methods.SERVER_PROPERTIES_LOADER.equals(className)
                || PinnedMinecraft1201Methods.SERVER_WORLD_GEN_PROPERTIES.equals(className)
                || PinnedMinecraft1201Methods.SERVER_PROPERTY_ACCESSOR.equals(className)
                || PinnedMinecraft1201Methods.SERVER_RESOURCE_PACK_PROPERTIES.equals(className)
                || PinnedMinecraft1201Methods.DATA_PACK_SETTINGS.equals(className)
                || PinnedMinecraft1201Methods.GENERATOR_OPTIONS.equals(className)
                || MINECRAFT_DEDICATED_SERVER_CLASS.equals(className)
                || SERVER_MAIN_CLASS.equals(className)
                || SERVER_SHUTDOWN_HOOK_CLASS.equals(className);
    }

    /** Pins and rewrites bytes at Fabric Knot's post-Mixin return boundary. */
    byte[] transformPostMixinClassFromKnot(String binaryName, byte[] postMixinBytes, ClassLoader loader) {
        String className = binaryName == null ? null : binaryName.replace('.', '/');
        boolean levelStorage = LEVEL_STORAGE_CLASS.equals(className);
        boolean levelStorageSession = PinnedMinecraft1201Methods.LEVEL_STORAGE_SESSION.equals(className);
        boolean levelSave = PinnedMinecraft1201Methods.LEVEL_STORAGE_LEVEL_SAVE.equals(className);
        boolean sessionLock = PinnedMinecraft1201Methods.SESSION_LOCK.equals(className);
        boolean minecraftServer = MINECRAFT_SERVER_CLASS.equals(className);
        boolean serverNetworkIo = SERVER_NETWORK_IO_CLASS.equals(className);
        boolean serverPropertiesClass = PinnedMinecraft1201Methods.ABSTRACT_PROPERTIES_HANDLER.equals(className)
                || PinnedMinecraft1201Methods.SERVER_PROPERTIES_HANDLER.equals(className)
                || PinnedMinecraft1201Methods.SERVER_PROPERTIES_LOADER.equals(className)
                || PinnedMinecraft1201Methods.SERVER_WORLD_GEN_PROPERTIES.equals(className)
                || PinnedMinecraft1201Methods.SERVER_PROPERTY_ACCESSOR.equals(className)
                || PinnedMinecraft1201Methods.SERVER_RESOURCE_PACK_PROPERTIES.equals(className)
                || PinnedMinecraft1201Methods.DATA_PACK_SETTINGS.equals(className)
                || PinnedMinecraft1201Methods.GENERATOR_OPTIONS.equals(className);
        boolean dedicatedServer = MINECRAFT_DEDICATED_SERVER_CLASS.equals(className);
        boolean serverMain = SERVER_MAIN_CLASS.equals(className);
        boolean shutdownHook = SERVER_SHUTDOWN_HOOK_CLASS.equals(className);
        boolean pinnedNettyClass = PinnedNetty4182Classes.isPinnedClass(className);
        if (!levelStorage && !levelStorageSession && !levelSave && !sessionLock
                && !minecraftServer && !serverNetworkIo && !serverPropertiesClass
                && !dedicatedServer && !serverMain && !shutdownHook && !pinnedNettyClass) {
            return postMixinBytes;
        }
        try {
            if (loader == null || !isTrustedKnotLoader(loader)) {
                return failClosed("post-Mixin Minecraft bytes did not belong to the active Knot class loader");
            }
            if (postMixinBytes == null || postMixinBytes.length == 0) {
                return failClosed("Knot returned empty post-Mixin bytes for " + className);
            }
            if (pinnedNettyClass) {
                if (!PinnedNetty4182Classes.matches(className, postMixinBytes)) {
                    logDiagnostic(
                            "RS_FABRIC_PHASE8_NETTY_BIND_PIN_MISMATCH source=knot-post-mixin class=%s expected=%s actual=%s%n",
                            className,
                            PinnedNetty4182Classes.expectedFingerprint(className),
                            PinnedNetty4182Classes.fingerprint(className, postMixinBytes));
                    return failClosed(
                            "post-Mixin Netty 4.1.82.Final bind class differs from its pinned bytecode: " + className);
                }
                logDiagnostic(
                        "RS_FABRIC_PHASE8_NETTY_BIND_PIN_INSTALLED source=knot-post-mixin class=%s loader_identity=verified_knot%n",
                        className);
                if (PinnedNetty4182Classes.ABSTRACT_BOOTSTRAP.equals(className)) {
                    return transformAbstractBootstrapRegistration(postMixinBytes);
                }
                if (PinnedNetty4182Classes.ABSTRACT_CHANNEL_UNSAFE.equals(className)) {
                    return transformAbstractChannelRegistration(postMixinBytes);
                }
                return postMixinBytes;
            }
            String dedicatedServerOverride = dedicatedServer
                    ? PinnedMinecraft1201Methods.unpinnedDedicatedServerLifecycleOverride(postMixinBytes)
                    : null;
            if (dedicatedServerOverride != null) {
                String reason = "loadWorld()V".equals(dedicatedServerOverride)
                        ? "post-Mixin MinecraftDedicatedServer declares a virtual loadWorld override"
                        : "post-Mixin MinecraftDedicatedServer declares an unauthenticated virtual lifecycle override: "
                                + dedicatedServerOverride;
                return failClosed(reason);
            }
            if (!PinnedMinecraft1201Methods.matchesPinnedReadinessMethods(className, postMixinBytes)) {
                try {
                    Map<String, String> expected =
                            PinnedMinecraft1201Methods.expectedFingerprintsForClass(className);
                    Map<String, String> actual =
                            PinnedMinecraft1201Methods.fingerprintsForClass(className, postMixinBytes);
                    if (serverNetworkIo) {
                        logDiagnostic(
                                "RS_FABRIC_WORLD_AUTHORITY_SESSION_PIN_MISMATCH source=knot-post-mixin class=%s expected=%s actual=%s readiness_fields=%s readiness_closure_methods=%s%n",
                                className,
                                expected,
                                actual,
                                PinnedMinecraft1201Methods.readinessFieldDeclarations(className, postMixinBytes),
                                PinnedMinecraft1201Methods.readinessClosureMethodFingerprints(
                                        className, postMixinBytes));
                    } else {
                        logDiagnostic(
                                "RS_FABRIC_WORLD_AUTHORITY_SESSION_PIN_MISMATCH source=knot-post-mixin class=%s shutdown_hook_registration=%s expected=%s actual=%s%n",
                                className,
                                serverMain && PinnedMinecraft1201Methods.hasShutdownHookRegistration(postMixinBytes),
                                expected,
                                actual);
                    }
                } catch (RuntimeException fingerprintError) {
                    logDiagnostic(
                            "RS_FABRIC_WORLD_AUTHORITY_SESSION_PIN_MISMATCH source=knot-post-mixin class=%s fingerprint_error=%s message=%s%n",
                            className,
                            fingerprintError.getClass().getName(),
                            String.valueOf(fingerprintError.getMessage()).replace('\n', ' '));
                }
                String reason = levelStorage
                        ? "post-Mixin LevelStorage session method differs from the pinned 1.20.1 bytecode"
                        : levelStorageSession
                                ? "post-Mixin LevelStorage.Session constructor/accessor differs from the pinned 1.20.1 bytecode"
                                : levelSave
                                        ? "post-Mixin LevelSave path construction/accessor differs from the pinned 1.20.1 bytecode"
                                        : sessionLock
                                                ? "post-Mixin SessionLock creation differs from the pinned 1.20.1 bytecode"
                                                : serverMain
                                ? "post-Mixin Minecraft main/shutdown-hook registration differs from the pinned 1.20.1 bytecode"
                                : shutdownHook
                                        ? "post-Mixin Minecraft shutdown-hook implementation differs from the pinned 1.20.1 bytecode"
                                                : serverPropertiesClass
                                                        ? "post-Mixin Minecraft server.properties handler implementation differs from the pinned 1.20.1 bytecode"
                                        : "post-Mixin Minecraft readiness/control methods differ from the pinned 1.20.1 bytecode";
                return failClosed(reason);
            }
            byte[] transformed = levelStorage
                    ? transformLevelStorage(postMixinBytes, worldDirectoryFd, true)
                    : serverNetworkIo ? transformServerNetworkIoBind(postMixinBytes)
                    : dedicatedServer
                            ? transformDedicatedServerStartup(postMixinBytes)
                            : serverMain ? transformServerMainStartup(postMixinBytes, loader) : postMixinBytes;
            if (levelStorage) {
                registerVerifiedKnotLoader(loader);
            }
            logDiagnostic(
                    "RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=%d loader=%s loader_identity=verified_knot source=knot-post-mixin class=%s%n",
                    worldDirectoryFd,
                    loader.getClass().getName(),
                    className);
            return transformed;
        } catch (Throwable error) {
            logTransformError(className, error);
            return failClosed("pinned post-Mixin Minecraft classes could not be safely transformed");
        }
    }

    static byte[] transformServerNetworkIoBind(byte[] classfileBuffer) throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Minecraft ServerNetworkIo classfile is empty");
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!SERVER_NETWORK_IO_CLASS.equals(reader.getClassName())) {
                throw new IllegalClassFormatException("ServerNetworkIo bind hook received unexpected bytes");
            }
            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
            int bootstrapLocal = findMethodMaxLocals(
                    classfileBuffer, "bind", SERVER_NETWORK_BIND_DESCRIPTOR);
            AtomicInteger bindMethodMatches = new AtomicInteger();
            AtomicInteger bindCallMatches = new AtomicInteger();
            AtomicInteger syncCallMatches = new AtomicInteger();
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if (!"bind".equals(name) || !SERVER_NETWORK_BIND_DESCRIPTOR.equals(descriptor)) {
                        return method;
                    }
                    if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                            || bindMethodMatches.incrementAndGet() != 1) {
                        throw new IllegalStateException("ServerNetworkIo.bind is not unique and concrete");
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        private boolean awaitingSync;

                        @Override
                        public void visitMethodInsn(
                                int opcode,
                                String owner,
                                String calledName,
                                String calledDescriptor,
                                boolean isInterface) {
                            boolean serverBootstrapBind = opcode == Opcodes.INVOKEVIRTUAL
                                    && "io/netty/bootstrap/ServerBootstrap".equals(owner)
                                    && "bind".equals(calledName)
                                    && "()Lio/netty/channel/ChannelFuture;".equals(calledDescriptor);
                            boolean completedSync = opcode == Opcodes.INVOKEINTERFACE
                                    && "io/netty/channel/ChannelFuture".equals(owner)
                                    && "syncUninterruptibly".equals(calledName)
                                    && "()Lio/netty/channel/ChannelFuture;".equals(calledDescriptor)
                                    && isInterface;
                            if (serverBootstrapBind) {
                                if (awaitingSync || bindCallMatches.incrementAndGet() != 1) {
                                    throw new IllegalStateException(
                                            "ServerNetworkIo.bind contains an ambiguous Netty bind call");
                                }
                                awaitingSync = true;
                            } else if (completedSync) {
                                if (!awaitingSync || syncCallMatches.incrementAndGet() != 1) {
                                    throw new IllegalStateException(
                                            "Netty bind future is not synchronized through the pinned call site");
                                }
                                awaitingSync = false;
                            }
                            if (serverBootstrapBind) {
                                // Run the exact bind through a bridge-owned try/finally scope. It
                                // returns the original ChannelFuture and always clears registration
                                // state if Netty throws before the pinned call site can continue.
                                this.mv.visitVarInsn(Opcodes.ASTORE, bootstrapLocal);
                                invokeSystemBridgeServerNetworkBindAndSync(this.mv, bootstrapLocal);
                            } else if (completedSync) {
                                // The bridge performs the pinned wait before retaining the receipt so
                                // an exceptional sync cannot leave a stale capture on this thread.
                            } else {
                                super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                            }
                        }

                        @Override
                        public void visitEnd() {
                            if (awaitingSync) {
                                throw new IllegalStateException(
                                        "ServerNetworkIo bind future is not followed by the pinned sync call");
                            }
                            super.visitEnd();
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if (bindMethodMatches.get() != 1
                            || bindCallMatches.get() != 1
                            || syncCallMatches.get() != 1) {
                        throw new IllegalStateException(
                                "ServerNetworkIo.bind does not contain one pinned Netty bind/sync chain");
                    }
                    super.visitEnd();
                }
            }, 0);
            return writer.toByteArray();
        } catch (IllegalClassFormatException malformed) {
            throw malformed;
        } catch (RuntimeException malformed) {
            IllegalClassFormatException failure = new IllegalClassFormatException(
                    "ServerNetworkIo bind future capture does not match pinned Minecraft 1.20.1 bytecode");
            failure.initCause(malformed);
            throw failure;
        }
    }

    static byte[] transformAbstractBootstrapRegistration(byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Netty AbstractBootstrap classfile is empty");
        }
        try {
            ClassNode type = new ClassNode(Opcodes.ASM9);
            new ClassReader(classfileBuffer).accept(type, 0);
            if (!PinnedNetty4182Classes.ABSTRACT_BOOTSTRAP.equals(type.name)) {
                throw new IllegalClassFormatException("registration guard received unexpected Netty bytes");
            }
            int methodMatches = 0;
            int bindProducerMethodMatches = 0;
            int registerCalls = 0;
            for (MethodNode method : type.methods) {
                if ("doBind0".equals(method.name)
                        && ("(Lio/netty/channel/ChannelFuture;Lio/netty/channel/Channel;Ljava/net/SocketAddress;"
                                + "Lio/netty/channel/ChannelPromise;)V").equals(method.desc)) {
                    if ((method.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC
                            | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE))
                                    != (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC)
                            || bindProducerMethodMatches++ != 0) {
                        throw new IllegalStateException("AbstractBootstrap.doBind0 is not unique and private static");
                    }
                    InsnList preBindGuard = new InsnList();
                    appendSystemBridgePreBindRegistrationGuard(preBindGuard);
                    method.instructions.insert(preBindGuard);
                    continue;
                }
                if (!"initAndRegister".equals(method.name)
                        || !"()Lio/netty/channel/ChannelFuture;".equals(method.desc)) {
                    continue;
                }
                if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || methodMatches++ != 0) {
                    throw new IllegalStateException("AbstractBootstrap.initAndRegister is not unique and concrete");
                }
                int factoryCalls = 0;
                for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;
                        instruction = instruction.getNext()) {
                    if (instruction instanceof MethodInsnNode call
                            && call.getOpcode() == Opcodes.INVOKEINTERFACE
                            && "io/netty/bootstrap/ChannelFactory".equals(call.owner)
                            && "newChannel".equals(call.name)
                            && "()Lio/netty/channel/Channel;".equals(call.desc)
                            && call.itf) {
                        factoryCalls++;
                    }
                }
                if (factoryCalls != 1) {
                    throw new IllegalStateException("AbstractBootstrap does not create one factory channel");
                }
                int factoryChannelLocal = 1;
                int registrationFutureLocal = method.maxLocals++;
                for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;) {
                    AbstractInsnNode next = instruction.getNext();
                    if (instruction instanceof MethodInsnNode call
                            && call.getOpcode() == Opcodes.INVOKEINTERFACE
                            && "io/netty/channel/EventLoopGroup".equals(call.owner)
                            && "register".equals(call.name)
                            && "(Lio/netty/channel/Channel;)Lio/netty/channel/ChannelFuture;".equals(call.desc)
                            && call.itf) {
                        if (++registerCalls != 1) {
                            throw new IllegalStateException("AbstractBootstrap has ambiguous event-loop registrations");
                        }
                        InsnList begin = new InsnList();
                        appendSystemBridgeBeginServerBindRegistration(begin, 0, factoryChannelLocal);
                        method.instructions.insertBefore(instruction, begin);
                        InsnList guard = new InsnList();
                        guard.add(new InsnNode(Opcodes.DUP));
                        guard.add(new VarInsnNode(Opcodes.ASTORE, registrationFutureLocal));
                        appendSystemBridgeRegistrationGuard(
                                guard, factoryChannelLocal, registrationFutureLocal);
                        method.instructions.insert(instruction, guard);
                    }
                    instruction = next;
                }
                if (registerCalls != 1) {
                    throw new IllegalStateException("AbstractBootstrap has no unique event-loop registration call");
                }
            }
            if (methodMatches != 1 || bindProducerMethodMatches != 1) {
                throw new IllegalStateException(
                        "AbstractBootstrap registration or pre-bind producer is missing or ambiguous");
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            type.accept(writer);
            return writer.toByteArray();
        } catch (IllegalClassFormatException malformed) {
            throw malformed;
        } catch (RuntimeException malformed) {
            IllegalClassFormatException failure = new IllegalClassFormatException(
                    "Netty registration channel guard does not match pinned 4.1.82.Final bytecode");
            failure.initCause(malformed);
            throw failure;
        }
    }

    static byte[] transformAbstractChannelRegistration(byte[] classfileBuffer)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Netty AbstractUnsafe class is empty");
        }
        try {
            ClassNode type = new ClassNode(Opcodes.ASM9);
            new ClassReader(classfileBuffer).accept(type, 0);
            if (!PinnedNetty4182Classes.ABSTRACT_CHANNEL_UNSAFE.equals(type.name)) {
                throw new IllegalClassFormatException("registration receipt received unexpected Netty bytes");
            }
            int methodMatches = 0;
            int successCalls = 0;
            for (MethodNode method : type.methods) {
                if (!"register0".equals(method.name)
                        || !"(Lio/netty/channel/ChannelPromise;)V".equals(method.desc)) {
                    continue;
                }
                if ((method.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || methodMatches++ != 0) {
                    throw new IllegalStateException("AbstractUnsafe.register0 is not unique and concrete");
                }
                for (AbstractInsnNode instruction = method.instructions.getFirst(); instruction != null;
                        instruction = instruction.getNext()) {
                    if (!(instruction instanceof MethodInsnNode call)
                            || call.getOpcode() != Opcodes.INVOKEVIRTUAL
                            || !PinnedNetty4182Classes.ABSTRACT_CHANNEL_UNSAFE.equals(call.owner)
                            || !"safeSetSuccess".equals(call.name)
                            || !"(Lio/netty/channel/ChannelPromise;)V".equals(call.desc)) {
                        continue;
                    }
                    if (++successCalls != 1) {
                        throw new IllegalStateException("AbstractUnsafe.register0 has ambiguous success paths");
                    }
                    InsnList receipt = new InsnList();
                    int channelLocal = method.maxLocals++;
                    receipt.add(new VarInsnNode(Opcodes.ALOAD, 0));
                    receipt.add(new FieldInsnNode(
                            Opcodes.GETFIELD,
                            PinnedNetty4182Classes.ABSTRACT_CHANNEL_UNSAFE,
                            "this$0",
                            "Lio/netty/channel/AbstractChannel;"));
                    receipt.add(new VarInsnNode(Opcodes.ASTORE, channelLocal));
                    appendSystemBridgeChannelRegistrationReceipt(receipt, channelLocal);
                    method.instructions.insertBefore(instruction, receipt);
                }
            }
            if (methodMatches != 1 || successCalls != 1) {
                throw new IllegalStateException("AbstractUnsafe.register0 lacks one pinned success path");
            }
            ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            type.accept(writer);
            return writer.toByteArray();
        } catch (IllegalClassFormatException malformed) {
            throw malformed;
        } catch (RuntimeException malformed) {
            IllegalClassFormatException failure = new IllegalClassFormatException(
                    "Netty registration success receipt does not match pinned 4.1.82.Final bytecode");
            failure.initCause(malformed);
            throw failure;
        }
    }

    private static void appendSystemBridgeChannelRegistrationReceipt(InsnList instructions, int channelLocal) {
        instructions.add(new LdcInsnNode(SERVER_READINESS_BRIDGE_CLASS));
        instructions.add(new InsnNode(Opcodes.ICONST_0));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/ClassLoader",
                "getSystemClassLoader",
                "()Ljava/lang/ClassLoader;",
                false));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/Class",
                "forName",
                "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                false));
        instructions.add(new LdcInsnNode("recordServerChannelRegistration"));
        instructions.add(new InsnNode(Opcodes.ICONST_1));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Class"));
        instructions.add(new InsnNode(Opcodes.DUP));
        instructions.add(new InsnNode(Opcodes.ICONST_0));
        instructions.add(new LdcInsnNode(org.objectweb.asm.Type.getType(Object.class)));
        instructions.add(new InsnNode(Opcodes.AASTORE));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false));
        instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        instructions.add(new InsnNode(Opcodes.ICONST_1));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        instructions.add(new InsnNode(Opcodes.DUP));
        instructions.add(new InsnNode(Opcodes.ICONST_0));
        instructions.add(new VarInsnNode(Opcodes.ALOAD, channelLocal));
        instructions.add(new InsnNode(Opcodes.AASTORE));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false));
        instructions.add(new InsnNode(Opcodes.POP));
    }

    private static void appendSystemBridgeBeginServerBindRegistration(
            InsnList instructions, int bootstrapLocal, int factoryChannelLocal) {
        instructions.add(new LdcInsnNode("dev.rsfabric.bridge.Phase8ServerReadinessBridge"));
        instructions.add(new InsnNode(Opcodes.ICONST_0));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/ClassLoader",
                "getSystemClassLoader",
                "()Ljava/lang/ClassLoader;",
                false));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/Class",
                "forName",
                "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                false));
        instructions.add(new LdcInsnNode("beginServerBindRegistration"));
        instructions.add(new InsnNode(Opcodes.ICONST_2));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Class"));
        for (int index = 0; index < 2; index++) {
            instructions.add(new InsnNode(Opcodes.DUP));
            instructions.add(new InsnNode(index == 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1));
            instructions.add(new LdcInsnNode(org.objectweb.asm.Type.getType(Object.class)));
            instructions.add(new InsnNode(Opcodes.AASTORE));
        }
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false));
        instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        instructions.add(new InsnNode(Opcodes.ICONST_2));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        int[] slots = {bootstrapLocal, factoryChannelLocal};
        for (int index = 0; index < slots.length; index++) {
            instructions.add(new InsnNode(Opcodes.DUP));
            instructions.add(new InsnNode(index == 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1));
            instructions.add(new VarInsnNode(Opcodes.ALOAD, slots[index]));
            instructions.add(new InsnNode(Opcodes.AASTORE));
        }
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false));
        instructions.add(new InsnNode(Opcodes.POP));
    }

    private static void appendSystemBridgeRegistrationGuard(
            InsnList instructions, int factoryChannelLocal, int registrationFutureLocal) {
        instructions.add(new LdcInsnNode("dev.rsfabric.bridge.Phase8ServerReadinessBridge"));
        instructions.add(new InsnNode(Opcodes.ICONST_0));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/ClassLoader",
                "getSystemClassLoader",
                "()Ljava/lang/ClassLoader;",
                false));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/Class",
                "forName",
                "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                false));
        instructions.add(new LdcInsnNode("assertRegisteredServerChannelMatchesFactory"));
        instructions.add(new InsnNode(Opcodes.ICONST_3));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Class"));
        for (int index = 0; index < 3; index++) {
            instructions.add(new InsnNode(Opcodes.DUP));
            instructions.add(new InsnNode(index == 0 ? Opcodes.ICONST_0 : index == 1 ? Opcodes.ICONST_1 : Opcodes.ICONST_2));
            instructions.add(new LdcInsnNode(org.objectweb.asm.Type.getType(Object.class)));
            instructions.add(new InsnNode(Opcodes.AASTORE));
        }
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false));
        instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        instructions.add(new InsnNode(Opcodes.ICONST_3));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        int[] slots = {0, factoryChannelLocal, registrationFutureLocal};
        for (int index = 0; index < slots.length; index++) {
            instructions.add(new InsnNode(Opcodes.DUP));
            instructions.add(new InsnNode(index == 0 ? Opcodes.ICONST_0 : index == 1 ? Opcodes.ICONST_1 : Opcodes.ICONST_2));
            instructions.add(new VarInsnNode(Opcodes.ALOAD, slots[index]));
            instructions.add(new InsnNode(Opcodes.AASTORE));
        }
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false));
        instructions.add(new InsnNode(Opcodes.POP));
    }

    private static void appendSystemBridgePreBindRegistrationGuard(InsnList instructions) {
        instructions.add(new LdcInsnNode("dev.rsfabric.bridge.Phase8ServerReadinessBridge"));
        instructions.add(new InsnNode(Opcodes.ICONST_0));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/ClassLoader",
                "getSystemClassLoader",
                "()Ljava/lang/ClassLoader;",
                false));
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKESTATIC,
                "java/lang/Class",
                "forName",
                "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                false));
        instructions.add(new LdcInsnNode("assertServerChannelRegisteredBeforeBootstrapBind"));
        instructions.add(new InsnNode(Opcodes.ICONST_2));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Class"));
        for (int index = 0; index < 2; index++) {
            instructions.add(new InsnNode(Opcodes.DUP));
            instructions.add(new InsnNode(index == 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1));
            instructions.add(new LdcInsnNode(org.objectweb.asm.Type.getType(Object.class)));
            instructions.add(new InsnNode(Opcodes.AASTORE));
        }
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false));
        instructions.add(new InsnNode(Opcodes.ACONST_NULL));
        instructions.add(new InsnNode(Opcodes.ICONST_2));
        instructions.add(new TypeInsnNode(Opcodes.ANEWARRAY, "java/lang/Object"));
        for (int index = 0; index < 2; index++) {
            instructions.add(new InsnNode(Opcodes.DUP));
            instructions.add(new InsnNode(index == 0 ? Opcodes.ICONST_0 : Opcodes.ICONST_1));
            instructions.add(new VarInsnNode(Opcodes.ALOAD, index));
            instructions.add(new InsnNode(Opcodes.AASTORE));
        }
        instructions.add(new MethodInsnNode(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false));
        instructions.add(new InsnNode(Opcodes.POP));
    }

    private static void invokeSystemBridgeServerNetworkBindAndSync(MethodVisitor method, int bootstrapLocal) {
        method.visitLdcInsn(SERVER_READINESS_BRIDGE_CLASS);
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
        method.visitLdcInsn("bindServerNetworkIoAndSync");
        method.visitInsn(Opcodes.ICONST_4);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(Object.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(Object.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(java.net.InetAddress.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_3);
        method.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Integer", "TYPE", "Ljava/lang/Class;");
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ICONST_4);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitVarInsn(Opcodes.ALOAD, bootstrapLocal);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_3);
        method.visitVarInsn(Opcodes.ILOAD, 2);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "valueOf",
                "(I)Ljava/lang/Integer;",
                false);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        method.visitTypeInsn(Opcodes.CHECKCAST, "io/netty/channel/ChannelFuture");
    }

    static void logTransformError(String className, Throwable error) {
        try {
            String message = String.valueOf(error.getMessage()).replace('\n', ' ').replace('\r', ' ');
            logDiagnostic(
                    "RS_FABRIC_WORLD_AUTHORITY_SESSION_TRANSFORM_ERROR class=%s error=%s message=%s%n",
                    className,
                    error.getClass().getName(),
                    message);
        } catch (Throwable ignored) {
            // Throwable diagnostics must not interrupt the fail-closed class-byte return.
        }
    }

    private static void logDiagnostic(String format, Object... arguments) {
        try {
            DIAGNOSTIC_STREAM.printf(format, arguments);
        } catch (Throwable ignored) {
            // Native stderr is best-effort and must not change transform behavior.
        }
    }

    static byte[] transformServerMainStartup(byte[] classfileBuffer)
            throws IllegalClassFormatException {
        return transformServerMainStartup(classfileBuffer, WorldAuthoritySessionTransformer.class.getClassLoader());
    }

    static byte[] transformServerMainStartup(byte[] classfileBuffer, ClassLoader classLoader)
            throws IllegalClassFormatException {
        if (classfileBuffer == null || classfileBuffer.length == 0) {
            throw new IllegalClassFormatException("Minecraft Main classfile is empty");
        }
        try {
            ClassReader reader = new ClassReader(classfileBuffer);
            if (!SERVER_MAIN_CLASS.equals(reader.getClassName())) {
                throw new IllegalClassFormatException("Minecraft Main preflight received unexpected bytes");
            }
            ClassNode type = new ClassNode(Opcodes.ASM9);
            reader.accept(type, 0);
            List<MethodNode> mains = type.methods.stream()
                    .filter(method -> "main".equals(method.name)
                            && PinnedMinecraft1201Methods.SERVER_MAIN_DESCRIPTOR.equals(method.desc))
                    .toList();
            if (mains.size() != 1 || (mains.get(0).access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT
                    | Opcodes.ACC_NATIVE)) != Opcodes.ACC_STATIC) {
                throw new IllegalStateException("pinned Minecraft Main.main method is not unique and concrete");
            }
            MethodNode main = mains.get(0);
            MethodInsnNode serverStart = findServerStartCall(main);
            MethodInsnNode hookRegistration = findShutdownHookRegistration(main);
            AbstractInsnNode castInstruction = serverStart.getNext();
            AbstractInsnNode serverStoreInstruction = castInstruction == null ? null : castInstruction.getNext();
            if (!(castInstruction instanceof TypeInsnNode cast)
                    || cast.getOpcode() != Opcodes.CHECKCAST
                    || !MINECRAFT_DEDICATED_SERVER_CLASS.equals(cast.desc)
                    || !(serverStoreInstruction instanceof VarInsnNode serverStore)
                    || serverStore.getOpcode() != Opcodes.ASTORE) {
                throw new IllegalStateException("pinned Minecraft Main.startServer result shape changed");
            }

            LabelNode beforeServerStart = new LabelNode();
            main.instructions.insertBefore(serverStart, beforeServerStart);
            int overlappingFailureHandlers = 0;
            int serverStartPosition = main.instructions.indexOf(serverStart);
            int registrationPosition = main.instructions.indexOf(hookRegistration);
            for (TryCatchBlockNode handler : main.tryCatchBlocks) {
                int protectedStart = main.instructions.indexOf(handler.start);
                int protectedEnd = main.instructions.indexOf(handler.end);
                if (protectedStart < 0 || protectedEnd < 0) {
                    throw new IllegalStateException("Minecraft Main exception table has an unresolved label");
                }
                if (protectedStart <= registrationPosition && protectedEnd > serverStartPosition) {
                    if (++overlappingFailureHandlers != 1
                            || !"java/lang/Exception".equals(handler.type)) {
                        throw new IllegalStateException(
                                "Minecraft Main has an unsupported exception edge across startup registration");
                    }
                    // Keep the vanilla fatal-log path for failure before server startup.
                    // Any exception after the server thread exists is routed through the
                    // cleanup handler inserted below, where it stops the server first.
                    handler.end = beforeServerStart;
                }
            }
            if (overlappingFailureHandlers != 1) {
                throw new IllegalStateException("Minecraft Main lost its pinned startup failure handler");
            }

            int startedServerLocal = main.maxLocals++;
            int failureLocal = main.maxLocals++;
            LabelNode cleanupStart = new LabelNode();
            LabelNode cleanupEnd = new LabelNode();
            LabelNode cleanupHandler = new LabelNode();
            InsnList captureServerAndOpenCleanup = new InsnList();
            captureServerAndOpenCleanup.add(new VarInsnNode(Opcodes.ASTORE, startedServerLocal));
            captureServerAndOpenCleanup.add(cleanupStart);
            captureServerAndOpenCleanup.add(new VarInsnNode(Opcodes.ALOAD, startedServerLocal));
            captureServerAndOpenCleanup.add(new TypeInsnNode(Opcodes.CHECKCAST, MINECRAFT_DEDICATED_SERVER_CLASS));
            captureServerAndOpenCleanup.add(new VarInsnNode(Opcodes.ASTORE, serverStore.var));
            main.instructions.insert(serverStart, captureServerAndOpenCleanup);
            main.instructions.remove(castInstruction);
            main.instructions.remove(serverStoreInstruction);
            main.instructions.insert(hookRegistration, cleanupEnd);

            InsnList cleanup = new InsnList();
            cleanup.add(cleanupHandler);
            cleanup.add(new VarInsnNode(Opcodes.ASTORE, failureLocal));
            cleanup.add(new VarInsnNode(Opcodes.ALOAD, startedServerLocal));
            cleanup.add(new InsnNode(Opcodes.ICONST_1));
            cleanup.add(new MethodInsnNode(
                    Opcodes.INVOKEVIRTUAL,
                    MINECRAFT_SERVER_CLASS,
                    "stop",
                    "(Z)V",
                    false));
            cleanup.add(new VarInsnNode(Opcodes.ALOAD, failureLocal));
            cleanup.add(new InsnNode(Opcodes.ATHROW));
            main.instructions.add(cleanup);
            main.tryCatchBlocks.add(0, new TryCatchBlockNode(
                    cleanupStart, cleanupEnd, cleanupHandler, "java/lang/Throwable"));

            // Validate the shutdown hook before Main starts the server thread.
            InsnList preflight = new InsnList();
            preflight.add(new org.objectweb.asm.tree.LdcInsnNode(SERVER_SHUTDOWN_HOOK_CLASS.replace('/', '.')));
            preflight.add(new InsnNode(Opcodes.ICONST_0));
            preflight.add(new org.objectweb.asm.tree.LdcInsnNode(org.objectweb.asm.Type.getObjectType(SERVER_MAIN_CLASS)));
            preflight.add(new MethodInsnNode(
                    Opcodes.INVOKEVIRTUAL,
                    "java/lang/Class",
                    "getClassLoader",
                    "()Ljava/lang/ClassLoader;",
                    false));
            preflight.add(new MethodInsnNode(
                    Opcodes.INVOKESTATIC,
                    "java/lang/Class",
                    "forName",
                    "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;",
                    false));
            preflight.add(new InsnNode(Opcodes.POP));
            main.instructions.insert(preflight);

            ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS) {
                @Override
                protected String getCommonSuperClass(String first, String second) {
                    try {
                        Class<?> firstClass = Class.forName(first.replace('/', '.'), false, classLoader);
                        Class<?> secondClass = Class.forName(second.replace('/', '.'), false, classLoader);
                        if (firstClass.isAssignableFrom(secondClass)) return first;
                        if (secondClass.isAssignableFrom(firstClass)) return second;
                        if (firstClass.isInterface() || secondClass.isInterface()) return "java/lang/Object";
                        do {
                            firstClass = firstClass.getSuperclass();
                        } while (firstClass != null && !firstClass.isAssignableFrom(secondClass));
                        return firstClass == null ? "java/lang/Object" : firstClass.getName().replace('.', '/');
                    } catch (ClassNotFoundException unavailable) {
                        throw new IllegalStateException(
                                "cannot compute Minecraft Main verification frames for " + first + " and " + second,
                                unavailable);
                    }
                }
            };
            type.accept(writer);
            return writer.toByteArray();
        } catch (IllegalClassFormatException failure) {
            throw failure;
        } catch (Throwable failure) {
            IllegalClassFormatException wrapped = new IllegalClassFormatException(
                    "Minecraft Main shutdown-hook preflight could not be safely transformed");
            wrapped.initCause(failure);
            throw wrapped;
        }
    }

    private static MethodInsnNode findServerStartCall(MethodNode main) {
        for (AbstractInsnNode instruction = main.instructions.getFirst(); instruction != null;
                instruction = instruction.getNext()) {
            if (instruction instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC
                    && MINECRAFT_SERVER_CLASS.equals(call.owner)
                    && "startServer".equals(call.name)
                    && PinnedMinecraft1201Methods.START_SERVER_DESCRIPTOR.equals(call.desc)) {
                return call;
            }
        }
        throw new IllegalStateException("pinned Minecraft Main.startServer call is missing");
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
        throw new IllegalStateException("pinned Minecraft Main.addShutdownHook call is missing");
    }

    private static boolean isTrustedKnotLoader(ClassLoader loader) throws ClassNotFoundException {
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
        return knotClass.getClassLoader() == systemLoader && loader.getClass() == knotClass;
    }

    private static void registerVerifiedKnotLoader(ClassLoader loader) throws ReflectiveOperationException {
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        Class<?> bridge = Class.forName(SERVER_READINESS_BRIDGE_CLASS, true, systemLoader);
        bridge.getMethod("registerVerifiedKnotLoader", ClassLoader.class).invoke(null, loader);
    }

    private static String classDefinitionRequestStack() {
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        StringBuilder description = new StringBuilder();
        int included = 0;
        for (StackTraceElement frame : frames) {
            if (included >= 16) break;
            if (Thread.class.getName().equals(frame.getClassName())) continue;
            if (included++ > 0) description.append(" <- ");
            description.append(frame.getClassName()).append('.').append(frame.getMethodName());
        }
        return description.toString();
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
            int networkIoReceiverLocal = findMethodMaxLocals(classfileBuffer, "setupServer", "()Z");
            int serverBindAddressLocal = networkIoReceiverLocal + 1;
            int serverBindPortLocal = networkIoReceiverLocal + 2;
            AtomicInteger setupMatches = new AtomicInteger();
            AtomicInteger doneLogMatches = new AtomicInteger();
            AtomicInteger constructorMatches = new AtomicInteger();
            AtomicInteger constructorReturnMatches = new AtomicInteger();
            AtomicInteger successfulSetupReturnMatches = new AtomicInteger();
            AtomicInteger serverBindMatches = new AtomicInteger();
            AtomicInteger serverBindCompletionMatches = new AtomicInteger();
            AtomicInteger networkIoGetterMatches = new AtomicInteger();
            AtomicInteger worldLoadMatches = new AtomicInteger();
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
                                    invokeSystemBridgeObjectReporter(this.mv, "reportPropertiesLoaded");
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    if (!"setupServer".equals(name) || !"()Z".equals(descriptor)) {
                        return method;
                    }
                    if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                            || setupMatches.incrementAndGet() != 1) {
                        throw new IllegalStateException("MinecraftDedicatedServer.setupServer()Z is not unique");
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        private int doneLogPattern;

                        @Override
                        public void visitCode() {
                            super.visitCode();
                            invokeSystemBridgeObjectReporter(this.mv, "reportServerStartup");
                        }

                        @Override
                        public void visitFieldInsn(
                                int opcode, String owner, String fieldName, String fieldDescriptor) {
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
                            boolean serverNetworkIoGetter = opcode == Opcodes.INVOKEVIRTUAL
                                    && (MINECRAFT_SERVER_CLASS.equals(owner)
                                            || MINECRAFT_DEDICATED_SERVER_CLASS.equals(owner))
                                    && "getNetworkIo".equals(calledName)
                                    && SERVER_NETWORK_IO_GETTER_DESCRIPTOR.equals(calledDescriptor);
                            boolean beforeServerBind = opcode == Opcodes.INVOKEVIRTUAL
                                    && SERVER_NETWORK_IO_CLASS.equals(owner)
                                    && "bind".equals(calledName)
                                    && SERVER_NETWORK_BIND_DESCRIPTOR.equals(calledDescriptor);
                            boolean beforeWorldLoad = opcode == Opcodes.INVOKEVIRTUAL
                                    && MINECRAFT_DEDICATED_SERVER_CLASS.equals(owner)
                                    && "loadWorld".equals(calledName)
                                    && DEDICATED_LOAD_WORLD_DESCRIPTOR.equals(calledDescriptor);
                            if (beforeServerBind) {
                                serverBindMatches.incrementAndGet();
                                invokeSystemBridgeObjectReporter(this.mv, "reportServerStartup");
                                this.mv.visitVarInsn(Opcodes.ISTORE, serverBindPortLocal);
                                this.mv.visitVarInsn(Opcodes.ASTORE, serverBindAddressLocal);
                                this.mv.visitVarInsn(Opcodes.ASTORE, networkIoReceiverLocal);
                                invokeSystemBridgeServerBindGuard(
                                        this.mv,
                                        0,
                                        networkIoReceiverLocal,
                                        serverBindAddressLocal,
                                        serverBindPortLocal,
                                        "assertVerifiedServerNetworkBind");
                                this.mv.visitVarInsn(Opcodes.ALOAD, networkIoReceiverLocal);
                                this.mv.visitVarInsn(Opcodes.ALOAD, serverBindAddressLocal);
                                this.mv.visitVarInsn(Opcodes.ILOAD, serverBindPortLocal);
                            }
                            if (beforeWorldLoad) {
                                worldLoadMatches.incrementAndGet();
                                invokeSystemBridgeObjectReporter(this.mv, "reportServerStartup");
                            }
                            boolean authenticDoneLog = doneLogPattern == 3
                                    && opcode == Opcodes.INVOKEINTERFACE
                                    && SLF4J_LOGGER_CLASS.equals(owner)
                                    && "info".equals(calledName)
                                    && "(Ljava/lang/String;Ljava/lang/Object;)V".equals(calledDescriptor)
                                    && isInterface;
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                            if (beforeServerBind) {
                                serverBindCompletionMatches.incrementAndGet();
                                invokeSystemBridgeServerBindGuard(
                                        this.mv,
                                        0,
                                        networkIoReceiverLocal,
                                        serverBindAddressLocal,
                                        serverBindPortLocal,
                                        "assertServerNetworkBindCompleted");
                            }
                            if (serverNetworkIoGetter) {
                                networkIoGetterMatches.incrementAndGet();
                                this.mv.visitInsn(Opcodes.DUP);
                                this.mv.visitVarInsn(Opcodes.ASTORE, networkIoReceiverLocal);
                                invokeSystemBridgeObjectReporter(
                                        this.mv, "assertVerifiedServerNetworkIo", networkIoReceiverLocal);
                            }
                            if (authenticDoneLog) {
                                doneLogMatches.incrementAndGet();
                            }
                            doneLogPattern = 0;
                        }

                        @Override public void visitInsn(int opcode) {
                            if (opcode == Opcodes.IRETURN) {
                                if (doneLogMatches.get() == 1 && successfulSetupReturnMatches.get() == 0) {
                                    successfulSetupReturnMatches.incrementAndGet();
                                    invokeSystemBridgeNoArgReporter(
                                            this.mv, "reportServerDoneAndStopOnFailure");
                                } else {
                                    invokeSystemBridgeNoArgReporter(this.mv, "clearServerStartupState");
                                }
                            }
                            doneLogPattern = 0;
                            super.visitInsn(opcode);
                        }
                        @Override public void visitIntInsn(int opcode, int operand) {
                            doneLogPattern = 0;
                            super.visitIntInsn(opcode, operand);
                        }
                        @Override public void visitTypeInsn(int opcode, String type) {
                            doneLogPattern = 0;
                            super.visitTypeInsn(opcode, type);
                        }
                        @Override public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                            doneLogPattern = 0;
                            super.visitJumpInsn(opcode, label);
                        }
                        @Override public void visitIincInsn(int variable, int increment) {
                            doneLogPattern = 0;
                            super.visitIincInsn(variable, increment);
                        }
                        @Override public void visitInvokeDynamicInsn(
                                String name,
                                String descriptor,
                                org.objectweb.asm.Handle bootstrapMethodHandle,
                                Object... bootstrapMethodArguments) {
                            doneLogPattern = 0;
                            super.visitInvokeDynamicInsn(
                                    name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
                        }
                        @Override public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
                            doneLogPattern = 0;
                            super.visitMultiANewArrayInsn(descriptor, dimensions);
                        }
                    };
                }

                @Override
                public void visitEnd() {
                    if (constructorMatches.get() != 1
                            || constructorReturnMatches.get() != 1
                            || setupMatches.get() != 1
                            || serverBindMatches.get() != 1
                            || serverBindCompletionMatches.get() != 1
                            || networkIoGetterMatches.get() != 1
                            || worldLoadMatches.get() != 1
                            || doneLogMatches.get() != 1
                            || successfulSetupReturnMatches.get() != 1) {
                        throw new IllegalStateException(
                                "pinned MinecraftDedicatedServer constructor/setupServer/Done shape changed");
                    }
                    super.visitEnd();
                }
            }, 0);
            return writer.toByteArray();
        } catch (IllegalClassFormatException failure) {
            throw failure;
        } catch (Throwable failure) {
            IllegalClassFormatException wrapped = new IllegalClassFormatException(
                    "MinecraftDedicatedServer startup bytecode shape is ambiguous");
            wrapped.initCause(failure);
            throw wrapped;
        }
    }

    private static void invokeSystemBridgeObjectReporter(MethodVisitor method, String reporterName) {
        invokeSystemBridgeObjectReporter(method, reporterName, 0);
    }

    private static int findMethodMaxLocals(byte[] classfileBuffer, String methodName, String descriptor) {
        ClassNode type = new ClassNode(Opcodes.ASM9);
        new ClassReader(classfileBuffer).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        List<MethodNode> methods = type.methods.stream()
                .filter(method -> methodName.equals(method.name) && descriptor.equals(method.desc))
                .toList();
        if (methods.size() != 1 || methods.get(0).maxLocals < 1) {
            throw new IllegalArgumentException("MinecraftDedicatedServer.setupServer()Z locals are ambiguous");
        }
        return methods.get(0).maxLocals;
    }

    private static void invokeSystemBridgeObjectReporter(MethodVisitor method, String reporterName, int objectLocal) {
        method.visitLdcInsn(SERVER_READINESS_BRIDGE_CLASS);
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
        method.visitVarInsn(Opcodes.ALOAD, objectLocal);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        method.visitInsn(Opcodes.POP);
    }

    private static void invokeSystemBridgeNoArgReporter(MethodVisitor method, String reporterName) {
        method.visitLdcInsn(SERVER_READINESS_BRIDGE_CLASS);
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
        method.visitInsn(Opcodes.ICONST_0);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        method.visitInsn(Opcodes.POP);
    }

    private static void invokeSystemBridgeServerBindGuard(
            MethodVisitor method,
            int serverLocal,
            int networkIoLocal,
            int addressLocal,
            int portLocal,
            String bridgeMethodName) {
        method.visitLdcInsn(SERVER_READINESS_BRIDGE_CLASS);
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
        method.visitLdcInsn(bridgeMethodName);
        method.visitInsn(Opcodes.ICONST_4);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(Object.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(Object.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(java.net.InetAddress.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_3);
        method.visitFieldInsn(
                Opcodes.GETSTATIC, "java/lang/Integer", "TYPE", "Ljava/lang/Class;");
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ICONST_4);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitVarInsn(Opcodes.ALOAD, serverLocal);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitVarInsn(Opcodes.ALOAD, networkIoLocal);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitVarInsn(Opcodes.ALOAD, addressLocal);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_3);
        method.visitVarInsn(Opcodes.ILOAD, portLocal);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "java/lang/Integer",
                "valueOf",
                "(I)Ljava/lang/Integer;",
                false);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        method.visitInsn(Opcodes.POP);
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
            int sessionLocal = PinnedMinecraft1201Methods.maxLocals(
                    classfileBuffer, LEVEL_STORAGE_CLASS, CREATE_SESSION_METHOD, CREATE_SESSION_DESCRIPTOR);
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
                                super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                                super.visitInsn(Opcodes.DUP);
                                super.visitVarInsn(Opcodes.ASTORE, sessionLocal);
                                invokeSystemBridgeObjectReporter(
                                        this.mv, "reportVerifiedRedirectReady", sessionLocal);
                                return;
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
        abortSessionPath(method, "inherited world authority descriptor is no longer a directory");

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
        abortSessionPath(method, "resolved Minecraft world path does not match inherited authority inode");

        method.visitLabel(sameDirectory);
        method.visitFrame(Opcodes.F_SAME, 0, null, 0, null);
        method.visitFieldInsn(
                Opcodes.GETSTATIC,
                "java/lang/System",
                "err",
                "Ljava/io/PrintStream;");
        method.visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder");
        method.visitInsn(Opcodes.DUP);
        method.visitLdcInsn("RS_FABRIC_WORLD_AUTHORITY_SESSION_PATH_VALIDATED fd=");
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

    private static void abortSessionPath(MethodVisitor method, String message) {
        invokeSystemBridgeStringClassReporter(method, "abortWorldPathSession", message, 2);
        // The bridge halts unconditionally. Preserve a fail-closed fallback if it returns.
        throwIllegalState(method, message);
    }

    private static void invokeSystemBridgeStringClassReporter(
            MethodVisitor method, String reporterName, String message, int classLocal) {
        method.visitLdcInsn(SERVER_READINESS_BRIDGE_CLASS);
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
        method.visitInsn(Opcodes.ICONST_2);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Class");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(String.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitLdcInsn(org.objectweb.asm.Type.getType(Class.class));
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/Class",
                "getMethod",
                "(Ljava/lang/String;[Ljava/lang/Class;)Ljava/lang/reflect/Method;",
                false);
        method.visitInsn(Opcodes.ACONST_NULL);
        method.visitInsn(Opcodes.ICONST_2);
        method.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_0);
        method.visitLdcInsn(message);
        method.visitInsn(Opcodes.AASTORE);
        method.visitInsn(Opcodes.DUP);
        method.visitInsn(Opcodes.ICONST_1);
        method.visitVarInsn(Opcodes.ALOAD, classLocal);
        method.visitInsn(Opcodes.AASTORE);
        method.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL,
                "java/lang/reflect/Method",
                "invoke",
                "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
                false);
        method.visitInsn(Opcodes.POP);
    }

    static byte[] failClosed(String reason) {
        try {
            DIAGNOSTIC_STREAM.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_FAILED detail=" + reason);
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
