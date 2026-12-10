package dev.rsfabric.frontend.observer;

import dev.rsfabric.bridge.ServerPropertiesEvidence;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Pins Minecraft's effective-properties provider path and pre-world receipt gate. */
final class ServerPropertiesEvidenceTransformer implements ClassFileTransformer {
    private static final byte[] REJECTED_CLASSFILE = {0, 0, 0, 0};
    private static final String PREFIX = "net/minecraft/server/dedicated/";
    private static final String MAIN = "net/minecraft/server/Main";
    private static final String LOADER = PREFIX + "ServerPropertiesLoader";
    private static final String ABSTRACT_HANDLER = PREFIX + "AbstractPropertiesHandler";
    private static final String HANDLER = PREFIX + "ServerPropertiesHandler";
    // The ordinary Fabric Installer runtime remaps the pinned official server bundle to intermediary.
    private static final String INTERMEDIARY_LOADER = "net/minecraft/class_3807";
    private static final String INTERMEDIARY_HANDLER = "net/minecraft/class_3806";
    private static final String INTERMEDIARY_ABSTRACT_HANDLER = "net/minecraft/class_3808";
    private static final String INTERMEDIARY_PROPERTIES_HANDLER_INTERNAL = "net/minecraft/class_3806";
    private static final String INTERMEDIARY_LEVEL_STORAGE = "net/minecraft/class_32";
    private static final String MAIN_DESCRIPTOR = "([Ljava/lang/String;)V";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String INTERMEDIARY_CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/class_32$class_5143;";
    private static final String EXPECTED_INTERMEDIARY_LOADER_SHA256 =
            "db5a5529b344954b103e227f69fa5c1d0fa003067aa2d85bd2185aef274b6276";
    private static final String EXPECTED_INTERMEDIARY_HANDLER_SHA256 =
            "9416f800ded74a0801dc76fabd6a68a4dda3697b00820cda2a188e8cd160246a";
    private static final String EXPECTED_INTERMEDIARY_ABSTRACT_HANDLER_SHA256 =
            "d6a5cc974a143cd0ba47713721f4ac9047dd84f42a461a5187c86b9124bdbffb";
    private static final Map<String, String> EXPECTED_INTERMEDIARY_PROPERTIES_METHOD_SETS = Map.of(
            INTERMEDIARY_LOADER, "4aa75686a5e52f4f67772b01086de9271a00ebb4a7d4430f24fccd79c39792c5",
            INTERMEDIARY_HANDLER, "b5ff08777623de34922b82570e49611cad6564db8b84006304634beb57de2f8b",
            INTERMEDIARY_ABSTRACT_HANDLER, "38a32faa1ceca909d7b7e88ad8eb3c7ba4678342b6a13baa291f87ec5f021831");
    private static final String EXPECTED_SYSTEM_LOADER_METHOD_SET =
            "b0731349ff28597148f615677063bfb464034148eaed3943458cf0656915f29a";
    private static final String EXPECTED_KNOT_LOADER_METHOD_SET =
            "e8b4b323525eb9878912f9875192862842886e4713fd83654fa9fdf014f97889";
    private static final String EXPECTED_SYSTEM_ABSTRACT_HANDLER_METHOD_SET =
            "abfede06755323b4e68e980043bed59f43c87ebe4cbabe5f145f472ce6178f9a";
    private static final String EXPECTED_KNOT_ABSTRACT_HANDLER_METHOD_SET =
            "878ceb4ed90fca6b43f8c11b544207c483176d3037c58a0566ccaa70ff0ac323";
    private static final String EXPECTED_SYSTEM_HANDLER_METHOD_SET =
            "3872abc814179a768531cb26c72c0555ba9e127197ee97210a9ec19b7dc5d59f";
    private static final String EXPECTED_KNOT_HANDLER_METHOD_SET =
            "8a8e86c1a4a33dd6290f5bd3eae296e1b6fc60e2962fd69037e52345b8990e50";
    private static final String EXPECTED_SYSTEM_MAIN_METHOD_SET =
            "e4ce19551ea75c4b331010791bfb3dc9a460ffb1fd83739b90096fd78e424742";
    private static final String EXPECTED_SYSTEM_MAIN_BODY =
            "a357c3f28d0369839a6d055a958d44dabe0de07e5ef95fd7571b3f522702ff12";
    private static final String EXPECTED_KNOT_MAIN_METHOD_SET_AA =
            "aa228847249c3c446e607e701e12191fcf8689f68f32253d25ce2b3a2a857179";
    private static final String EXPECTED_KNOT_MAIN_METHOD_SET_33 =
            "339e339ec44e3d8f8819eca7e4358cdc0d2fee75f2a13d045a2877720bd355cb";
    private static final String EXPECTED_KNOT_MAIN_METHOD_SET_1678 =
            "1678e9a8a29fdd43fb9384bd4466e9aa444ac2f9b30925ddbb979542e3eadcdb";
    private static final String EXPECTED_KNOT_MAIN_METHOD_SET_FABRIC_API_09212 =
            "b0e1daa2d83b1c8528048a65107b90c5cdb36a83013c832aff6e1f4468f00bfd";
    private static final String EXPECTED_KNOT_MAIN_BODY_AA =
            "cb160a25989b794650e0f007ccb3f2b20d08e3b86927722287d6f0f34cbf6106";
    private static final String EXPECTED_KNOT_MAIN_BODY_33 =
            "ad30b66aef7cc2c988ac91f8158a3042ea8652aa6341ed5625ff9529f18ee43d";
    private static final String EXPECTED_KNOT_MAIN_BODY_8713 =
            "87133c4905e7f9e2c205982fc1b15ba6f7f90a124f364fd3edc39c1faf50517a";
    private static final String EXPECTED_KNOT_MAIN_BODY_FABRIC_API_09212 =
            "5a765f858f9188909cd646e432aabb88f690900fd45dc88d0b14c19cc2657b9a";
    private static final String EXPECTED_KNOT_MAIN_SOURCE_SHA256 =
            "e2ac2f63b6e3ef59a741c095e00fce97aedbea1a40e1b8703c5b98630358fdf4";
    // Loom 1.18.3's pinned Minecraft 1.20.1 Yarn build 10 merged jar exposes this named Knot resource.
    private static final String EXPECTED_KNOT_NAMED_MAIN_SOURCE_SHA256 =
            "52c081d3c7b681aa737c5388bf8979fc90e94d115c9bbe4f9dc9354c00d64813";
    private static final String BRIDGE = "dev/rsfabric/bridge/ServerPropertiesEvidence";

    enum MainSymbolMapping {
        NAMED(LOADER, "store", HANDLER, "levelName", "net/minecraft/world/level/storage/LevelStorage",
                "createSession", CREATE_SESSION_DESCRIPTOR),
        INTERMEDIARY(INTERMEDIARY_LOADER, "method_16719", INTERMEDIARY_HANDLER, "field_16820",
                INTERMEDIARY_LEVEL_STORAGE, "method_52236", INTERMEDIARY_CREATE_SESSION_DESCRIPTOR);

        private final String loaderOwner;
        private final String loaderStoreMethod;
        private final String handlerOwner;
        private final String levelNameField;
        private final String levelStorageOwner;
        private final String createSessionMethod;
        private final String createSessionDescriptor;

        MainSymbolMapping(String loaderOwner, String loaderStoreMethod, String handlerOwner,
                String levelNameField, String levelStorageOwner, String createSessionMethod,
                String createSessionDescriptor) {
            this.loaderOwner = loaderOwner;
            this.loaderStoreMethod = loaderStoreMethod;
            this.handlerOwner = handlerOwner;
            this.levelNameField = levelNameField;
            this.levelStorageOwner = levelStorageOwner;
            this.createSessionMethod = createSessionMethod;
            this.createSessionDescriptor = createSessionDescriptor;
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
        if (!MAIN.equals(className)
                && !LOADER.equals(className)
                && !ABSTRACT_HANDLER.equals(className)
                && !HANDLER.equals(className)
                && !isIntermediaryPropertiesClass(className)) {
            return null;
        }
        try {
            if (classBeingRedefined != null || loader == null) {
                throw new IllegalClassFormatException(
                        "pinned server-properties classes must be defined once by a non-bootstrap loader");
            }
            boolean systemLoader = loader == ClassLoader.getSystemClassLoader();
            boolean knotLoader = WorldAuthoritySessionTransformer.isTrustedKnotLoader(loader);
            if (MAIN.equals(className)) {
                if (!systemLoader && !knotLoader) {
                    throw new IllegalClassFormatException("Minecraft Main used an untrusted class loader");
                }
                MainSymbolMapping symbolMapping = pinMinecraftMain(classfileBuffer, loader);
                ServerPropertiesEvidence.registerServerPropertiesEvidenceMainLoader(loader);
                return transformMinecraftMain(classfileBuffer, symbolMapping);
            }
            if (isIntermediaryPropertiesClass(className)) {
                if (systemLoader || !knotLoader) {
                    throw new IllegalClassFormatException(
                            "intermediary server-properties classes must be defined by the exact Fabric Knot loader");
                }
                verifyIntermediaryPropertiesClass(className, classfileBuffer);
                ServerPropertiesEvidence.registerServerPropertiesEvidencePropertiesLoader(loader);
                if (INTERMEDIARY_LOADER.equals(className)) {
                    return transformLoaderStore(classfileBuffer, "method_16719");
                }
                if (INTERMEDIARY_ABSTRACT_HANDLER.equals(className)) {
                    return transformPropertiesInput(classfileBuffer, "method_16727");
                }
                return null;
            }
            if (!systemLoader && !knotLoader) {
                throw new IllegalClassFormatException(
                        "server-properties evidence class used neither the system nor exact system Knot loader"
                                + " (loader=" + loader.getClass().getName()
                                + ", systemLoader=" + systemLoader + ")");
            }
            ServerPropertiesEvidence.registerServerPropertiesEvidencePropertiesLoader(loader);
            if (LOADER.equals(className)) {
                verifyMethodSet(className, classfileBuffer, systemLoader
                        ? EXPECTED_SYSTEM_LOADER_METHOD_SET
                        : EXPECTED_KNOT_LOADER_METHOD_SET, loader);
                return transformLoaderStore(classfileBuffer);
            }
            if (ABSTRACT_HANDLER.equals(className)) {
                verifyMethodSet(className, classfileBuffer, systemLoader
                        ? EXPECTED_SYSTEM_ABSTRACT_HANDLER_METHOD_SET
                        : EXPECTED_KNOT_ABSTRACT_HANDLER_METHOD_SET, loader);
                return transformPropertiesInput(classfileBuffer);
            }
            if (HANDLER.equals(className)) {
                verifyMethodSet(className, classfileBuffer, systemLoader
                        ? EXPECTED_SYSTEM_HANDLER_METHOD_SET
                        : EXPECTED_KNOT_HANDLER_METHOD_SET, loader);
                return null;
            }
            throw new IllegalClassFormatException("unexpected server-properties evidence transform target");
        } catch (Throwable failure) {
            // Kept as evidence: the failure reason is the only record that the pin rejected this class.
            System.err.printf(
                    "server-properties evidence transform failed class=%s reason=%s%n",
                    className, boundedFailure(failure));
            return REJECTED_CLASSFILE;
        }
    }

    private static MainSymbolMapping pinMinecraftMain(byte[] bytes, ClassLoader loader)
            throws IllegalClassFormatException {
        if (loader == ClassLoader.getSystemClassLoader()) {
            String methodSet = fingerprintMethodSet(MAIN, bytes);
            String mainBody = fingerprintMinecraftMainBody(bytes);
            if (!EXPECTED_SYSTEM_MAIN_METHOD_SET.equals(methodSet)
                    || !EXPECTED_SYSTEM_MAIN_BODY.equals(mainBody)) {
                throw new IllegalClassFormatException(
                        "system Minecraft Main differs from the pinned properties-before-world entrypoint"
                                + " (methodSet=" + methodSet + ", mainBody=" + mainBody + ")");
            }
            verifyMinecraftMainMilestones(bytes, MainSymbolMapping.NAMED);
            return MainSymbolMapping.NAMED;
        }
        return pinKnotMinecraftMain(bytes, knotMainSourceSha256(loader));
    }

    static MainSymbolMapping pinKnotMinecraftMain(byte[] bytes, String sourceSha256)
            throws IllegalClassFormatException {
        if (!EXPECTED_KNOT_MAIN_SOURCE_SHA256.equals(sourceSha256)
                && !EXPECTED_KNOT_NAMED_MAIN_SOURCE_SHA256.equals(sourceSha256)) {
            throw new IllegalClassFormatException(
                    "Knot Minecraft Main source differs from the pinned Minecraft 1.20.1 class"
                            + " (sha256=" + sourceSha256 + ")");
        }
        String methodSet = fingerprintMethodSet(MAIN, bytes);
        String mainBody = fingerprintMinecraftMainBody(bytes);
        if ((EXPECTED_KNOT_MAIN_METHOD_SET_AA.equals(methodSet)
                        && EXPECTED_KNOT_MAIN_BODY_AA.equals(mainBody))
                || (EXPECTED_KNOT_MAIN_METHOD_SET_33.equals(methodSet)
                        && EXPECTED_KNOT_MAIN_BODY_33.equals(mainBody))) {
            verifyMinecraftMainMilestones(bytes, MainSymbolMapping.NAMED);
            return MainSymbolMapping.NAMED;
        }
        if (EXPECTED_KNOT_MAIN_METHOD_SET_1678.equals(methodSet)
                && EXPECTED_KNOT_MAIN_BODY_8713.equals(mainBody)) {
            verifyMinecraftMainMilestones(bytes, MainSymbolMapping.INTERMEDIARY);
            return MainSymbolMapping.INTERMEDIARY;
        }
        if (EXPECTED_KNOT_MAIN_METHOD_SET_FABRIC_API_09212.equals(methodSet)
                && EXPECTED_KNOT_MAIN_BODY_FABRIC_API_09212.equals(mainBody)) {
            MainSymbolMapping postMixinMapping = verifyKnotPostMixinMain(bytes);
            if (postMixinMapping != null) return postMixinMapping;
        }
        throw new IllegalClassFormatException(
                "post-Mixin Minecraft Main no longer preserves the pinned properties-before-world call order"
                        + " (methodSet=" + methodSet + ", mainBody=" + mainBody + ")");
    }

    private static String knotMainSourceSha256(ClassLoader loader) throws IllegalClassFormatException {
        try (InputStream source = loader.getResourceAsStream(MAIN + ".class")) {
            if (source == null) {
                throw new IOException("Knot did not expose the untransformed Main class resource");
            }
            byte[] bytes = source.readNBytes(8 * 1024 * 1024 + 1);
            if (bytes.length > 8 * 1024 * 1024 || source.read() != -1) {
                throw new IOException("Knot Main source class exceeds the pinned profile limit");
            }
            if (!MAIN.equals(new ClassReader(bytes).getClassName())) {
                throw new IOException("Knot Main source resource has an unexpected class name");
            }
            return sha256Hex(bytes);
        } catch (IOException | RuntimeException | LinkageError failure) {
            IllegalClassFormatException error = new IllegalClassFormatException(
                    "pinned Knot Minecraft Main source could not be verified");
            error.initCause(failure);
            throw error;
        }
    }

    static MainSymbolMapping verifyKnotPostMixinMain(byte[] bytes) {
        MainSymbolMapping matching = null;
        for (MainSymbolMapping candidate : MainSymbolMapping.values()) {
            try {
                verifyMinecraftMainMilestones(bytes, candidate);
                if (matching != null) {
                    return null;
                }
                matching = candidate;
            } catch (IllegalClassFormatException invalidMapping) {
                // A Knot post-Mixin Main is accepted only for one unique pinned symbol map.
            }
        }
        return matching;
    }

    private static boolean isIntermediaryPropertiesClass(String className) {
        return INTERMEDIARY_LOADER.equals(className)
                || INTERMEDIARY_HANDLER.equals(className)
                || INTERMEDIARY_ABSTRACT_HANDLER.equals(className);
    }

    private static String expectedIntermediaryPropertiesSha256(String className) {
        return switch (className) {
            case INTERMEDIARY_LOADER -> EXPECTED_INTERMEDIARY_LOADER_SHA256;
            case INTERMEDIARY_HANDLER -> EXPECTED_INTERMEDIARY_HANDLER_SHA256;
            case INTERMEDIARY_ABSTRACT_HANDLER -> EXPECTED_INTERMEDIARY_ABSTRACT_HANDLER_SHA256;
            default -> throw new IllegalArgumentException("not a pinned intermediary properties class");
        };
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(value & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JVM does not provide SHA-256", impossible);
        }
    }

    private static void verifyIntermediaryPropertiesClass(String className, byte[] bytes)
            throws IllegalClassFormatException {
        String actual = sha256Hex(bytes);
        if (expectedIntermediaryPropertiesSha256(className).equals(actual)) return;
        String methodSet = fingerprintMethodSet(className, bytes);
        if (!EXPECTED_INTERMEDIARY_PROPERTIES_METHOD_SETS.get(className).equals(methodSet)) {
            throw new IllegalClassFormatException(
                    "intermediary server-properties class differs from the pinned Minecraft 1.20.1 profile"
                            + " (class=" + className + ", sha256=" + actual + ", methodSet=" + methodSet + ")");
        }
    }

    static void verifyMinecraftMainMilestones(byte[] bytes, MainSymbolMapping mapping)
            throws IllegalClassFormatException {
        List<String> milestones = new ArrayList<>();
        List<String> observedCalls = new ArrayList<>();
        AtomicInteger mainMatches = new AtomicInteger();
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    if (!"main".equals(name) || !MAIN_DESCRIPTOR.equals(descriptor)) return null;
                    mainMatches.incrementAndGet();
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(
                                int opcode, String owner, String calledName, String calledDescriptor,
                                boolean isInterface) {
                            if (mapping.loaderStoreMethod.equals(calledName)
                                    || mapping.createSessionMethod.equals(calledName)) {
                                observedCalls.add("call=" + owner + "." + calledName + calledDescriptor);
                            }
                            if (mapping.loaderOwner.equals(owner)
                                    && mapping.loaderStoreMethod.equals(calledName)
                                    && "()V".equals(calledDescriptor)) {
                                if (opcode != Opcodes.INVOKEVIRTUAL || isInterface) {
                                    throw new IllegalStateException("Main no longer uses the pinned loader store call");
                                }
                                milestones.add("store");
                            }
                            if (mapping.levelStorageOwner.equals(owner)
                                    && mapping.createSessionMethod.equals(calledName)
                                    && mapping.createSessionDescriptor.equals(calledDescriptor)) {
                                if (opcode != Opcodes.INVOKEVIRTUAL || isInterface) {
                                    throw new IllegalStateException("Main no longer uses the pinned session call");
                                }
                                milestones.add("session");
                            }
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                            if (mapping.levelNameField.equals(name)) {
                                observedCalls.add("field=" + owner + "." + name + ":" + descriptor);
                            }
                            if (opcode == Opcodes.GETFIELD
                                    && mapping.handlerOwner.equals(owner)
                                    && mapping.levelNameField.equals(name)
                                    && "Ljava/lang/String;".equals(descriptor)) {
                                milestones.add("levelName");
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "Minecraft Main properties-before-world call order could not be inspected");
            malformed.initCause(error);
            throw malformed;
        }
        if (mainMatches.get() != 1 || !List.of("store", "levelName", "session").equals(milestones)) {
            throw new IllegalClassFormatException(
                    "Minecraft Main must store properties, gate before levelName, then create one session"
                            + " (methods=" + mainMatches + ", milestones=" + milestones
                            + ", observed=" + observedCalls + ")");
        }
    }

    static byte[] transformMinecraftMain(byte[] bytes) throws IllegalClassFormatException {
        return transformMinecraftMain(bytes, MainSymbolMapping.NAMED);
    }

    static byte[] transformMinecraftMain(byte[] bytes, MainSymbolMapping mapping)
            throws IllegalClassFormatException {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        AtomicInteger methodCount = new AtomicInteger();
        AtomicInteger gateCount = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"main".equals(name) || !MAIN_DESCRIPTOR.equals(descriptor)) return method;
                if (methodCount.incrementAndGet() != 1 || (access & Opcodes.ACC_STATIC) == 0) {
                    throw new IllegalStateException("Minecraft Main.main is not unique and static");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        if (opcode == Opcodes.GETFIELD
                                && mapping.handlerOwner.equals(owner)
                                && mapping.levelNameField.equals(name)
                                && "Ljava/lang/String;".equals(descriptor)) {
                            gateCount.incrementAndGet();
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                    "requireServerPropertiesEvidenceBeforeWorldUse", "()V", false);
                        }
                        super.visitFieldInsn(opcode, owner, name, descriptor);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (methodCount.get() != 1 || gateCount.get() != 1) {
                    throw new IllegalStateException("Minecraft Main pre-world evidence gate is missing or ambiguous");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    static byte[] transformLoaderStore(byte[] bytes) throws IllegalClassFormatException {
        return transformLoaderStore(bytes, "store");
    }

    static byte[] transformLoaderStore(byte[] bytes, String storeMethodName)
            throws IllegalClassFormatException {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        AtomicInteger storeMethods = new AtomicInteger();
        AtomicInteger normalReturns = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!storeMethodName.equals(name) || !"()V".equals(descriptor)) return method;
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || storeMethods.incrementAndGet() != 1) {
                    throw new IllegalStateException(
                            "ServerPropertiesLoader store method is not unique and concrete");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            normalReturns.incrementAndGet();
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                    "reportServerPropertiesEvidenceV2", "(Ljava/lang/Object;)V", false);
                        }
                        super.visitInsn(opcode);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (storeMethods.get() != 1 || normalReturns.get() != 1) {
                    throw new IllegalStateException("ServerPropertiesLoader store normal return is not unique");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    static byte[] transformPropertiesInput(byte[] bytes) throws IllegalClassFormatException {
        return transformPropertiesInput(bytes, "loadProperties");
    }

    static byte[] transformPropertiesInput(byte[] bytes, String loadPropertiesMethodName)
            throws IllegalClassFormatException {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        AtomicInteger methodCount = new AtomicInteger();
        AtomicInteger inputStreamCalls = new AtomicInteger();
        AtomicInteger bufferedReaderCalls = new AtomicInteger();
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!loadPropertiesMethodName.equals(name)
                        || !"(Ljava/nio/file/Path;)Ljava/util/Properties;".equals(descriptor)) return method;
                if ((access & Opcodes.ACC_STATIC) == 0
                        || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                        || methodCount.incrementAndGet() != 1) {
                    throw new IllegalStateException("loadProperties(Path) is not unique and static");
                }
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String calledName, String calledDescriptor,
                            boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC && "java/nio/file/Files".equals(owner)
                                && "newInputStream".equals(calledName)
                                && "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;"
                                        .equals(calledDescriptor)) {
                            inputStreamCalls.incrementAndGet();
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                    "openServerPropertiesEvidenceInputStream", calledDescriptor, false);
                            return;
                        }
                        if (opcode == Opcodes.INVOKESTATIC && "java/nio/file/Files".equals(owner)
                                && "newBufferedReader".equals(calledName)
                                && "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;"
                                        .equals(calledDescriptor)) {
                            bufferedReaderCalls.incrementAndGet();
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                    "openServerPropertiesEvidenceReader", calledDescriptor, false);
                            return;
                        }
                        super.visitMethodInsn(opcode, owner, calledName, calledDescriptor, isInterface);
                    }
                };
            }

            @Override
            public void visitEnd() {
                if (methodCount.get() != 1 || inputStreamCalls.get() != 1 || bufferedReaderCalls.get() != 1) {
                    throw new IllegalStateException(
                            "pinned loadProperties(Path) source reads are missing or ambiguous"
                                    + " (methods=" + methodCount + ", streams=" + inputStreamCalls
                                    + ", readers=" + bufferedReaderCalls + ")");
                }
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    static void verifyMethodSet(String className, byte[] bytes, String expected)
            throws IllegalClassFormatException {
        verifyMethodSet(className, bytes, expected, null);
    }

    private static void verifyMethodSet(String className, byte[] bytes, String expected, ClassLoader loader)
            throws IllegalClassFormatException {
        String actual = fingerprintMethodSet(className, bytes);
        if (!expected.equals(actual)) {
            throw new IllegalClassFormatException(
                    "post-Mixin " + className + " differs from the pinned properties evidence contract"
                            + " (loader=" + (loader == null ? "unspecified" : loader.getClass().getName())
                            + ", systemLoader=" + (loader == ClassLoader.getSystemClassLoader())
                            + ", fingerprint=" + actual + ")");
        }
    }

    static String fingerprintMethodSet(String className, byte[] bytes)
            throws IllegalClassFormatException {
        TreeSet<String> members = new TreeSet<>();
        TreeSet<String> methods = new TreeSet<>();
        StringBuilder classShape = new StringBuilder();
        String[] actualClass = {null};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String signature,
                        String superName, String[] interfaces) {
                    actualClass[0] = name;
                    appendTrace(classShape, "class", name, Integer.toString(version), signature,
                            Integer.toString(access), superName, String.join(",", interfaces));
                }

                @Override
                public org.objectweb.asm.FieldVisitor visitField(
                        int access, String name, String descriptor, String signature, Object value) {
                    members.add("field\t" + name + "\t" + descriptor + "\t" + signature + "\t"
                            + access + "\t" + String.valueOf(value));
                    return null;
                }

                @Override
                public MethodVisitor visitMethod(
                        int access, String name, String descriptor, String signature, String[] exceptions) {
                    String normalizedName = normalizeMixinMethodName(className, name);
                    if (isAccessor(className, normalizedName, descriptor)) return null;
                    String method = normalizedName + "\t" + descriptor;
                    methods.add(method);
                    members.add("method\t" + normalizedName + "\t" + descriptor + "\t" + signature
                            + "\t" + access + "\t" + (exceptions == null ? "" : String.join(",", exceptions)));
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException(
                    "server-properties class member shape could not be inspected safely");
            malformed.initCause(error);
            throw malformed;
        }
        if (!className.equals(actualClass[0]) || classShape.isEmpty()) {
            throw new IllegalClassFormatException("server-properties class bytes target another class");
        }
        StringBuilder trace = new StringBuilder(members.size() * 100);
        appendTrace(trace, "class-shape", classShape.toString());
        for (String member : members) appendTrace(trace, "member-shape", member);
        for (String method : methods) {
            int separator = method.indexOf('\t');
            String fingerprint = WorldAuthoritySessionTransformer.fingerprintMethodCode(
                    bytes,
                    className,
                    method.substring(0, separator),
                    method.substring(separator + 1),
                    methodName -> normalizeMixinMethodName(className, methodName));
            appendTrace(trace, "method", method, fingerprint);
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(trace.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                hex.append(Character.forDigit((value >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(value & 0xf, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JVM does not provide SHA-256", impossible);
        }
    }

    static String fingerprintMinecraftMainBody(byte[] bytes) throws IllegalClassFormatException {
        return WorldAuthoritySessionTransformer.fingerprintMethodCode(
                bytes,
                MAIN,
                "main",
                MAIN_DESCRIPTOR,
                methodName -> normalizeMixinMethodName(MAIN, methodName));
    }

    private static String normalizeMixinMethodName(String className, String methodName) {
        if (MAIN.equals(className)) {
            for (String[] pair : new String[][] {
                    {"handler$", "fabric-data-generation-api-v1$main"},
                    {"handler$", "fabric-gametest-api-v1$main"},
                    {"handler$", "fabric-gametest-api-v1$exitOnError"},
                    {"redirect$", "fabric-gametest-api-v1$isEulaAgreedTo"}}) {
                String prefix = pair[0];
                int end = methodName.indexOf('$', prefix.length());
                if (methodName.startsWith(prefix) && end > prefix.length()
                        && methodName.substring(end + 1).equals(pair[1])
                        && methodName.substring(prefix.length(), end).chars().allMatch(Character::isLetterOrDigit)) {
                    return prefix + "<" + pair[1].substring(0, pair[1].indexOf('$')) + ">$"
                            + pair[1].substring(pair[1].indexOf('$') + 1);
                }
            }
        }
        if ((HANDLER.equals(className) || INTERMEDIARY_PROPERTIES_HANDLER_INTERNAL.equals(className))
                && methodName.startsWith("redirect$")) {
            int end = methodName.indexOf('$', "redirect$".length());
            if (end > "redirect$".length()
                    && "fabric-resource-loader-v0$replaceDefaultDataConfiguration"
                            .equals(methodName.substring(end + 1))
                    && methodName.substring("redirect$".length(), end).chars().allMatch(Character::isLetterOrDigit)) {
                return "redirect$<fabric-resource-loader-v0>$replaceDefaultDataConfiguration";
            }
        }
        if (methodName.startsWith("handler$")) {
            int end = methodName.indexOf('$', "handler$".length());
            if (end > "handler$".length()) {
                String mixin = methodName.substring(end + 1);
                for (String id : new String[] {"fabric-registry-sync-v0", "fabric-lifecycle-events-v1"}) {
                    if (mixin.startsWith(id + "$")) return "handler$<" + id + ">$" + mixin.substring(id.length() + 1);
                }
            }
        }
        return methodName;
    }

    private static boolean isAccessor(String className, String methodName, String descriptor) {
        return ABSTRACT_HANDLER.equals(className) && "rsfabric$getProperties".equals(methodName)
                && "()Ljava/util/Properties;".equals(descriptor)
                || LOADER.equals(className) && "rsfabric$getPropertiesHandler".equals(methodName)
                && "()Lnet/minecraft/server/dedicated/ServerPropertiesHandler;".equals(descriptor);
    }

    static void verifyDirectFieldAccessor(byte[] bytes, String className, String accessorName,
            String accessorDescriptor, String fieldName, String fieldDescriptor)
            throws IllegalClassFormatException {
        int[] methodCount = {0};
        int[] state = {0};
        boolean[] invalid = {false};
        try {
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                        String signature, String[] exceptions) {
                    if (!accessorName.equals(name) || !accessorDescriptor.equals(descriptor)) return null;
                    methodCount[0]++;
                    if (access != Opcodes.ACC_PUBLIC) invalid[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitVarInsn(int opcode, int variable) {
                            if (state[0] == 0 && opcode == Opcodes.ALOAD && variable == 0) state[0] = 1;
                            else invalid[0] = true;
                        }

                        @Override public void visitIntInsn(int opcode, int operand) {
                            invalid[0] = true;
                        }

                        @Override public void visitTypeInsn(int opcode, String type) {
                            invalid[0] = true;
                        }

                        @Override public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                            if (state[0] == 1 && opcode == Opcodes.GETFIELD && className.replace('.', '/').equals(owner)
                                    && fieldName.equals(name) && fieldDescriptor.equals(descriptor)) state[0] = 2;
                            else invalid[0] = true;
                        }

                        @Override public void visitMethodInsn(
                                int opcode, String owner, String name, String descriptor, boolean isInterface) {
                            invalid[0] = true;
                        }

                        @Override public void visitInvokeDynamicInsn(
                                String name, String descriptor, org.objectweb.asm.Handle bootstrapMethodHandle,
                                Object... bootstrapMethodArguments) {
                            invalid[0] = true;
                        }

                        @Override public void visitJumpInsn(int opcode, org.objectweb.asm.Label label) {
                            invalid[0] = true;
                        }

                        @Override public void visitLabel(org.objectweb.asm.Label label) {
                            invalid[0] = true;
                        }

                        @Override public void visitLdcInsn(Object value) {
                            invalid[0] = true;
                        }

                        @Override public void visitIincInsn(int variable, int increment) {
                            invalid[0] = true;
                        }

                        @Override public void visitInsn(int opcode) {
                            if (state[0] == 2 && opcode == Opcodes.ARETURN) state[0] = 3;
                            else invalid[0] = true;
                        }

                        @Override public void visitTableSwitchInsn(
                                int min, int max, org.objectweb.asm.Label defaultLabel,
                                org.objectweb.asm.Label... labels) {
                            invalid[0] = true;
                        }

                        @Override public void visitLookupSwitchInsn(
                                org.objectweb.asm.Label defaultLabel, int[] keys, org.objectweb.asm.Label[] labels) {
                            invalid[0] = true;
                        }

                        @Override public void visitMultiANewArrayInsn(String descriptor, int dimensions) {
                            invalid[0] = true;
                        }

                        @Override public void visitTryCatchBlock(
                                org.objectweb.asm.Label start, org.objectweb.asm.Label end,
                                org.objectweb.asm.Label handler, String type) {
                            invalid[0] = true;
                        }

                        @Override public void visitMaxs(int maxStack, int maxLocals) {
                            if (maxStack != 1 || maxLocals != 1 || state[0] != 3) invalid[0] = true;
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException | LinkageError error) {
            IllegalClassFormatException malformed = new IllegalClassFormatException("field accessor could not be verified");
            malformed.initCause(error);
            throw malformed;
        }
        if (methodCount[0] != 1 || state[0] != 3 || invalid[0]) {
            throw new IllegalClassFormatException("properties field accessor is not a direct pinned field read");
        }
    }

    private static void appendTrace(StringBuilder trace, String event, String... values) {
        trace.append(event.length()).append(':').append(event);
        for (String value : values) {
            String safe = value == null ? "<null>" : value;
            trace.append(safe.length()).append(':').append(safe);
        }
        trace.append('\n');
    }

    private static String boundedFailure(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) message = failure.getClass().getSimpleName();
        return message.length() > 512 ? message.substring(0, 512) : message;
    }
}
