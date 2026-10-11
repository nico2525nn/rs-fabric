package dev.rsfabric.frontend.observer;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Reads method-level Mixin merge metadata from the exact bytes being observed. */
final class MixinMergedMethodReader {
    private static final int MAXIMUM_METHOD_FIELD_JSON_UTF8_BYTES = 2048;
    private static final String MIXIN_MERGED_ANNOTATION =
            "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final byte[] MIXIN_MERGED_MARKER =
            MIXIN_MERGED_ANNOTATION.getBytes(StandardCharsets.UTF_8);

    private MixinMergedMethodReader() {}

    static Result read(byte[] classfileBytes, int maximumMethods) {
        if (maximumMethods < 1) {
            throw new IllegalArgumentException("maximumMethods must be positive");
        }
        if (!containsMixinMergedMarker(classfileBytes)) {
            return new Result(List.of(), 0, 0);
        }

        List<ObservedMethod> methods = new ArrayList<>();
        int[] omittedMethodCount = {0};
        int[] invalidOwnerCount = {0};
        new ClassReader(classfileBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    private boolean annotationObserved;
                    private String mixinClassName;
                    private boolean conflictingOwners;

                    @Override
                    public AnnotationVisitor visitAnnotation(String annotationDescriptor, boolean visible) {
                        if (!MIXIN_MERGED_ANNOTATION.equals(annotationDescriptor)) {
                            return null;
                        }
                        annotationObserved = true;
                        String[] annotationOwner = {null};
                        boolean[] ownerObserved = {false};
                        boolean[] invalidOwner = {false};
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String elementName, Object value) {
                                if (!"mixin".equals(elementName)) {
                                    return;
                                }
                                if (ownerObserved[0]) {
                                    invalidOwner[0] = true;
                                }
                                ownerObserved[0] = true;
                                if (!(value instanceof String owner)
                                        || owner.isBlank()
                                        || !isBoundedMethodField(owner)) {
                                    invalidOwner[0] = true;
                                } else {
                                    annotationOwner[0] = owner;
                                }
                            }

                            @Override
                            public void visitEnd() {
                                if (!ownerObserved[0] || invalidOwner[0]) {
                                    conflictingOwners = true;
                                } else if (mixinClassName != null
                                        && !mixinClassName.equals(annotationOwner[0])) {
                                    conflictingOwners = true;
                                } else {
                                    mixinClassName = annotationOwner[0];
                                }
                            }
                        };
                    }

                    @Override
                    public void visitEnd() {
                        if (!annotationObserved) {
                            return;
                        }
                        boolean ownerValid = !conflictingOwners && mixinClassName != null;
                        if (!ownerValid) {
                            invalidOwnerCount[0]++;
                        }
                        if (methods.size() >= maximumMethods
                                || !isBoundedMethodField(name)
                                || !isBoundedMethodField(descriptor)) {
                            omittedMethodCount[0]++;
                            return;
                        }
                        methods.add(new ObservedMethod(
                                name,
                                descriptor,
                                ownerValid ? mixinClassName : null));
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return new Result(List.copyOf(methods), omittedMethodCount[0], invalidOwnerCount[0]);
    }

    private static boolean containsMixinMergedMarker(byte[] bytes) {
        if (bytes == null || bytes.length < MIXIN_MERGED_MARKER.length) {
            return false;
        }
        outer:
        for (int start = 0; start <= bytes.length - MIXIN_MERGED_MARKER.length; start++) {
            for (int offset = 0; offset < MIXIN_MERGED_MARKER.length; offset++) {
                if (bytes[start + offset] != MIXIN_MERGED_MARKER[offset]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isBoundedMethodField(String value) {
        return ClassObservation.jsonStringUtf8ByteLengthAtMost(
                value, MAXIMUM_METHOD_FIELD_JSON_UTF8_BYTES)
                <= MAXIMUM_METHOD_FIELD_JSON_UTF8_BYTES;
    }

    record ObservedMethod(String name, String descriptor, String mixinClassName) {}

    record Result(List<ObservedMethod> methods, int omittedMethodCount, int invalidOwnerCount) {}
}
