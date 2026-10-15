package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Inserts the origin capture at Fabric's frozen-classpath, pre-entrypoint boundary. */
final class FabricRuntimeOriginSnapshotTransformer implements ClassFileTransformer {
    private static final String KNOT_CLASS = "net/fabricmc/loader/impl/launch/knot/Knot";
    private static final String KNOT_DELEGATE_CLASS = "net/fabricmc/loader/impl/launch/knot/KnotClassDelegate";
    private static final String KNOT_TRY_LOAD_CLASS_DESCRIPTOR = "(Ljava/lang/String;Z)Ljava/lang/Class;";
    private static final String KNOT_CLASS_BYTE_ARRAY_DESCRIPTOR = "(Ljava/lang/String;Z)[B";
    private static final String KNOT_URL_LOADER_CLASS =
            "net/fabricmc/loader/impl/launch/knot/KnotClassLoader$DynamicURLClassLoader";
    private static final String MOD_CANDIDATE = "net/fabricmc/loader/impl/discovery/ModCandidateImpl";
    private static final String MOD_CANDIDATE_SET_DATA = "(Ljava/nio/ByteBuffer;)V";
    private static final String MOD_CANDIDATE_COPY_TO_DIR =
            "(Ljava/nio/file/Path;Z)Ljava/nio/file/Path;";
    private static final String MOD_CONTAINER_CONSTRUCTOR = "(L" + MOD_CANDIDATE + ";)V";
    private static final String FABRIC_LOADER_ADD_MOD_DESCRIPTOR = "(L" + MOD_CANDIDATE + ";)V";
    private static final String KNOT_INIT = "([Ljava/lang/String;)Ljava/lang/ClassLoader;";
    private static final String KNOT_MIXIN_BOOTSTRAP = "net/fabricmc/loader/impl/launch/FabricMixinBootstrap";
    private static final String KNOT_MIXIN_BOOTSTRAP_INIT_DESCRIPTOR =
            "(Lnet/fabricmc/api/EnvType;Lnet/fabricmc/loader/impl/FabricLoaderImpl;)V";
    private static final String GAME_PROVIDER = "net/fabricmc/loader/impl/game/GameProvider";
    private static final String GAME_PROVIDER_UNLOCK_DESCRIPTOR =
            "(Lnet/fabricmc/loader/impl/launch/FabricLauncher;)V";
    private static final String KNOT_ADD_TO_CLASS_PATH = "(Ljava/nio/file/Path;[Ljava/lang/String;)V";
    private static final String DYNAMIC_URL_ADD = "(Ljava/net/URL;)V";
    private static final String ADD_CODE_SOURCE = "addCodeSource";
    private static final String ADD_CODE_SOURCE_DESCRIPTOR = "(Ljava/nio/file/Path;)V";
    private static final String SET_ALLOWED_PREFIXES = "setAllowedPrefixes";
    private static final String SET_ALLOWED_PREFIXES_DESCRIPTOR = "(Ljava/nio/file/Path;[Ljava/lang/String;)V";
    private static final String SET_VALID_PARENT_CLASS_PATH = "setValidParentClassPath";
    private static final String SET_VALID_PARENT_CLASS_PATH_DESCRIPTOR = "(Ljava/util/Collection;)V";
    private static final String LOADER_CLASS = "net/fabricmc/loader/impl/FabricLoaderImpl";
    private static final String INVOKE_ENTRYPOINTS = "invokeEntrypoints";
    private static final String INVOKE_ENTRYPOINTS_DESCRIPTOR =
            "(Ljava/lang/String;Ljava/lang/Class;Ljava/util/function/Consumer;)V";
    private static final String CAPTURE_METHOD = "captureRuntimeClassOriginSnapshotFromKnotInit";
    private static final String CLASS_PATH_GATE_METHOD =
            "assertRuntimeClassPathMutationAllowedFromKnotClassDelegate";
    private static final String PARENT_CLASS_PATH_GATE_METHOD =
            "assertRuntimeParentClassPathMutationAllowedFromKnotClassDelegate";
    private static final AtomicBoolean CLASS_PATH_MUTATION_GATE_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean URL_CLASS_PATH_MUTATION_GATE_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean MOD_CANDIDATE_ASSOCIATION_HOOK_INSTALLED = new AtomicBoolean();
    private static final AtomicBoolean NESTED_CANDIDATE_SOURCE_HOOK_INSTALLED = new AtomicBoolean();
    private static final int MAXIMUM_PINNED_CLASS_BYTES = 16 * 1024 * 1024;
    // Bind hook installation to the exact Fabric Loader 0.19.5 bytecode pinned in gradle.properties.
    // Updating Loader requires reviewing its new bytecode and changing these hashes deliberately.
    private static final Map<String, byte[]> PINNED_FABRIC_CLASS_SHA256 = Map.of(
            KNOT_CLASS,
            HexFormat.of().parseHex("6e218771664bbddbebed69fc0eb933d69a4e72b6e734ed65d74bb69e5ab4b6a7"),
            KNOT_DELEGATE_CLASS,
            HexFormat.of().parseHex("da0f061a7c052a2183a9526f638dde014b1f119170045df746a54c09fbdcd02f"),
            KNOT_URL_LOADER_CLASS,
            HexFormat.of().parseHex("e5736efe5508f7ffc09d068a95e7b3cdb6d474dbbab9a7625a6b4ec83854f9e5"),
            LOADER_CLASS,
            HexFormat.of().parseHex("090950f79be7e7c9b5eb3e16e5e96bbc9405c2056e59d23c860974f0d8a5f941"),
            MOD_CANDIDATE,
            HexFormat.of().parseHex("91758f9ae5f094afca0288e0264aca692f56226e01e59e66242e96d4a55fa957"));

    static boolean classPathMutationGateInstalled() {
        return CLASS_PATH_MUTATION_GATE_INSTALLED.get()
                && URL_CLASS_PATH_MUTATION_GATE_INSTALLED.get()
                && MOD_CANDIDATE_ASSOCIATION_HOOK_INSTALLED.get();
    }

    static boolean runtimeOriginCaptureHooksInstalled() {
        return classPathMutationGateInstalled() && NESTED_CANDIDATE_SOURCE_HOOK_INSTALLED.get();
    }

    static boolean nestedCandidateSourceHookInstalled() {
        return NESTED_CANDIDATE_SOURCE_HOOK_INSTALLED.get();
    }

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (!KNOT_CLASS.equals(className) && !KNOT_DELEGATE_CLASS.equals(className)
                && !KNOT_URL_LOADER_CLASS.equals(className) && !LOADER_CLASS.equals(className)
                && !MOD_CANDIDATE.equals(className)) {
            return null;
        }
        try {
            if (loader != ClassLoader.getSystemClassLoader() || classBeingRedefined != null) {
                throw new IllegalStateException("Fabric Knot classpath code was not loaded by the expected system loader");
            }
            requirePinnedArtifactBytes(className, classfileBuffer);
            if (KNOT_CLASS.equals(className)) {
                return instrumentKnot(classfileBuffer);
            }
            if (KNOT_DELEGATE_CLASS.equals(className)) {
                byte[] transformed = instrumentClassPathDelegate(classfileBuffer);
                CLASS_PATH_MUTATION_GATE_INSTALLED.set(true);
                return transformed;
            }
            if (KNOT_URL_LOADER_CLASS.equals(className)) {
                byte[] transformed = instrumentUrlClassPathSink(classfileBuffer);
                URL_CLASS_PATH_MUTATION_GATE_INSTALLED.set(true);
                return transformed;
            }
            if (MOD_CANDIDATE.equals(className)) {
                byte[] transformed = instrumentNestedCandidateSourceBytes(classfileBuffer);
                NESTED_CANDIDATE_SOURCE_HOOK_INSTALLED.set(true);
                return transformed;
            }
            byte[] transformed = instrumentModContainerAssociation(classfileBuffer);
            MOD_CANDIDATE_ASSOCIATION_HOOK_INSTALLED.set(true);
            return transformed;
        } catch (Throwable failure) {
            System.err.println("RS_FABRIC_RUNTIME_CLASS_ORIGIN_HOOK_INSTALL_FAILED class=" + className);
            // Transformer exceptions are ignored by the JVM. Malformed replacement bytes make
            // this explicitly requested capture fail before Fabric can invoke any Mod entrypoint.
            return FAIL_CLOSED_BYTES;
        }
    }

    private static final byte[] FAIL_CLOSED_BYTES = {0};

    /** Authenticate exact transformer input without reopening a racy CodeSource pathname. */
    private static void requirePinnedArtifactBytes(String internalName, byte[] classfileBuffer) {
        byte[] expectedDigest = PINNED_FABRIC_CLASS_SHA256.get(internalName);
        if (classfileBuffer == null || classfileBuffer.length == 0
                || classfileBuffer.length > MAXIMUM_PINNED_CLASS_BYTES || expectedDigest == null
                || !MessageDigest.isEqual(expectedDigest, sha256(classfileBuffer))) {
            throw new SecurityException("pinned Fabric class input differs from the reviewed artifact bytecode");
        }
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
    }

    private static byte[] instrumentKnot(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!KNOT_CLASS.equals(reader.getClassName())) {
            throw new IllegalStateException("Fabric Knot transformer received unexpected class bytes");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        AtomicInteger initMethods = new AtomicInteger();
        AtomicInteger mixinBootstrapCalls = new AtomicInteger();
        AtomicInteger gameClassPathUnlockCalls = new AtomicInteger();
        AtomicInteger addToClassPathMethods = new AtomicInteger();
        int[] addToClassPathAccess = new int[1];
        String[] addToClassPathSignature = new String[1];
        String[][] addToClassPathExceptions = new String[1][];
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (name.equals("addToClassPath") && descriptor.equals(KNOT_ADD_TO_CLASS_PATH)) {
                    if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                            || addToClassPathMethods.incrementAndGet() != 1) {
                        throw new IllegalStateException("Fabric Knot.addToClassPath is not unique and concrete");
                    }
                    addToClassPathAccess[0] = access;
                    addToClassPathSignature[0] = signature;
                    addToClassPathExceptions[0] = exceptions;
                    return super.visitMethod(
                            (access & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED))
                                    | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC,
                            "$rsfabric$addToClassPath", descriptor, signature, exceptions);
                }
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("init") || !descriptor.equals(KNOT_INIT)) {
                    return method;
                }
                if ((access & Opcodes.ACC_STATIC) != 0 || initMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException("Fabric Knot.init is not unique and instance-bound");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    private org.objectweb.asm.Label unlockStart;
                    private org.objectweb.asm.Label unlockEnd;
                    private org.objectweb.asm.Label unlockFailure;
                    private boolean unlockFailureHandlerInjected;

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor, boolean isInterface) {
                        boolean mixinBootstrap = opcode == Opcodes.INVOKESTATIC
                                && KNOT_MIXIN_BOOTSTRAP.equals(owner)
                                && calledName.equals("init")
                                && KNOT_MIXIN_BOOTSTRAP_INIT_DESCRIPTOR.equals(calledDescriptor);
                        if (mixinBootstrap) {
                            if (mixinBootstrapCalls.incrementAndGet() != 1) {
                                throw new IllegalStateException("Fabric Knot has multiple Mixin bootstrap sites");
                            }
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                    CAPTURE_METHOD,
                                    "()V",
                                    false);
                        }
                        boolean gameClassPathUnlock = opcode == Opcodes.INVOKEINTERFACE
                                && GAME_PROVIDER.equals(owner)
                                && calledName.equals("unlockClassPath")
                                && GAME_PROVIDER_UNLOCK_DESCRIPTOR.equals(calledDescriptor);
                        if (gameClassPathUnlock) {
                            if (gameClassPathUnlockCalls.incrementAndGet() != 1) {
                                throw new IllegalStateException("Fabric Knot has multiple game classpath unlock sites");
                            }
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                    "beginTrustedGameClassPathExpansionFromKnot",
                                    "()V",
                                    false);
                            unlockStart = new org.objectweb.asm.Label();
                            unlockEnd = new org.objectweb.asm.Label();
                            unlockFailure = new org.objectweb.asm.Label();
                            super.visitLabel(unlockStart);
                            super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                            super.visitLabel(unlockEnd);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                    "endTrustedGameClassPathExpansionFromKnot",
                                    "()V",
                                    false);
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                    }

                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        if (mixinBootstrapCalls.get() != 1 || gameClassPathUnlockCalls.get() != 1) {
                            throw new IllegalStateException("pinned Fabric Knot bootstrap/classpath boundary changed");
                        }
                        super.visitTryCatchBlock(unlockStart, unlockEnd, unlockFailure, null);
                        super.visitLabel(unlockFailure);
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                "abortTrustedGameClassPathExpansionFromKnot",
                                "()V",
                                false);
                        super.visitInsn(Opcodes.ATHROW);
                        unlockFailureHandlerInjected = true;
                        super.visitMaxs(maxStack, maxLocals);
                    }

                    @Override
                    public void visitEnd() {
                        if (!unlockFailureHandlerInjected) {
                            throw new IllegalStateException("pinned Knot.init has no verifiable unlock cleanup handler");
                        }
                        super.visitEnd();
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (initMethods.get() != 1 || mixinBootstrapCalls.get() != 1 || gameClassPathUnlockCalls.get() != 1) {
                    throw new IllegalStateException("pinned Fabric Knot lifecycle shape changed");
                }
                if (addToClassPathMethods.get() != 1) {
                    throw new IllegalStateException("pinned Fabric Knot.addToClassPath method changed");
                }
                addSynchronizedKnotAddToClassPath(
                        writer, addToClassPathAccess[0], addToClassPathSignature[0], addToClassPathExceptions[0]);
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] instrumentClassPathDelegate(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!KNOT_DELEGATE_CLASS.equals(reader.getClassName())) {
            throw new IllegalStateException("Knot delegate transformer received unexpected class bytes");
        }
        int tryLoadLocals = originalMaxLocals(reader, "tryLoadClass", KNOT_TRY_LOAD_CLASS_DESCRIPTOR);
        int rawClassLocals = originalMaxLocals(
                reader, "getRawClassByteArray", KNOT_CLASS_BYTE_ARRAY_DESCRIPTOR);
        int postMixinLocals = originalMaxLocals(
                reader, "getPostMixinClassByteArray", KNOT_CLASS_BYTE_ARRAY_DESCRIPTOR);
        if (tryLoadLocals < 3 || rawClassLocals < 4 || postMixinLocals < 3) {
            throw new IllegalStateException("pinned Knot class-definition source method locals changed");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        AtomicInteger guardedMethods = new AtomicInteger();
        AtomicInteger tryLoadMethods = new AtomicInteger();
        AtomicInteger rawClassMethods = new AtomicInteger();
        AtomicInteger postMixinMethods = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                boolean guardedMutation = name.equals(ADD_CODE_SOURCE)
                                && descriptor.equals(ADD_CODE_SOURCE_DESCRIPTOR)
                        || name.equals(SET_ALLOWED_PREFIXES)
                                && descriptor.equals(SET_ALLOWED_PREFIXES_DESCRIPTOR)
                        || name.equals(SET_VALID_PARENT_CLASS_PATH)
                                && descriptor.equals(SET_VALID_PARENT_CLASS_PATH_DESCRIPTOR);
                if (!guardedMutation) {
                    if (name.equals("tryLoadClass") && descriptor.equals(KNOT_TRY_LOAD_CLASS_DESCRIPTOR)) {
                        requireUniqueConcreteMethod(access, tryLoadMethods, "Knot.tryLoadClass");
                        return instrumentKnotClassLoad(
                                super.visitMethod(access, name, descriptor, signature, exceptions), tryLoadLocals);
                    }
                    if (name.equals("getRawClassByteArray")
                            && descriptor.equals(KNOT_CLASS_BYTE_ARRAY_DESCRIPTOR)) {
                        requireUniqueConcreteMethod(access, rawClassMethods, "Knot raw class-byte lookup");
                        return instrumentKnotRawClassBytes(
                                super.visitMethod(access, name, descriptor, signature, exceptions), rawClassLocals);
                    }
                    if (name.equals("getPostMixinClassByteArray")
                            && descriptor.equals(KNOT_CLASS_BYTE_ARRAY_DESCRIPTOR)) {
                        requireUniqueConcreteMethod(access, postMixinMethods, "Knot post-Mixin class-byte lookup");
                        return instrumentKnotPostMixinBytes(
                                super.visitMethod(access, name, descriptor, signature, exceptions), postMixinLocals);
                    }
                    return super.visitMethod(access, name, descriptor, signature, exceptions);
                }
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || guardedMethods.incrementAndGet() > 3) {
                    throw new IllegalStateException("KnotClassDelegate classpath mutator is not instance-bound");
                }
                MethodVisitor method = super.visitMethod(
                        access | Opcodes.ACC_SYNCHRONIZED, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        String observer = "dev/rsfabric/frontend/observer/PostMixinObserverAgent";
                        if (name.equals(SET_VALID_PARENT_CLASS_PATH)) {
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC, observer, PARENT_CLASS_PATH_GATE_METHOD, "()V", false);
                            return;
                        }
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        if (name.equals(SET_ALLOWED_PREFIXES)) {
                            super.visitVarInsn(Opcodes.ALOAD, 2);
                            super.visitInsn(Opcodes.ICONST_1);
                        } else {
                            super.visitInsn(Opcodes.ACONST_NULL);
                            super.visitInsn(Opcodes.ICONST_2);
                        }
                        super.visitMethodInsn(
                                Opcodes.INVOKESTATIC,
                                observer,
                                CLASS_PATH_GATE_METHOD,
                                "(Ljava/nio/file/Path;[Ljava/lang/String;I)V",
                                false);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (guardedMethods.get() != 3 || tryLoadMethods.get() != 1
                        || rawClassMethods.get() != 1 || postMixinMethods.get() != 1) {
                    throw new IllegalStateException(
                            "pinned KnotClassDelegate classpath or definition-source methods changed");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static void requireUniqueConcreteMethod(int access, AtomicInteger methodCount, String methodName) {
        if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                || methodCount.incrementAndGet() != 1) {
            throw new IllegalStateException(methodName + " is not unique and concrete");
        }
    }

    private static int originalMaxLocals(ClassReader reader, String targetName, String targetDescriptor) {
        int[] maxLocals = {-1};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals(targetName) || !descriptor.equals(targetDescriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMaxs(int maxStack, int observedMaxLocals) {
                        maxLocals[0] = observedMaxLocals;
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        if (maxLocals[0] < 0) {
            throw new IllegalStateException("pinned Knot class-definition method is missing: " + targetName);
        }
        return maxLocals[0];
    }

    private static MethodVisitor instrumentKnotClassLoad(MethodVisitor method, int originalMaxLocals) {
        int tokenLocal = originalMaxLocals;
        int resultLocal = originalMaxLocals + 1;
        int throwableLocal = originalMaxLocals + 2;
        org.objectweb.asm.Label start = new org.objectweb.asm.Label();
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        org.objectweb.asm.Label handler = new org.objectweb.asm.Label();
        return new MethodVisitor(Opcodes.ASM9, method) {
            @Override
            public void visitCode() {
                super.visitCode();
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitFieldInsn(
                        Opcodes.GETFIELD, KNOT_DELEGATE_CLASS, "classLoader", "Ljava/lang/ClassLoader;");
                super.visitVarInsn(Opcodes.ALOAD, 1);
                super.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                        "beginRuntimeClassDefinitionSourceFromKnot",
                        "(Ljava/lang/Object;Ljava/lang/ClassLoader;Ljava/lang/String;)Ljava/lang/Object;",
                        false);
                super.visitVarInsn(Opcodes.ASTORE, tokenLocal);
                super.visitLabel(start);
            }

            @Override
            public void visitInsn(int opcode) {
                if (opcode == Opcodes.ARETURN) {
                    super.visitVarInsn(Opcodes.ASTORE, resultLocal);
                    super.visitVarInsn(Opcodes.ALOAD, tokenLocal);
                    super.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                            "finishRuntimeClassDefinitionSourceFromKnot",
                            "(Ljava/lang/Object;)V",
                            false);
                    super.visitVarInsn(Opcodes.ALOAD, resultLocal);
                }
                super.visitInsn(opcode);
            }

            @Override
            public void visitMaxs(int maxStack, int maxLocals) {
                super.visitLabel(end);
                super.visitTryCatchBlock(start, end, handler, null);
                super.visitLabel(handler);
                super.visitVarInsn(Opcodes.ASTORE, throwableLocal);
                super.visitVarInsn(Opcodes.ALOAD, tokenLocal);
                super.visitMethodInsn(
                        Opcodes.INVOKESTATIC,
                        "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                        "abortRuntimeClassDefinitionSourceFromKnot",
                        "(Ljava/lang/Object;)V",
                        false);
                super.visitVarInsn(Opcodes.ALOAD, throwableLocal);
                super.visitInsn(Opcodes.ATHROW);
                super.visitMaxs(maxStack, Math.max(maxLocals, throwableLocal + 1));
            }
        };
    }

    private static MethodVisitor instrumentKnotRawClassBytes(MethodVisitor method, int originalMaxLocals) {
        int resultLocal = originalMaxLocals;
        return new MethodVisitor(Opcodes.ASM9, method) {
            @Override
            public void visitInsn(int opcode) {
                if (opcode == Opcodes.ARETURN) {
                    super.visitVarInsn(Opcodes.ASTORE, resultLocal);
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    super.visitVarInsn(Opcodes.ALOAD, 1);
                    super.visitVarInsn(Opcodes.ALOAD, 3);
                    super.visitVarInsn(Opcodes.ALOAD, resultLocal);
                    super.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                            "captureRuntimeRawClassDefinitionSourceFromKnot",
                            "(Ljava/lang/Object;Ljava/lang/String;Ljava/net/URL;[B)V",
                            false);
                    super.visitVarInsn(Opcodes.ALOAD, resultLocal);
                }
                super.visitInsn(opcode);
            }
        };
    }

    private static MethodVisitor instrumentKnotPostMixinBytes(MethodVisitor method, int originalMaxLocals) {
        int resultLocal = originalMaxLocals;
        return new MethodVisitor(Opcodes.ASM9, method) {
            @Override
            public void visitInsn(int opcode) {
                if (opcode == Opcodes.ARETURN) {
                    super.visitVarInsn(Opcodes.ASTORE, resultLocal);
                    super.visitVarInsn(Opcodes.ALOAD, 0);
                    super.visitVarInsn(Opcodes.ALOAD, 1);
                    super.visitVarInsn(Opcodes.ALOAD, resultLocal);
                    super.visitMethodInsn(
                            Opcodes.INVOKESTATIC,
                            "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                            "captureRuntimePostMixinClassDefinitionSourceFromKnot",
                            "(Ljava/lang/Object;Ljava/lang/String;[B)V",
                            false);
                    super.visitVarInsn(Opcodes.ALOAD, resultLocal);
                }
                super.visitInsn(opcode);
            }
        };
    }

    private static byte[] instrumentUrlClassPathSink(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!KNOT_URL_LOADER_CLASS.equals(reader.getClassName())) {
            throw new IllegalStateException("Knot URL loader transformer received unexpected class bytes");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        AtomicInteger addUrlMethods = new AtomicInteger();
        int[] addUrlAccess = new int[1];
        String[] addUrlSignature = new String[1];
        String[][] addUrlExceptions = new String[1][];
        int[] originalMethodState = new int[1];
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("addURL") || !descriptor.equals(DYNAMIC_URL_ADD)) {
                    return super.visitMethod(access, name, descriptor, signature, exceptions);
                }
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || addUrlMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException("Knot DynamicURLClassLoader.addURL is not unique and concrete");
                }
                addUrlAccess[0] = access;
                addUrlSignature[0] = signature;
                addUrlExceptions[0] = exceptions;
                // Omit the original method from ClassWriter. Its bytecode is validated below,
                // then exactly one guarded replacement is emitted at the same class position.
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        int state = originalMethodState[0];
                        if (opcode == Opcodes.ALOAD && variable == 0 && state == 0) {
                            originalMethodState[0] = 1;
                        } else if (opcode == Opcodes.ALOAD && variable == 1 && state == 1) {
                            originalMethodState[0] = 2;
                        } else {
                            originalMethodState[0] = -1;
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESPECIAL && owner.equals("java/net/URLClassLoader")
                                && calledName.equals("addURL") && calledDescriptor.equals(DYNAMIC_URL_ADD)
                                && !isInterface && originalMethodState[0] == 2) {
                            originalMethodState[0] = 3;
                        } else {
                            originalMethodState[0] = -1;
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN && originalMethodState[0] == 3) {
                            originalMethodState[0] = 4;
                        } else {
                            originalMethodState[0] = -1;
                        }
                    }

                    @Override
                    public void visitIntInsn(int opcode, int operand) { originalMethodState[0] = -1; }
                    @Override
                    public void visitTypeInsn(int opcode, String type) { originalMethodState[0] = -1; }
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String field, String desc) {
                        originalMethodState[0] = -1;
                    }
                    @Override
                    public void visitInvokeDynamicInsn(
                            String calledName, String calledDescriptor, org.objectweb.asm.Handle bootstrapMethodHandle,
                            Object... bootstrapMethodArguments) { originalMethodState[0] = -1; }
                    @Override
                    public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) { originalMethodState[0] = -1; }
                    @Override
                    public void visitLdcInsn(Object value) { originalMethodState[0] = -1; }
                    @Override
                    public void visitIincInsn(int variable, int increment) { originalMethodState[0] = -1; }
                    @Override
                    public void visitTableSwitchInsn(
                            int min, int max, org.objectweb.asm.Label defaultLabel, org.objectweb.asm.Label... labels) {
                        originalMethodState[0] = -1;
                    }
                    @Override
                    public void visitLookupSwitchInsn(
                            org.objectweb.asm.Label defaultLabel, int[] keys, org.objectweb.asm.Label[] labels) {
                        originalMethodState[0] = -1;
                    }
                    @Override
                    public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
                        originalMethodState[0] = -1;
                    }

                    @Override
                    public void visitEnd() {
                        if (originalMethodState[0] != 4) {
                            throw new IllegalStateException(
                                    "pinned DynamicURLClassLoader.addURL body is not the expected direct superclass sink");
                        }
                        addSynchronizedDynamicUrlAdd(
                                writer, addUrlAccess[0], addUrlSignature[0], addUrlExceptions[0]);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (addUrlMethods.get() != 1 || originalMethodState[0] != 4) {
                    throw new IllegalStateException("pinned Knot DynamicURLClassLoader.addURL method changed");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static void addSynchronizedDynamicUrlAdd(
            ClassWriter writer, int access, String signature, String[] exceptions) {
        String owner = "dev/rsfabric/frontend/observer/PostMixinObserverAgent";
        MethodVisitor method = writer.visitMethod(access, "addURL", DYNAMIC_URL_ADD, signature, exceptions);
        org.objectweb.asm.Label start = new org.objectweb.asm.Label();
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        org.objectweb.asm.Label handler = new org.objectweb.asm.Label();
        method.visitCode();
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC, owner, "runtimeClassPathMutationLockFromDynamicUrlLoader",
                "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        method.visitInsn(Opcodes.DUP);
        method.visitVarInsn(Opcodes.ASTORE, 2);
        method.visitInsn(Opcodes.MONITORENTER);
        method.visitLabel(start);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC, owner, "assertRuntimeClassPathMutationAllowedFromDynamicUrlLoader",
                "(Ljava/net/URL;)V", false);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL, "java/net/URLClassLoader", "addURL", DYNAMIC_URL_ADD, false);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC, owner, "completeRuntimeClassPathAdditionFromDynamicUrlLoader",
                "(Ljava/net/URL;)V", false);
        method.visitLabel(end);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitInsn(Opcodes.MONITOREXIT);
        method.visitInsn(Opcodes.RETURN);
        method.visitLabel(handler);
        method.visitVarInsn(Opcodes.ASTORE, 3);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitInsn(Opcodes.MONITOREXIT);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitInsn(Opcodes.ATHROW);
        method.visitTryCatchBlock(start, end, handler, null);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    private static byte[] instrumentModContainerAssociation(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!LOADER_CLASS.equals(reader.getClassName())) {
            throw new IllegalStateException("FabricLoaderImpl transformer received unexpected class bytes");
        }
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        AtomicInteger addModMethods = new AtomicInteger();
        AtomicInteger containerConstructors = new AtomicInteger();
        AtomicInteger candidateAssociations = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!name.equals("addMod") || !descriptor.equals(FABRIC_LOADER_ADD_MOD_DESCRIPTOR)) {
                    return method;
                }
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || addModMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException("pinned FabricLoaderImpl.addMod method is not unique and concrete");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    private boolean awaitingConstructedContainer;

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor, boolean isInterface) {
                        super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                        if (opcode == Opcodes.INVOKESPECIAL
                                && owner.equals("net/fabricmc/loader/impl/ModContainerImpl")
                                && calledName.equals("<init>")
                                && calledDescriptor.equals(MOD_CONTAINER_CONSTRUCTOR)) {
                            if (awaitingConstructedContainer || containerConstructors.incrementAndGet() != 1) {
                                throw new IllegalStateException(
                                        "pinned FabricLoaderImpl.addMod ModContainer construction is ambiguous");
                            }
                            awaitingConstructedContainer = true;
                            // DUP preserves the successfully initialized result for its original ASTORE.
                            super.visitInsn(Opcodes.DUP);
                            super.visitVarInsn(Opcodes.ALOAD, 1);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                    "recordModContainerCandidate",
                                    "(Ljava/lang/Object;Ljava/lang/Object;)V",
                                    false);
                            candidateAssociations.incrementAndGet();
                            awaitingConstructedContainer = false;
                        }
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (addModMethods.get() != 1 || containerConstructors.get() != 1
                        || candidateAssociations.get() != 1) {
                    throw new IllegalStateException("pinned FabricLoaderImpl.addMod construction site changed");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] instrumentNestedCandidateSourceBytes(byte[] classfileBuffer) {
        ClassReader reader = new ClassReader(classfileBuffer);
        if (!MOD_CANDIDATE.equals(reader.getClassName())) {
            throw new IllegalStateException("ModCandidateImpl transformer received unexpected class bytes");
        }
        int[] copyToDirMethodsInScan = {0};
        int[] copyToDirOriginalMaxLocals = {-1};
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("copyToDir") || !descriptor.equals(MOD_CANDIDATE_COPY_TO_DIR)) {
                    return null;
                }
                copyToDirMethodsInScan[0]++;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        copyToDirOriginalMaxLocals[0] = maxLocals;
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        if (copyToDirMethodsInScan[0] != 1 || copyToDirOriginalMaxLocals[0] < 3) {
            throw new IllegalStateException("pinned ModCandidateImpl.copyToDir locals are unavailable");
        }
        int candidateLocal = copyToDirOriginalMaxLocals[0];
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        AtomicInteger setDataMethods = new AtomicInteger();
        AtomicInteger sourceByteReturns = new AtomicInteger();
        AtomicInteger copyToDirMethods = new AtomicInteger();
        AtomicInteger materializationReturns = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (name.equals("setData") && descriptor.equals(MOD_CANDIDATE_SET_DATA)) {
                    if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                            || setDataMethods.incrementAndGet() != 1) {
                        throw new IllegalStateException("pinned ModCandidateImpl.setData method is not unique and concrete");
                    }
                    return new MethodVisitor(Opcodes.ASM9, method) {
                        @Override
                        public void visitInsn(int opcode) {
                            if (opcode == Opcodes.RETURN) {
                                super.visitVarInsn(Opcodes.ALOAD, 0);
                                super.visitVarInsn(Opcodes.ALOAD, 1);
                                super.visitMethodInsn(
                                        Opcodes.INVOKESTATIC,
                                        "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                        "recordNestedCandidateSourceBytes",
                                        "(Ljava/lang/Object;Ljava/nio/ByteBuffer;)V",
                                        false);
                                sourceByteReturns.incrementAndGet();
                            }
                            super.visitInsn(opcode);
                        }
                    };
                }
                if (!name.equals("copyToDir") || !descriptor.equals(MOD_CANDIDATE_COPY_TO_DIR)) {
                    return method;
                }
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || copyToDirMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException("pinned ModCandidateImpl.copyToDir method is not unique and concrete");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        // Preserve the receiver in a fresh local. Existing catch paths merge
                        // local zero to TOP, so return hooks must not reload ALOAD 0.
                        super.visitVarInsn(Opcodes.ALOAD, 0);
                        super.visitVarInsn(Opcodes.ASTORE, candidateLocal);
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.ARETURN) {
                            // Preserve and verify every extracted input, including Loader cache hits.
                            super.visitInsn(Opcodes.DUP);
                            super.visitVarInsn(Opcodes.ALOAD, candidateLocal);
                            super.visitInsn(Opcodes.SWAP);
                            super.visitVarInsn(Opcodes.ILOAD, 2);
                            super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    "dev/rsfabric/frontend/observer/PostMixinObserverAgent",
                                    "verifyNestedCandidateMaterialization",
                                    "(Ljava/lang/Object;Ljava/nio/file/Path;Z)V",
                                    false);
                            materializationReturns.incrementAndGet();
                        }
                        super.visitInsn(opcode);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (setDataMethods.get() != 1 || sourceByteReturns.get() != 1
                        || copyToDirMethods.get() != 1 || materializationReturns.get() == 0) {
                    throw new IllegalStateException("pinned ModCandidateImpl source and extraction methods changed");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static void addSynchronizedKnotAddToClassPath(
            ClassWriter writer, int access, String signature, String[] exceptions) {
        String descriptor = KNOT_ADD_TO_CLASS_PATH;
        String owner = "dev/rsfabric/frontend/observer/PostMixinObserverAgent";
        MethodVisitor method = writer.visitMethod(
                access, "addToClassPath", descriptor, signature, exceptions);
        org.objectweb.asm.Label start = new org.objectweb.asm.Label();
        org.objectweb.asm.Label end = new org.objectweb.asm.Label();
        org.objectweb.asm.Label handler = new org.objectweb.asm.Label();
        method.visitCode();
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC, owner, "runtimeClassPathMutationLockFromKnot",
                "(Ljava/lang/Object;)Ljava/lang/Object;", false);
        method.visitInsn(Opcodes.DUP);
        method.visitVarInsn(Opcodes.ASTORE, 3);
        method.visitInsn(Opcodes.MONITORENTER);
        method.visitLabel(start);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                owner,
                "assertRuntimeClassPathMutationAllowedFromKnot",
                "(Ljava/nio/file/Path;[Ljava/lang/String;)V",
                false);
        method.visitVarInsn(Opcodes.ALOAD, 0);
        method.visitVarInsn(Opcodes.ALOAD, 1);
        method.visitVarInsn(Opcodes.ALOAD, 2);
        method.visitMethodInsn(
                Opcodes.INVOKESPECIAL, KNOT_CLASS, "$rsfabric$addToClassPath", descriptor, false);
        method.visitLabel(end);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitInsn(Opcodes.MONITOREXIT);
        method.visitInsn(Opcodes.RETURN);
        method.visitLabel(handler);
        method.visitVarInsn(Opcodes.ASTORE, 4);
        method.visitVarInsn(Opcodes.ALOAD, 3);
        method.visitInsn(Opcodes.MONITOREXIT);
        method.visitVarInsn(Opcodes.ALOAD, 4);
        method.visitInsn(Opcodes.ATHROW);
        method.visitTryCatchBlock(start, end, handler, null);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }
}
