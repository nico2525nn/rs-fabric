package dev.rsfabric.frontend.observer;

import java.lang.StackWalker.StackFrame;
import java.lang.ref.WeakReference;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Captures Mixin handler ownership from transformed bytes before runtime gates inspect a stack. */
final class MixinMethodProvenanceIndex {
    private static final String MIXIN_MERGED_ANNOTATION =
            "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";
    private static final byte[] MIXIN_MERGED_MARKER = MIXIN_MERGED_ANNOTATION.getBytes(StandardCharsets.UTF_8);
    private static final String INVALID_OWNER = "<invalid MixinMerged owner>";
    private static final String CONFLICTING_OWNER = "<conflicting MixinMerged owners>";

    private final int maximumEntries;
    // `owners` is a mutable diagnostic/work cache. All security decisions read
    // `frozenOwners`, an immutable copy updated only by transformed-byte observation.
    private final ConcurrentHashMap<MethodKey, MixinOwner> owners = new ConcurrentHashMap<>();
    private volatile Map<MethodKey, MixinOwner> frozenOwners = Map.of();

    MixinMethodProvenanceIndex(int maximumEntries) {
        if (maximumEntries < 1) {
            throw new IllegalArgumentException("maximumEntries must be positive");
        }
        this.maximumEntries = maximumEntries;
    }

    List<ObservedMethod> observe(ClassLoader loader, String suppliedClassName, byte[] classfileBuffer) {
        if (!isClassfile(classfileBuffer) || !containsMixinMergedMarker(classfileBuffer)) {
            return List.of();
        }
        ClassReader reader = new ClassReader(classfileBuffer);
        String className = suppliedClassName == null ? reader.getClassName() : suppliedClassName;
        List<PendingOwner> pendingOwners = new ArrayList<>();
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(
                    int access, String methodName, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    private String mergedMixinOwner;
                    private boolean hasMergedAnnotation;

                    @Override
                    public AnnotationVisitor visitAnnotation(String annotationDescriptor, boolean visible) {
                        if (!MIXIN_MERGED_ANNOTATION.equals(annotationDescriptor)) {
                            return null;
                        }
                        hasMergedAnnotation = true;
                        return new AnnotationVisitor(Opcodes.ASM9) {
                            @Override
                            public void visit(String name, Object value) {
                                if (name.equals("mixin") && value instanceof String mixinName) {
                                    mergedMixinOwner = mixinName;
                                }
                            }
                        };
                    }

                    @Override
                    public void visitEnd() {
                        if (hasMergedAnnotation) {
                            String owner = mergedMixinOwner == null || mergedMixinOwner.isBlank()
                                    ? INVALID_OWNER
                                    : mergedMixinOwner;
                            pendingOwners.add(new PendingOwner(
                                    new MethodKey(loader, className, methodName, descriptor), owner));
                        }
                    }
                };
            }
        }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);

        Map<MethodKey, MixinOwner> candidates = new HashMap<>();
        for (PendingOwner pending : pendingOwners) {
            candidates.put(
                    pending.key(),
                    new MixinOwner(pending.owner(), sourceOrigin(loader, pending.owner())));
        }
        List<ObservedMethod> observed = new ArrayList<>(pendingOwners.size());
        synchronized (this) {
            Map<MethodKey, MixinOwner> updated = new HashMap<>(frozenOwners);
            for (PendingOwner pending : pendingOwners) {
                MixinOwner candidate = candidates.get(pending.key());
                MixinOwner previous = updated.putIfAbsent(pending.key(), candidate);
                if (previous != null && !previous.equals(candidate)) {
                    updated.put(pending.key(), new MixinOwner(CONFLICTING_OWNER, null));
                }
            }
            if (updated.size() > maximumEntries) {
                throw new IllegalStateException("Mixin handler provenance exceeded its bounded capacity");
            }
            frozenOwners = Map.copyOf(updated);
            for (PendingOwner pending : pendingOwners) {
                MixinOwner owner = updated.get(pending.key());
                if (owner != null) {
                    owners.put(pending.key(), owner);
                }
            }
            for (PendingOwner pending : pendingOwners) {
                MixinOwner owner = updated.get(pending.key());
                if (owner == null) {
                    observed.add(new ObservedMethod(
                            pending.key().className,
                            pending.key().methodName,
                            pending.key().descriptor,
                            INVALID_OWNER,
                            null));
                } else {
                    observed.add(new ObservedMethod(
                            pending.key().className,
                            pending.key().methodName,
                            pending.key().descriptor,
                            owner.className(),
                            owner.sourceOrigin()));
                }
            }
        }
        return List.copyOf(observed);
    }

    private static boolean isClassfile(byte[] bytes) {
        return bytes != null
                && bytes.length >= 8
                && (bytes[0] & 0xff) == 0xca
                && (bytes[1] & 0xff) == 0xfe
                && (bytes[2] & 0xff) == 0xba
                && (bytes[3] & 0xff) == 0xbe;
    }

    private static boolean containsMixinMergedMarker(byte[] bytes) {
        for (int start = 0; start <= bytes.length - MIXIN_MERGED_MARKER.length; start++) {
            int matched = 0;
            while (matched < MIXIN_MERGED_MARKER.length
                    && bytes[start + matched] == MIXIN_MERGED_MARKER[matched]) {
                matched++;
            }
            if (matched == MIXIN_MERGED_MARKER.length) {
                return true;
            }
        }
        return false;
    }

    String owner(ClassLoader loader, String className, String methodName, String descriptor) {
        if (className == null || methodName == null || descriptor == null) {
            return null;
        }
        MixinOwner owner = frozenOwners.get(new MethodKey(loader, className.replace('.', '/'), methodName, descriptor));
        return owner == null ? null : owner.className();
    }

    String owner(StackFrame frame) {
        if (frame == null) {
            return null;
        }
        return owner(
                frame.getDeclaringClass().getClassLoader(),
                frame.getClassName(),
                frame.getMethodName(),
                frame.getDescriptor());
    }

    Path sourceOrigin(StackFrame frame) {
        if (frame == null) {
            return null;
        }
        return sourceOrigin(
                frame.getDeclaringClass().getClassLoader(),
                frame.getClassName(),
                frame.getMethodName(),
                frame.getDescriptor());
    }

    Path sourceOrigin(ClassLoader loader, String className, String methodName, String descriptor) {
        if (className == null || methodName == null || descriptor == null) {
            return null;
        }
        MixinOwner owner = frozenOwners.get(new MethodKey(
                loader,
                className.replace('.', '/'),
                methodName,
                descriptor));
        return owner == null ? null : owner.sourceOrigin();
    }

    String trustedOwner(StackFrame frame) {
        if (frame == null) {
            return null;
        }
        return trustedOwner(
                frame.getDeclaringClass().getClassLoader(),
                frame.getClassName(),
                frame.getMethodName(),
                frame.getDescriptor());
    }

    String trustedOwner(ClassLoader loader, String className, String methodName, String descriptor) {
        return owner(loader, className, methodName, descriptor);
    }

    Path trustedSourceOrigin(StackFrame frame) {
        if (frame == null) {
            return null;
        }
        return trustedSourceOrigin(
                frame.getDeclaringClass().getClassLoader(),
                frame.getClassName(),
                frame.getMethodName(),
                frame.getDescriptor());
    }

    Path trustedSourceOrigin(ClassLoader loader, String className, String methodName, String descriptor) {
        return sourceOrigin(loader, className, methodName, descriptor);
    }

    synchronized void releaseLiveOrigins() {
        frozenOwners = Map.of();
        owners.clear();
    }

    private static Path sourceOrigin(ClassLoader loader, String mixinClassName) {
        if (loader == null || mixinClassName == null || mixinClassName.startsWith("<")) {
            return null;
        }
        String classEntry = mixinClassName.replace('.', '/') + ".class";
        try {
            URL classResource = loader.getResource(classEntry);
            if (classResource == null) {
                return null;
            }
            if (classResource.openConnection() instanceof JarURLConnection connection) {
                if (!classEntry.equals(connection.getEntryName())) {
                    return null;
                }
                return Path.of(connection.getJarFileURL().toURI()).toRealPath();
            }
            if (!classResource.getProtocol().equals("file")) {
                return null;
            }
            Path resourcePath = Path.of(classResource.toURI()).toRealPath();
            if (!resourcePath.endsWith(Path.of(classEntry))) {
                return null;
            }
            Path classRoot = resourcePath;
            for (int index = 0; index < Path.of(classEntry).getNameCount(); index++) {
                classRoot = classRoot.getParent();
                if (classRoot == null) {
                    return null;
                }
            }
            return classRoot;
        } catch (Exception unavailableSourceResource) {
            return null;
        }
    }

    record ObservedMethod(
            String targetClassName,
            String methodName,
            String descriptor,
            String mixinClassName,
            Path sourceOrigin) {}

    private record PendingOwner(MethodKey key, String owner) {}

    private record MixinOwner(String className, Path sourceOrigin) {}

    private static final class MethodKey {
        private final WeakLoaderIdentity loader;
        private final String className;
        private final String methodName;
        private final String descriptor;
        private final int hashCode;

        private MethodKey(ClassLoader loader, String className, String methodName, String descriptor) {
            this.loader = new WeakLoaderIdentity(loader);
            this.className = className;
            this.methodName = methodName;
            this.descriptor = descriptor;
            this.hashCode = 31 * (31 * (31 * this.loader.hashCode() + className.hashCode())
                    + methodName.hashCode()) + descriptor.hashCode();
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof MethodKey key)) {
                return false;
            }
            return loader.equals(key.loader)
                    && className.equals(key.className)
                    && methodName.equals(key.methodName)
                    && descriptor.equals(key.descriptor);
        }

        @Override
        public int hashCode() {
            return hashCode;
        }
    }

    private static final class WeakLoaderIdentity {
        private final WeakReference<ClassLoader> loader;
        private final int identityHash;
        private final boolean bootstrapLoader;

        private WeakLoaderIdentity(ClassLoader loader) {
            this.loader = new WeakReference<>(loader);
            this.identityHash = System.identityHashCode(loader);
            this.bootstrapLoader = loader == null;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof WeakLoaderIdentity identity)) {
                return false;
            }
            if (bootstrapLoader || identity.bootstrapLoader) {
                return bootstrapLoader && identity.bootstrapLoader;
            }
            ClassLoader current = loader.get();
            return current != null && current == identity.loader.get();
        }

        @Override
        public int hashCode() {
            return identityHash;
        }
    }
}
