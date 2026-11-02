package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.instrument.IllegalClassFormatException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class ServerPropertiesEvidenceTransformerTest {
    private static final String ABSTRACT_HANDLER = "net/minecraft/server/dedicated/AbstractPropertiesHandler";
    private static final String MAIN = "net/minecraft/server/Main";
    private static final String LOADER = "net/minecraft/server/dedicated/ServerPropertiesLoader";
    private static final String HANDLER = "net/minecraft/server/dedicated/ServerPropertiesHandler";
    private static final String BRIDGE = "dev/rsfabric/bridge/ServerPropertiesEvidence";

    @Test
    void acceptsOnlyTheDirectPinnedFieldReadAccessor() throws Exception {
        ServerPropertiesEvidenceTransformer.verifyDirectFieldAccessor(
                accessorClass(visitor -> directFieldRead(visitor)), ABSTRACT_HANDLER,
                "rsfabric$getProperties", "()Ljava/util/Properties;",
                "properties", "Ljava/util/Properties;");
    }

    @Test
    void rejectsStaticCallPrefixBranchInvokeDynamicAndAdditionalFieldRead() {
        assertRejected(visitor -> {
            visitor.visitMethodInsn(Opcodes.INVOKESTATIC, "example/Helper", "mutate", "()V", false);
            directFieldRead(visitor);
        });

        assertRejected(visitor -> {
            Label target = new Label();
            visitor.visitInsn(Opcodes.ICONST_0);
            visitor.visitJumpInsn(Opcodes.IFEQ, target);
            visitor.visitInsn(Opcodes.NOP);
            visitor.visitLabel(target);
            directFieldRead(visitor);
        });

        assertRejected(visitor -> {
            visitor.visitInvokeDynamicInsn(
                    "mutate", "()Ljava/lang/Runnable;",
                    new Handle(Opcodes.H_INVOKESTATIC, "example/Bootstrap", "bootstrap", "()Ljava/lang/Object;", false));
            visitor.visitInsn(Opcodes.POP);
            directFieldRead(visitor);
        });

        assertRejected(visitor -> {
            directFieldRead(visitor);
            visitor.visitFieldInsn(Opcodes.GETFIELD, ABSTRACT_HANDLER, "other", "Ljava/lang/Object;");
            visitor.visitInsn(Opcodes.ARETURN);
        });
    }

    @Test
    void rejectsStaticOrNonPublicAccessorMethodFlags() {
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyDirectFieldAccessor(
                accessorClass(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, ServerPropertiesEvidenceTransformerTest::directFieldRead),
                ABSTRACT_HANDLER, "rsfabric$getProperties", "()Ljava/util/Properties;",
                "properties", "Ljava/util/Properties;"));
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyDirectFieldAccessor(
                accessorClass(Opcodes.ACC_PRIVATE, ServerPropertiesEvidenceTransformerTest::directFieldRead),
                ABSTRACT_HANDLER, "rsfabric$getProperties", "()Ljava/util/Properties;",
                "properties", "Ljava/util/Properties;"));
    }

    @Test
    void rejectsSyntheticOrFinalFlagsOutsideThePinnedMixinAccessorShape() {
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyDirectFieldAccessor(
                accessorClass(Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC, ServerPropertiesEvidenceTransformerTest::directFieldRead),
                ABSTRACT_HANDLER, "rsfabric$getProperties", "()Ljava/util/Properties;",
                "properties", "Ljava/util/Properties;"));
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyDirectFieldAccessor(
                accessorClass(Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, ServerPropertiesEvidenceTransformerTest::directFieldRead),
                ABSTRACT_HANDLER, "rsfabric$getProperties", "()Ljava/util/Properties;",
                "properties", "Ljava/util/Properties;"));
    }

    @Test
    void loaderStoreReceiptRunsAtTheUniqueSuccessfulReturn() throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, LOADER, null, "java/lang/Object", null);
        MethodVisitor store = writer.visitMethod(Opcodes.ACC_PUBLIC, "store", "()V", null, null);
        store.visitCode();
        store.visitInsn(Opcodes.NOP);
        store.visitInsn(Opcodes.RETURN);
        store.visitMaxs(0, 1);
        store.visitEnd();
        writer.visitEnd();

        byte[] transformed = ServerPropertiesEvidenceTransformer.transformLoaderStore(writer.toByteArray());
        var events = new ArrayList<String>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                if (!"store".equals(name) || !"()V".equals(descriptor)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitInsn(int opcode) {
                        if (opcode == Opcodes.NOP) events.add("store-body");
                        if (opcode == Opcodes.RETURN) events.add("return");
                    }

                    @Override public void visitMethodInsn(int opcode, String owner, String method,
                            String descriptor, boolean isInterface) {
                        if (owner.equals(BRIDGE) && method.equals("reportServerPropertiesEvidenceV2")) {
                            events.add("receipt");
                        }
                    }
                };
            }
        }, 0);

        assertEquals(List.of("store-body", "receipt", "return"), events);
    }

    @Test
    void intermediaryLoaderStoreReceiptRunsAtTheUniqueSuccessfulReturn() throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "net/minecraft/class_3807", null,
                "java/lang/Object", null);
        MethodVisitor store = writer.visitMethod(Opcodes.ACC_PUBLIC, "method_16719", "()V", null, null);
        store.visitCode();
        store.visitInsn(Opcodes.NOP);
        store.visitInsn(Opcodes.RETURN);
        store.visitMaxs(0, 1);
        store.visitEnd();
        writer.visitEnd();

        byte[] transformed = ServerPropertiesEvidenceTransformer.transformLoaderStore(
                writer.toByteArray(), "method_16719");
        var events = new ArrayList<String>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                if (!"method_16719".equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitInsn(int opcode) {
                        if (opcode == Opcodes.NOP) events.add("store-body");
                        if (opcode == Opcodes.RETURN) events.add("return");
                    }

                    @Override public void visitMethodInsn(int opcode, String owner, String method,
                            String descriptor, boolean isInterface) {
                        if (owner.equals(BRIDGE) && method.equals("reportServerPropertiesEvidenceV2")) {
                            events.add("receipt");
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of("store-body", "receipt", "return"), events);
    }

    @Test
    void mainPreUseGateRunsImmediatelyBeforePinnedLevelNameRead() throws Exception {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MAIN, null, "java/lang/Object", null);
        MethodVisitor main = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main",
                "([Ljava/lang/String;)V", null, null);
        main.visitCode();
        main.visitInsn(Opcodes.ACONST_NULL);
        main.visitFieldInsn(Opcodes.GETFIELD, HANDLER, "levelName", "Ljava/lang/String;");
        main.visitInsn(Opcodes.POP);
        main.visitInsn(Opcodes.RETURN);
        main.visitMaxs(1, 1);
        main.visitEnd();
        writer.visitEnd();

        byte[] transformed = ServerPropertiesEvidenceTransformer.transformMinecraftMain(writer.toByteArray());
        var events = new ArrayList<String>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                if (!"main".equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitFieldInsn(int opcode, String owner, String field,
                            String fieldDescriptor) {
                        if (owner.equals(HANDLER) && field.equals("levelName")) events.add("levelName");
                    }

                    @Override public void visitMethodInsn(int opcode, String owner, String method,
                            String methodDescriptor, boolean isInterface) {
                        if (owner.equals(BRIDGE)
                                && method.equals("requireServerPropertiesEvidenceBeforeWorldUse")) {
                            events.add("gate");
                        }
                    }
                };
            }
        }, 0);

        assertEquals(List.of("gate", "levelName"), events);
    }

    @Test
    void intermediaryMinecraft1201SymbolsKeepThePropertiesGateBeforeWorldSessionCreation() throws Exception {
        for (var mapping : List.of(ServerPropertiesEvidenceTransformer.MainSymbolMapping.INTERMEDIARY)) {
            byte[] main = mappedMain(mapping, false, false);
            ServerPropertiesEvidenceTransformer.verifyMinecraftMainMilestones(main, mapping);

            byte[] transformed = ServerPropertiesEvidenceTransformer.transformMinecraftMain(main, mapping);
            var events = new ArrayList<String>();
            new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                        String[] exceptions) {
                    if (!"main".equals(name)) return null;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override public void visitFieldInsn(int opcode, String owner, String field,
                                String fieldDescriptor) {
                            if (field.equals("m") || field.equals("field_16820")) events.add("levelName");
                        }

                        @Override public void visitMethodInsn(int opcode, String owner, String method,
                                String methodDescriptor, boolean isInterface) {
                            if (owner.equals(BRIDGE)
                                    && method.equals("requireServerPropertiesEvidenceBeforeWorldUse")) {
                                events.add("gate");
                            }
                        }
                    };
                }
            }, 0);
            assertEquals(List.of("gate", "levelName"), events);
            assertThrows(IllegalClassFormatException.class, () ->
                    ServerPropertiesEvidenceTransformer.verifyMinecraftMainMilestones(
                            mappedMain(mapping, true, false), mapping));
            assertThrows(IllegalClassFormatException.class, () ->
                    ServerPropertiesEvidenceTransformer.verifyMinecraftMainMilestones(
                            mappedMain(mapping, false, true), mapping));
        }
    }

    @Test
    void pinnedKnotMainMappingsStillRejectUnknownMixinMethodsWhenWorldEntryMilestonesRemainOrdered()
            throws Exception {
        String pinnedSourceSha256 = "e2ac2f63b6e3ef59a741c095e00fce97aedbea1a40e1b8703c5b98630358fdf4";
        String pinnedNamedSourceSha256 = "52c081d3c7b681aa737c5388bf8979fc90e94d115c9bbe4f9dc9354c00d64813";
        var mixinTransformed = addMainMixinInjection(mappedMain(
                ServerPropertiesEvidenceTransformer.MainSymbolMapping.INTERMEDIARY, false, false));

        assertDoesNotThrow(() -> ServerPropertiesEvidenceTransformer.verifyMinecraftMainMilestones(
                mixinTransformed, ServerPropertiesEvidenceTransformer.MainSymbolMapping.INTERMEDIARY));
        assertThrows(IllegalClassFormatException.class, () ->
                ServerPropertiesEvidenceTransformer.pinKnotMinecraftMain(mixinTransformed, pinnedSourceSha256));
        IllegalClassFormatException namedSourceWithUnknownShape = assertThrows(IllegalClassFormatException.class, () ->
                ServerPropertiesEvidenceTransformer.pinKnotMinecraftMain(mixinTransformed, pinnedNamedSourceSha256));
        assertTrue(namedSourceWithUnknownShape.getMessage().contains(
                "post-Mixin Minecraft Main no longer preserves the pinned properties-before-world call order"));
        assertThrows(IllegalClassFormatException.class, () ->
                ServerPropertiesEvidenceTransformer.pinKnotMinecraftMain(
                        mixinTransformed, "b".repeat(64)));
        assertThrows(IllegalClassFormatException.class, () ->
                ServerPropertiesEvidenceTransformer.pinKnotMinecraftMain(
                        mappedMain(ServerPropertiesEvidenceTransformer.MainSymbolMapping.INTERMEDIARY,
                                true, false), pinnedSourceSha256));
    }

    private static byte[] addMainMixinInjection(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"main".equals(name) || !"([Ljava/lang/String;)V".equals(descriptor)) return method;
                return new MethodVisitor(Opcodes.ASM9, method) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, MAIN,
                                "handler$zbg000$fabric-data-generation-api-v1$main", "()V", false);
                    }
                };
            }

            @Override
            public void visitEnd() {
                MethodVisitor handler = super.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC,
                        "handler$zbg000$fabric-data-generation-api-v1$main", "()V", null, null);
                handler.visitCode();
                handler.visitInsn(Opcodes.RETURN);
                handler.visitMaxs(0, 0);
                handler.visitEnd();
                super.visitEnd();
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] mappedMain(
            ServerPropertiesEvidenceTransformer.MainSymbolMapping mapping,
            boolean sessionBeforeLevelName,
            boolean wrongLoaderOwner) {
        String loaderOwner = "net/minecraft/class_3807";
        String loaderMethod = "method_16719";
        String handlerOwner = "net/minecraft/class_3806";
        String handlerField = "field_16820";
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MAIN, null, "java/lang/Object", null);
        MethodVisitor main = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main",
                "([Ljava/lang/String;)V", null, null);
        main.visitCode();
        main.visitInsn(Opcodes.ACONST_NULL);
        main.visitMethodInsn(Opcodes.INVOKEVIRTUAL, wrongLoaderOwner ? "example/loader" : loaderOwner,
                loaderMethod, "()V", false);
        if (sessionBeforeLevelName) mappedCreateSession(main);
        main.visitInsn(Opcodes.ACONST_NULL);
        main.visitFieldInsn(Opcodes.GETFIELD, handlerOwner, handlerField, "Ljava/lang/String;");
        main.visitInsn(Opcodes.POP);
        if (!sessionBeforeLevelName) mappedCreateSession(main);
        main.visitInsn(Opcodes.RETURN);
        main.visitMaxs(2, 1);
        main.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void mappedCreateSession(MethodVisitor main) {
        String owner = "net/minecraft/class_32";
        String method = "method_52236";
        String descriptor = "(Ljava/lang/String;)Lnet/minecraft/class_32$class_5143;";
        main.visitInsn(Opcodes.ACONST_NULL);
        main.visitLdcInsn("world");
        main.visitMethodInsn(Opcodes.INVOKEVIRTUAL, owner, method, descriptor, false);
        main.visitInsn(Opcodes.POP);
    }

    @Test
    void mainMixinMethodSetAndBodiesUseTheSameOrdinalIndependentNormalization() throws Exception {
        byte[] firstOrdinal = mainWithGeneratedMixinHandlers("a12b", false, false);
        byte[] secondOrdinal = mainWithGeneratedMixinHandlers("c34d", false, false);
        String expected = ServerPropertiesEvidenceTransformer.fingerprintMethodSet(MAIN, firstOrdinal);

        assertEquals(
                ServerPropertiesEvidenceTransformer.fingerprintMinecraftMainBody(firstOrdinal),
                ServerPropertiesEvidenceTransformer.fingerprintMinecraftMainBody(secondOrdinal));
        assertDoesNotThrow(() -> ServerPropertiesEvidenceTransformer.verifyMethodSet(
                MAIN, secondOrdinal, expected));
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyMethodSet(
                MAIN, mainWithGeneratedMixinHandlers("c34d", true, false), expected));
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyMethodSet(
                MAIN, mainWithGeneratedMixinHandlers("c34d", false, true), expected));
    }

    @Test
    void mainFingerprintDoesNotNormalizeMixinLikeReferencesOwnedByAnotherClass() throws Exception {
        byte[] firstOrdinal = mainWithExternalMixinLikeReferences("a12b");
        byte[] secondOrdinal = mainWithExternalMixinLikeReferences("c34d");
        String expected = ServerPropertiesEvidenceTransformer.fingerprintMethodSet(MAIN, firstOrdinal);

        assertNotEquals(
                ServerPropertiesEvidenceTransformer.fingerprintMinecraftMainBody(firstOrdinal),
                ServerPropertiesEvidenceTransformer.fingerprintMinecraftMainBody(secondOrdinal));
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyMethodSet(
                MAIN, secondOrdinal, expected));
    }

    private static byte[] mainWithGeneratedMixinHandlers(
            String ordinal, boolean changeHandlerBody, boolean duplicateCanonicalMethod) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MAIN, null, "java/lang/Object", null);
        String dataGeneration = "handler$" + ordinal + "$fabric-data-generation-api-v1$main";
        String gameTestMain = "handler$" + ordinal + "$fabric-gametest-api-v1$main";
        String gameTestError = "handler$" + ordinal + "$fabric-gametest-api-v1$exitOnError";
        String gameTestEula = "redirect$" + ordinal + "$fabric-gametest-api-v1$isEulaAgreedTo";

        MethodVisitor main = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null);
        main.visitCode();
        for (String generatedMethod : List.of(dataGeneration, gameTestMain, gameTestError, gameTestEula)) {
            main.visitMethodInsn(Opcodes.INVOKESTATIC, MAIN, generatedMethod, "()V", false);
        }
        main.visitInsn(Opcodes.RETURN);
        main.visitMaxs(0, 1);
        main.visitEnd();

        addStaticMixinMethod(writer, dataGeneration, changeHandlerBody);
        addStaticMixinMethod(writer, gameTestMain, false);
        addStaticMixinMethod(writer, gameTestError, false);
        addStaticMixinMethod(writer, gameTestEula, false);
        if (duplicateCanonicalMethod) {
            addStaticMixinMethod(writer, "handler$e56f$fabric-data-generation-api-v1$main", false);
        }
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static byte[] mainWithExternalMixinLikeReferences(String ordinal) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, MAIN, null, "java/lang/Object", null);
        MethodVisitor main = writer.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null);
        main.visitCode();
        String externalMethod = "handler$" + ordinal + "$fabric-data-generation-api-v1$main";
        main.visitMethodInsn(Opcodes.INVOKESTATIC, "example/External", externalMethod, "()V", false);
        main.visitLdcInsn(new org.objectweb.asm.Handle(
                Opcodes.H_INVOKESTATIC, "example/External", externalMethod, "()V", false));
        main.visitInsn(Opcodes.POP);
        main.visitInsn(Opcodes.RETURN);
        main.visitMaxs(1, 1);
        main.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void addStaticMixinMethod(ClassWriter writer, String name, boolean changedBody) {
        MethodVisitor method = writer.visitMethod(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, name, "()V", null, null);
        method.visitCode();
        if (changedBody) {
            method.visitInsn(Opcodes.ICONST_0);
            method.visitInsn(Opcodes.POP);
        } else {
            method.visitInsn(Opcodes.NOP);
        }
        method.visitInsn(Opcodes.RETURN);
        method.visitMaxs(0, 0);
        method.visitEnd();
    }

    @Test
    void minecraftPropertyInputReadsAreReplacedByTheAuthenticatedSnapshotBridge() throws Exception {
        byte[] transformed = ServerPropertiesEvidenceTransformer.transformPropertiesInput(
                propertiesInputClass(ABSTRACT_HANDLER, "loadProperties"));
        assertPropertyInputCalls(transformed, "loadProperties");
    }

    @Test
    void intermediaryMinecraftPropertyInputUsesTheAuthenticatedSnapshotBridge() throws Exception {
        String intermediaryClass = "net/minecraft/class_3808";
        String intermediaryMethod = "method_16727";
        byte[] transformed = ServerPropertiesEvidenceTransformer.transformPropertiesInput(
                propertiesInputClass(intermediaryClass, intermediaryMethod), intermediaryMethod);
        assertPropertyInputCalls(transformed, intermediaryMethod);
    }

    private static void assertPropertyInputCalls(byte[] transformed, String methodName) {
        var calls = new ArrayList<String>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                if (!methodName.equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method,
                            String methodDescriptor, boolean isInterface) {
                        if (method.equals("newInputStream") || method.equals("newBufferedReader")
                                || owner.equals(BRIDGE)) {
                            calls.add(owner + "." + method);
                        }
                    }
                };
            }
        }, 0);

        assertEquals(List.of(
                "dev/rsfabric/bridge/ServerPropertiesEvidence.openServerPropertiesEvidenceInputStream",
                "dev/rsfabric/bridge/ServerPropertiesEvidence.openServerPropertiesEvidenceReader"), calls);
    }

    private static byte[] propertiesInputClass(String className, String methodName) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, className, null, "java/lang/Object", null);
        MethodVisitor loadProperties = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                methodName, "(Ljava/nio/file/Path;)Ljava/util/Properties;", null, null);
        loadProperties.visitCode();
        loadProperties.visitVarInsn(Opcodes.ALOAD, 0);
        loadProperties.visitInsn(Opcodes.ICONST_0);
        loadProperties.visitTypeInsn(Opcodes.ANEWARRAY, "java/nio/file/OpenOption");
        loadProperties.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "newInputStream",
                "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;", false);
        loadProperties.visitInsn(Opcodes.POP);
        loadProperties.visitVarInsn(Opcodes.ALOAD, 0);
        loadProperties.visitFieldInsn(Opcodes.GETSTATIC, "java/nio/charset/StandardCharsets", "ISO_8859_1",
                "Ljava/nio/charset/Charset;");
        loadProperties.visitMethodInsn(Opcodes.INVOKESTATIC, "java/nio/file/Files", "newBufferedReader",
                "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;", false);
        loadProperties.visitInsn(Opcodes.POP);
        loadProperties.visitTypeInsn(Opcodes.NEW, "java/util/Properties");
        loadProperties.visitInsn(Opcodes.DUP);
        loadProperties.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/Properties", "<init>", "()V", false);
        loadProperties.visitInsn(Opcodes.ARETURN);
        loadProperties.visitMaxs(0, 1);
        loadProperties.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void assertRejected(Consumer<MethodVisitor> methodBody) {
        assertThrows(IllegalClassFormatException.class, () -> ServerPropertiesEvidenceTransformer.verifyDirectFieldAccessor(
                accessorClass(methodBody), ABSTRACT_HANDLER,
                "rsfabric$getProperties", "()Ljava/util/Properties;",
                "properties", "Ljava/util/Properties;"));
    }

    private static byte[] accessorClass(Consumer<MethodVisitor> methodBody) {
        return accessorClass(Opcodes.ACC_PUBLIC, methodBody);
    }

    private static byte[] accessorClass(int methodAccess, Consumer<MethodVisitor> methodBody) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, ABSTRACT_HANDLER,
                null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE, "properties", "Ljava/util/Properties;", null, null).visitEnd();
        writer.visitField(Opcodes.ACC_PRIVATE, "other", "Ljava/lang/Object;", null, null).visitEnd();
        MethodVisitor accessor = writer.visitMethod(methodAccess, "rsfabric$getProperties",
                "()Ljava/util/Properties;", null, null);
        accessor.visitCode();
        methodBody.accept(accessor);
        accessor.visitMaxs(0, 1);
        accessor.visitEnd();
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void directFieldRead(MethodVisitor visitor) {
        visitor.visitVarInsn(Opcodes.ALOAD, 0);
        visitor.visitFieldInsn(Opcodes.GETFIELD, ABSTRACT_HANDLER, "properties", "Ljava/util/Properties;");
        visitor.visitInsn(Opcodes.ARETURN);
    }
}
