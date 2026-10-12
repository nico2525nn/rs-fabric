package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

final class FabricRuntimeOriginSnapshotTransformerTest {
    @Test
    void returnsMalformedReplacementBytesWhenPinnedHookInstallationFails() {
        byte[] failedClosed = new FabricRuntimeOriginSnapshotTransformer().transform(
                null,
                ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/launch/knot/Knot",
                null,
                null,
                new byte[] {0});

        assertArrayEquals(new byte[] {0}, failedClosed);
    }

    @Test
    void capturesAtThePinnedKnotBoundaryBeforeAnyModPrelaunchDispatch() throws Exception {
        byte[] knotBytes;
        try (InputStream input = getClass().getResourceAsStream(
                "/net/fabricmc/loader/impl/launch/knot/Knot.class")) {
            assertNotNull(input, "pinned Fabric Loader Knot class is on the test classpath");
            knotBytes = input.readAllBytes();
        }

        byte[] transformed = new FabricRuntimeOriginSnapshotTransformer().transform(
                null,
                ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/launch/knot/Knot",
                null,
                null,
                knotBytes);
        assertNotNull(transformed);

        List<String> events = new ArrayList<>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("init") || !descriptor.equals("([Ljava/lang/String;)Ljava/lang/ClassLoader;")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (opcode == Opcodes.INVOKEINTERFACE
                                && owner.equals("net/fabricmc/loader/impl/game/GameProvider")
                                && methodName.equals("unlockClassPath")) {
                            events.add("unlock");
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("net/fabricmc/loader/impl/launch/FabricMixinBootstrap")
                                && methodName.equals("init")) {
                            events.add("mixin-bootstrap");
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("captureRuntimeClassOriginSnapshotFromKnotInit")
                                && methodDescriptor.equals("()V")) {
                            events.add("snapshot");
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("beginTrustedGameClassPathExpansionFromKnot")) {
                            events.add("unlock-begin");
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("endTrustedGameClassPathExpansionFromKnot")) {
                            events.add("unlock-end");
                        }
                        if (opcode == Opcodes.INVOKEVIRTUAL
                                && owner.equals("net/fabricmc/loader/impl/FabricLoaderImpl")
                                && methodName.equals("invokeEntrypoints")
                                && methodDescriptor.equals(
                                        "(Ljava/lang/String;Ljava/lang/Class;Ljava/util/function/Consumer;)V")) {
                            events.add("dispatch");
                        }
                    }
                };
            }
        }, 0);

        assertEquals(
                List.of("snapshot", "mixin-bootstrap", "unlock-begin", "unlock", "unlock-end", "dispatch", "unlock-end"),
                events);
    }

    @Test
    void serializesAndGuardsEveryPinnedKnotClassPathPolicyMutation() throws Exception {
        byte[] delegateBytes;
        try (InputStream input = getClass().getResourceAsStream(
                "/net/fabricmc/loader/impl/launch/knot/KnotClassDelegate.class")) {
            assertNotNull(input, "pinned Fabric Loader KnotClassDelegate class is on the test classpath");
            delegateBytes = input.readAllBytes();
        }

        byte[] transformed = new FabricRuntimeOriginSnapshotTransformer().transform(
                null,
                ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/launch/knot/KnotClassDelegate",
                null,
                null,
                delegateBytes);
        assertNotNull(transformed);
        List<String> guardedMutators = new ArrayList<>();
        List<String> firstInstructions = new ArrayList<>();
        ClassReader reader = new ClassReader(transformed);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                boolean mutation = name.equals("addCodeSource")
                                && descriptor.equals("(Ljava/nio/file/Path;)V")
                        || name.equals("setAllowedPrefixes")
                                && descriptor.equals("(Ljava/nio/file/Path;[Ljava/lang/String;)V")
                        || name.equals("setValidParentClassPath")
                                && descriptor.equals("(Ljava/util/Collection;)V");
                if (!mutation) {
                    return null;
                }
                guardedMutators.add(name);
                assertTrue((access & Opcodes.ACC_SYNCHRONIZED) != 0);
                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean firstInstruction = true;

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (firstInstruction) {
                            firstInstruction = false;
                            assertEquals(Opcodes.INVOKESTATIC, opcode);
                            assertEquals(
                                    "dev/rsfabric/frontend/observer/PostMixinObserverAgent", owner);
                            assertEquals(
                                    "assertRuntimeClassPathMutationAllowedFromKnotClassDelegate", methodName);
                            assertEquals("()V", methodDescriptor);
                            firstInstructions.add(name);
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of("addCodeSource", "setAllowedPrefixes", "setValidParentClassPath"), guardedMutators);
        assertEquals(List.of("addCodeSource", "setAllowedPrefixes", "setValidParentClassPath"), firstInstructions);

        byte[] loaderBytes;
        try (InputStream input = getClass().getResourceAsStream("/net/fabricmc/loader/impl/FabricLoaderImpl.class")) {
            assertNotNull(input, "pinned Fabric Loader implementation class is on the test classpath");
            loaderBytes = input.readAllBytes();
        }
        byte[] transformedLoader = new FabricRuntimeOriginSnapshotTransformer().transform(
                null,
                ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/FabricLoaderImpl",
                null,
                null,
                loaderBytes);
        assertNotNull(transformedLoader);
        byte[] urlLoaderBytes;
        try (InputStream input = getClass().getResourceAsStream(
                "/net/fabricmc/loader/impl/launch/knot/KnotClassLoader$DynamicURLClassLoader.class")) {
            assertNotNull(input, "pinned Fabric Loader DynamicURLClassLoader class is on the test classpath");
            urlLoaderBytes = input.readAllBytes();
        }
        byte[] transformedUrlLoader = new FabricRuntimeOriginSnapshotTransformer().transform(
                null,
                ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/launch/knot/KnotClassLoader$DynamicURLClassLoader",
                null,
                null,
                urlLoaderBytes);
        assertNotNull(transformedUrlLoader);
        assertTrue(FabricRuntimeOriginSnapshotTransformer.classPathMutationGateInstalled());
        List<String> candidateAssociationOrder = new ArrayList<>();
        new ClassReader(transformedLoader).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("addMod")
                        || !descriptor.equals("(Lnet/fabricmc/loader/impl/discovery/ModCandidateImpl;)V")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean constructedContainer;
                    private boolean duplicatedContainer;

                    @Override
                    public void visitInsn(int opcode) {
                        if (constructedContainer) {
                            assertEquals(Opcodes.DUP, opcode);
                            candidateAssociationOrder.add("duplicate-container");
                            constructedContainer = false;
                            duplicatedContainer = true;
                        }
                    }

                    @Override
                    public void visitVarInsn(int opcode, int variable) {
                        if (duplicatedContainer) {
                            assertEquals(Opcodes.ALOAD, opcode);
                            assertEquals(1, variable);
                            candidateAssociationOrder.add("load-candidate");
                            duplicatedContainer = false;
                        }
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (owner.equals("net/fabricmc/loader/impl/ModContainerImpl")
                                && methodName.equals("<init>")
                                && methodDescriptor.equals(
                                        "(Lnet/fabricmc/loader/impl/discovery/ModCandidateImpl;)V")) {
                            candidateAssociationOrder.add("construct-container");
                            constructedContainer = true;
                        } else if (owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("recordModContainerCandidate")) {
                            candidateAssociationOrder.add("associate-candidate");
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of(
                "construct-container", "duplicate-container", "load-candidate", "associate-candidate"),
                candidateAssociationOrder);
    }

    @Test
    void wrapsKnotAddToClassPathWithAnAtomicDelegateMonitorAndPreMutationGate() throws Exception {
        byte[] knotBytes;
        try (InputStream input = getClass().getResourceAsStream(
                "/net/fabricmc/loader/impl/launch/knot/Knot.class")) {
            assertNotNull(input);
            knotBytes = input.readAllBytes();
        }
        byte[] transformed = new FabricRuntimeOriginSnapshotTransformer().transform(
                null, ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/launch/knot/Knot", null, null, knotBytes);
        assertNotNull(transformed);

        List<String> synchronizedMutationOrder = new ArrayList<>();
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!name.equals("addToClassPath")
                        || !descriptor.equals("(Ljava/nio/file/Path;[Ljava/lang/String;)V")) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.MONITORENTER) synchronizedMutationOrder.add("monitor-enter");
                        if (opcode == Opcodes.MONITOREXIT) synchronizedMutationOrder.add("monitor-exit");
                    }

                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("runtimeClassPathMutationLockFromKnot")) {
                            synchronizedMutationOrder.add("lock");
                        } else if (owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("assertRuntimeClassPathMutationAllowedFromKnot")) {
                            synchronizedMutationOrder.add("gate");
                        } else if (methodName.equals("$rsfabric$addToClassPath")) {
                            synchronizedMutationOrder.add("mutate");
                        }
                    }
                };
            }
        }, 0);
        assertEquals(List.of("lock", "monitor-enter", "gate", "mutate", "monitor-exit", "monitor-exit"),
                synchronizedMutationOrder);
    }

    @Test
    void wrapsThePinnedDynamicUrlSinkWithTheSameDelegateMonitorAndSealGate() throws Exception {
        byte[] urlLoaderBytes;
        try (InputStream input = getClass().getResourceAsStream(
                "/net/fabricmc/loader/impl/launch/knot/KnotClassLoader$DynamicURLClassLoader.class")) {
            assertNotNull(input, "pinned Fabric Loader DynamicURLClassLoader class is on the test classpath");
            urlLoaderBytes = input.readAllBytes();
        }

        byte[] transformed = new FabricRuntimeOriginSnapshotTransformer().transform(
                null,
                ClassLoader.getSystemClassLoader(),
                "net/fabricmc/loader/impl/launch/knot/KnotClassLoader$DynamicURLClassLoader",
                null,
                null,
                urlLoaderBytes);
        assertNotNull(transformed);

        List<String> urlMutationOrder = new ArrayList<>();
        boolean[] retainedSinkIsPrivateSynthetic = {false};
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!descriptor.equals("(Ljava/net/URL;)V")) return null;
                if (name.equals("$rsfabric$addURL")) {
                    retainedSinkIsPrivateSynthetic[0] = (access & Opcodes.ACC_PRIVATE) != 0
                            && (access & Opcodes.ACC_SYNTHETIC) != 0;
                    return null;
                }
                if (!name.equals("addURL")) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(
                            int opcode, String owner, String methodName, String methodDescriptor, boolean isInterface) {
                        if (owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("runtimeClassPathMutationLockFromDynamicUrlLoader")) {
                            urlMutationOrder.add("lock");
                        } else if (owner.equals("dev/rsfabric/frontend/observer/PostMixinObserverAgent")
                                && methodName.equals("assertRuntimeClassPathMutationAllowedFromDynamicUrlLoader")) {
                            urlMutationOrder.add("gate");
                        } else if (methodName.equals("$rsfabric$addURL")) {
                            urlMutationOrder.add("mutate");
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.MONITORENTER) urlMutationOrder.add("monitor-enter");
                        if (opcode == Opcodes.MONITOREXIT) urlMutationOrder.add("monitor-exit");
                    }
                };
            }
        }, 0);

        assertTrue(retainedSinkIsPrivateSynthetic[0]);
        assertEquals(List.of("lock", "monitor-enter", "gate", "mutate", "monitor-exit", "monitor-exit"),
                urlMutationOrder);
    }
}
