package dev.rsfabric.frontend.observer;

import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.lang.ref.WeakReference;
import java.lang.ref.ReferenceQueue;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.objectweb.asm.ClassReader;

/**
 * Observes the raw and post-Mixin source bytes returned by the pinned Knot class loader.
 * This registry does not authorize class definitions; it only checks whether a later definition
 * request in the same thread would match the captured source evidence. The registry is deliberately
 * thread-local so nested class loads cannot borrow another load's evidence.
 */
final class RuntimeDefinitionSourceReceiptRegistry {
    static final int CONSUME_REJECTION_NONE = 0;
    static final int CONSUME_REJECTION_NO_FRAME_STACK = 1;
    static final int CONSUME_REJECTION_NO_TOP_FRAME = 2;
    static final int CONSUME_REJECTION_IDENTITY_MISMATCH = 3;
    static final int CONSUME_REJECTION_REPLAYED = 4;
    static final int CONSUME_REJECTION_INCOMPLETE_EVIDENCE = 5;
    static final int CONSUME_REJECTION_DEFINITION_DIGEST = 6;
    static final int CONSUME_REJECTION_ORIGIN_OR_RAW_DIGEST = 7;

    private static final int MAXIMUM_NESTED_LOADS = 64;
    private static final int MAXIMUM_CLASS_BYTES = 16 * 1024 * 1024;
    private static final String CLASS_SUFFIX = ".class";
    private static final String MIXINEXTRAS_CLASS_GEN_UTILS = "com/llamalad7/mixinextras/utils/ClassGenUtils";
    private static final String MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR =
            "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator";
    private static final String MIXINEXTRAS_GENERATED_IMPL_DUMMY =
            "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy";
    private static final String MIXINEXTRAS_GENERATED_CLASS_PREFIX =
            "com/llamalad7/mixinextras/sugar/impl/ref/generated/";
    private static final byte[] PINNED_MIXINEXTRAS_CLASS_GEN_UTILS_SHA256 =
            java.util.HexFormat.of().parseHex("dcb95243deb993d2e5dcf6f9431135e0c6ce508e29bbd5768009471b3f1fb76d");
    private static final byte[] PINNED_MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR_SHA256 =
            java.util.HexFormat.of().parseHex("ce376967f40f886741d5e45219a7de66ec39c170b1fdaaf14f990a36fdb422ec");
    private static final byte[] PINNED_MIXINEXTRAS_GENERATED_IMPL_DUMMY_SHA256 =
            java.util.HexFormat.of().parseHex("5ca5e16a338dfa1eadb17b8a593e47661627edce17234476465b995e196a21a9");

    record Receipt(
            Path origin,
            byte[] rawClassDigest,
            byte[] definitionDigest,
            String sourceInternalName,
            MixinGeneratedSource mixinGeneratedSource) {
        Receipt {
            if (origin == null || rawClassDigest == null || rawClassDigest.length != 32
                    || definitionDigest == null || definitionDigest.length != 32
                    || sourceInternalName == null || sourceInternalName.isBlank()) {
                throw new IllegalArgumentException("runtime class-definition receipt is incomplete");
            }
            rawClassDigest = rawClassDigest.clone();
            definitionDigest = definitionDigest.clone();
        }

        @Override
        public byte[] rawClassDigest() {
            return rawClassDigest.clone();
        }

        @Override
        public byte[] definitionDigest() {
            return definitionDigest.clone();
        }
    }

    record MixinGeneratedSource(
            Path origin,
            String generatedInternalName,
            String sourceInternalName,
            byte[] rawClassDigest,
            String mixinInternalName,
            byte[] mixinClassDigest,
            String targetInternalName) {
        MixinGeneratedSource {
            rawClassDigest = rawClassDigest.clone();
            mixinClassDigest = mixinClassDigest.clone();
        }

        @Override
        public byte[] rawClassDigest() {
            return rawClassDigest.clone();
        }

        @Override
        public byte[] mixinClassDigest() {
            return mixinClassDigest.clone();
        }
    }

    record ClassReceipt(Path origin, byte[] rawClassDigest, byte[] definitionDigest,
            Set<String> modIds, boolean trustedRuntimeArtifact, boolean admissionTicketConsumed,
            WeakReference<ProtectionDomain> protectionDomain, String internalName,
            MixinGeneratedSource mixinGeneratedSource) {
        ClassReceipt {
            rawClassDigest = rawClassDigest.clone();
            definitionDigest = definitionDigest.clone();
            modIds = Set.copyOf(modIds);
        }

        @Override
        public byte[] rawClassDigest() {
            return rawClassDigest.clone();
        }

        @Override
        public byte[] definitionDigest() {
            return definitionDigest.clone();
        }
    }

    record RuntimeArtifactClassReceipt(
            Path origin, byte[] definitionDigest, ProtectionDomain protectionDomain, String internalName) {
        RuntimeArtifactClassReceipt {
            if (origin == null || definitionDigest == null || definitionDigest.length != 32
                    || protectionDomain == null || internalName == null) {
                throw new IllegalArgumentException("runtime artifact class receipt is incomplete");
            }
            definitionDigest = definitionDigest.clone();
        }

        @Override
        public byte[] definitionDigest() {
            return definitionDigest.clone();
        }
    }

    private record ParentClassDefinition(byte[] definitionDigest, WeakReference<ProtectionDomain> protectionDomain) {
        ParentClassDefinition {
            definitionDigest = definitionDigest.clone();
        }
    }

    private record GameTransformerSource(Path origin, byte[] rawClassDigest) {
        GameTransformerSource {
            rawClassDigest = rawClassDigest.clone();
        }

        @Override
        public byte[] rawClassDigest() {
            return rawClassDigest.clone();
        }
    }

    private record SourceIdentity(
            Path origin,
            byte[] rawClassDigest,
            String sourceInternalName,
            MixinGeneratedSource mixinGeneratedSource) {
        SourceIdentity {
            rawClassDigest = rawClassDigest.clone();
        }

        @Override
        public byte[] rawClassDigest() {
            return rawClassDigest.clone();
        }
    }

    private record PendingClassReceipt(
            Path sourceOrigin,
            byte[] rawClassDigest,
            byte[] preMixinClassDigest,
            byte[] definitionDigest,
            WeakReference<ClassLoader> loader,
            WeakReference<ProtectionDomain> protectionDomain,
            String internalName) {
        PendingClassReceipt {
            rawClassDigest = rawClassDigest.clone();
            preMixinClassDigest = preMixinClassDigest.clone();
            definitionDigest = definitionDigest.clone();
        }

        @Override
        public byte[] rawClassDigest() {
            return rawClassDigest.clone();
        }

        @Override
        public byte[] preMixinClassDigest() {
            return preMixinClassDigest.clone();
        }

        @Override
        public byte[] definitionDigest() {
            return definitionDigest.clone();
        }
    }

    private static final class ParentClassKey extends WeakReference<ClassLoader> {
        private final int loaderIdentityHash;
        private final String internalName;

        ParentClassKey(ClassLoader loader, String internalName, ReferenceQueue<ClassLoader> queue) {
            super(loader, queue);
            this.loaderIdentityHash = System.identityHashCode(loader);
            this.internalName = internalName;
        }

        @Override
        public int hashCode() {
            return 31 * loaderIdentityHash + internalName.hashCode();
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ParentClassKey key) || !internalName.equals(key.internalName)) return false;
            ClassLoader loader = get();
            return loader != null && loader == key.get();
        }
    }

    record Metrics(long rawSourceCaptureCount, long postMixinCaptureCount, long sourcePairCount) {}

    private static final class LoadFrame {
        final Object delegate;
        final ClassLoader loader;
        final String internalName;
        URL rawResource;
        byte[] rawClassDigest;
        byte[] preMixinClassDigest;
        byte[] definitionDigest;
        MixinGeneratedSource mixinGeneratedSource;
        boolean invalid;
        int invalidReason;
        boolean consumed;

        LoadFrame(Object delegate, ClassLoader loader, String internalName) {
            this.delegate = delegate;
            this.loader = loader;
            this.internalName = internalName;
        }
    }

    private static final class MixinExtrasGeneratedClassSource {
        final Path origin;
        final String internalName;
        final byte[] classGenUtilsDigest;
        final byte[] localRefClassGeneratorDigest;
        final byte[] generatedImplDummyDigest;
        final byte[] definitionDigest;
        boolean consumed;

        MixinExtrasGeneratedClassSource(
                Path origin,
                String internalName,
                byte[] classGenUtilsDigest,
                byte[] localRefClassGeneratorDigest,
                byte[] generatedImplDummyDigest,
                byte[] definitionDigest) {
            this.origin = origin;
            this.internalName = internalName;
            this.classGenUtilsDigest = classGenUtilsDigest.clone();
            this.localRefClassGeneratorDigest = localRefClassGeneratorDigest.clone();
            this.generatedImplDummyDigest = generatedImplDummyDigest.clone();
            this.definitionDigest = definitionDigest.clone();
        }
    }

    record MixinExtrasGeneratedClassCompletion(
            String internalName, String definitionSha256, boolean consumed) {}

    private final ThreadLocal<ArrayDeque<LoadFrame>> loadFrames = new ThreadLocal<>();
    private final ThreadLocal<MixinExtrasGeneratedClassSource> mixinExtrasGeneratedClassSources = new ThreadLocal<>();
    private final Map<Class<?>, ClassReceipt> classReceipts = Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<Class<?>, PendingClassReceipt> pendingClassReceipts =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<String, Integer> diagnosticKnotReceiptOutcomes = new HashMap<>();
    private final boolean diagnosticCaptureEnabled = Boolean.getBoolean(
            "rsfabric.definitionAdmission.captureDiagnostic");
    private final Map<String, GameTransformerSource> gameTransformerSources = new HashMap<>();
    private final Map<String, MixinGeneratedSource> pendingMixinGeneratedSources = new HashMap<>();
    private final ReferenceQueue<ClassLoader> parentClassLoaderQueue = new ReferenceQueue<>();
    private final Map<ParentClassKey, ParentClassDefinition> parentClassDefinitions = new HashMap<>();
    private final AtomicLong rawSourceCaptureCount = new AtomicLong();
    private final AtomicLong postMixinCaptureCount = new AtomicLong();
    private final AtomicLong sourcePairCount = new AtomicLong();
    private volatile int lastConsumeRejectionCode;
    private volatile int lastConsumeEvidenceFlags;
    private volatile int lastUnboundClassReceiptInternalNameHash;
    private volatile int lastUnboundClassReceiptReason;
    private volatile int lastReceiptLookupFailureReason;

    static void prepareForDefinitionAdmission() {
        new ClassReceipt(Path.of("."), new byte[32], new byte[32], Set.of(), false, false,
                new WeakReference<>(null), "warmup/Definition", null);
        new RuntimeArtifactClassReceipt(Path.of("."), new byte[32],
                new ProtectionDomain(null, null), "warmup/RuntimeArtifactDefinition");
        new ParentClassKey(ClassLoader.getSystemClassLoader(), "warmup/RuntimeArtifactDefinition", null);
        boundedDigest(new byte[] {0});
    }

    void captureParentClassDefinition(
            ClassLoader loader,
            String internalName,
            ProtectionDomain protectionDomain,
            byte[] exactClassBytes,
            RuntimeClassOriginSnapshot snapshot) {
        if (loader == null || protectionDomain == null
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(
                        internalName, RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes())) {
            return;
        }
        if (snapshot == null) {
            if (loader != ClassLoader.getSystemClassLoader()) return;
        } else if (loader != snapshot.parentClassLoader()) {
            return;
        }
        CodeSource codeSource = protectionDomain.getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null
                || !"file".equalsIgnoreCase(codeSource.getLocation().getProtocol())) return;
        byte[] digest = boundedDigest(exactClassBytes);
        if (digest == null) return;
        if (snapshot != null) {
            Path origin = snapshot.parentOriginForLocation(codeSource.getLocation());
            if (origin == null || !origin.equals(snapshot.uniqueParentClassOrigin(internalName))
                    || !snapshot.isParentRuntimeArtifact(origin)
                    || !snapshot.matchesParentClassDigest(origin, internalName, digest)) return;
        }
        synchronized (parentClassDefinitions) {
            ParentClassKey key = new ParentClassKey(loader, internalName, null);
            expungeClearedParentClassLoaders();
            if (!parentClassDefinitions.containsKey(key)
                    && parentClassDefinitions.size()
                            >= RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassEntries()) {
                return;
            }
            parentClassDefinitions.put(new ParentClassKey(loader, internalName, parentClassLoaderQueue),
                    new ParentClassDefinition(digest, new WeakReference<>(protectionDomain)));
        }
    }

    RuntimeArtifactClassReceipt runtimeArtifactReceiptForClass(
            Class<?> type, RuntimeClassOriginSnapshot snapshot) {
        if (type == null || snapshot == null
                || type.getClassLoader() != snapshot.parentClassLoader()) {
            return null;
        }
        String internalName = type.getName().replace('.', '/');
        ParentClassDefinition definition;
        synchronized (parentClassDefinitions) {
            expungeClearedParentClassLoaders();
            definition = parentClassDefinitions.get(new ParentClassKey(type.getClassLoader(), internalName, null));
        }
        ProtectionDomain protectionDomain = type.getProtectionDomain();
        if (definition == null || protectionDomain == null
                || definition.protectionDomain().get() != protectionDomain) {
            return null;
        }
        CodeSource codeSource = protectionDomain.getCodeSource();
        URL codeSourceLocation = codeSource == null ? null : codeSource.getLocation();
        Path codeSourceOrigin = snapshot.parentOriginForLocation(codeSourceLocation);
        Path uniqueOrigin = snapshot.uniqueParentClassOrigin(internalName);
        byte[] definitionDigest = definition.definitionDigest();
        if (codeSourceOrigin == null || !codeSourceOrigin.equals(uniqueOrigin)
                || !snapshot.isParentRuntimeArtifact(codeSourceOrigin)
                || !snapshot.matchesParentClassDigest(codeSourceOrigin, internalName, definitionDigest)) {
            return null;
        }
        return new RuntimeArtifactClassReceipt(
                codeSourceOrigin, definitionDigest, protectionDomain, internalName);
    }

    private void expungeClearedParentClassLoaders() {
        ParentClassKey cleared;
        while ((cleared = (ParentClassKey) parentClassLoaderQueue.poll()) != null) {
            parentClassDefinitions.remove(cleared);
        }
    }

    Object begin(Object delegate, ClassLoader loader, String binaryName) {
        String internalName = toInternalName(binaryName);
        if (delegate == null || loader == null || internalName == null) {
            throw new SecurityException("Knot class-load receipt has invalid identity fields");
        }
        ArrayDeque<LoadFrame> frames = loadFrames.get();
        if (frames == null) {
            frames = new ArrayDeque<>();
            loadFrames.set(frames);
        }
        if (frames.size() >= MAXIMUM_NESTED_LOADS) {
            throw new SecurityException("nested Knot class-load receipts exceeded their bound");
        }
        LoadFrame frame = new LoadFrame(delegate, loader, internalName);
        synchronized (pendingMixinGeneratedSources) {
            frame.mixinGeneratedSource = pendingMixinGeneratedSources.remove(internalName);
        }
        frames.push(frame);
        return frame;
    }

    void captureRaw(Object delegate, String resourceName, URL resource, byte[] bytes) {
        LoadFrame frame = currentFrame(delegate, resourceName, true);
        if (frame == null) return;
        if (frame.rawResource != null || frame.rawClassDigest != null) {
            invalidate(frame, 1);
            return;
        }
        if (resource == null && bytes == null) return;
        byte[] digest = boundedDigest(bytes);
        if (resource == null || digest == null || !resourceNamesClass(resource, frame.internalName)) {
            invalidate(frame, 2);
            return;
        }
        frame.rawResource = resource;
        frame.rawClassDigest = digest;
        rawSourceCaptureCount.incrementAndGet();
    }

    void capturePreMixinBytes(Object delegate, String binaryName, byte[] bytes) {
        LoadFrame frame = currentFrame(delegate, binaryName, false);
        if (frame == null) return;
        if (bytes == null) return;
        if (frame.preMixinClassDigest != null) {
            invalidate(frame, 10);
            return;
        }
        byte[] digest = boundedDigest(bytes);
        if (digest == null) {
            invalidate(frame, 11);
            return;
        }
        frame.preMixinClassDigest = digest;
    }

    void captureMixinGeneratedSource(
            String generatedInternalName,
            String sourceInternalName,
            String targetInternalName,
            String mixinInternalName,
            RuntimeClassOriginSnapshot snapshot) {
        MixinGeneratedSource source = pinnedMixinGeneratedSource(
                generatedInternalName, sourceInternalName, targetInternalName, mixinInternalName, snapshot);
        if (source == null) return;

        ArrayDeque<LoadFrame> frames = loadFrames.get();
        LoadFrame frame = frames == null ? null : frames.peek();
        if (frame != null && frame.internalName.equals(generatedInternalName)) {
            attachMixinGeneratedSource(frame, source);
            synchronized (pendingMixinGeneratedSources) {
                MixinGeneratedSource pending = pendingMixinGeneratedSources.remove(generatedInternalName);
                if (pending != null) attachMixinGeneratedSource(frame, pending);
            }
            return;
        }

        synchronized (pendingMixinGeneratedSources) {
            MixinGeneratedSource previous = pendingMixinGeneratedSources.get(generatedInternalName);
            if (previous != null && !sameMixinGeneratedSource(previous, source)) {
                throw new SecurityException("Mixin mapped one generated class name to different source classes");
            }
            if (previous == null && pendingMixinGeneratedSources.size()
                    >= RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassEntries()) {
                throw new SecurityException("pending Mixin generated-class receipts exceeded their snapshot bound");
            }
            pendingMixinGeneratedSources.putIfAbsent(generatedInternalName, source);
        }
    }

    void captureMixinExtrasGeneratedClass(
            String generatedInternalName, byte[] exactDefinitionBytes, RuntimeClassOriginSnapshot snapshot) {
        if (snapshot == null
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(
                        generatedInternalName, RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes())
                || !generatedInternalName.startsWith(MIXINEXTRAS_GENERATED_CLASS_PREFIX)
                || !generatedInternalName.endsWith("RefImpl")
                || exactDefinitionBytes == null || exactDefinitionBytes.length > MAXIMUM_CLASS_BYTES) {
            throw new SecurityException("MixinExtras generated-class receipt has invalid identity fields");
        }
        try {
            if (!generatedInternalName.equals(new ClassReader(exactDefinitionBytes).getClassName())) {
                throw new SecurityException("MixinExtras generated bytes do not declare their requested class name");
            }
        } catch (IllegalArgumentException malformedClass) {
            throw new SecurityException("MixinExtras generated class bytes are malformed", malformedClass);
        }

        Path origin = snapshot.uniqueClassOrigin(MIXINEXTRAS_CLASS_GEN_UTILS);
        if (origin == null || !origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR))
                || !origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_GENERATED_IMPL_DUMMY))
                || snapshot.modIdsForOrigin(origin).isEmpty()) {
            throw new SecurityException("MixinExtras generator classes do not have one unique Mod origin");
        }
        byte[] classGenUtilsDigest = snapshot.classDigest(origin, MIXINEXTRAS_CLASS_GEN_UTILS);
        byte[] localRefClassGeneratorDigest = snapshot.classDigest(origin, MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR);
        byte[] generatedImplDummyDigest = snapshot.classDigest(origin, MIXINEXTRAS_GENERATED_IMPL_DUMMY);
        if (classGenUtilsDigest == null || localRefClassGeneratorDigest == null || generatedImplDummyDigest == null
                || !MessageDigest.isEqual(PINNED_MIXINEXTRAS_CLASS_GEN_UTILS_SHA256, classGenUtilsDigest)
                || !MessageDigest.isEqual(
                        PINNED_MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR_SHA256, localRefClassGeneratorDigest)
                || !MessageDigest.isEqual(
                        PINNED_MIXINEXTRAS_GENERATED_IMPL_DUMMY_SHA256, generatedImplDummyDigest)) {
            throw new SecurityException("MixinExtras generator source differs from its reviewed 0.5.5 bytecode");
        }
        byte[] definitionDigest = boundedDigest(exactDefinitionBytes);
        if (definitionDigest == null || mixinExtrasGeneratedClassSources.get() != null) {
            throw new SecurityException("MixinExtras generated-class receipt was incomplete or already active");
        }
        mixinExtrasGeneratedClassSources.set(new MixinExtrasGeneratedClassSource(
                origin, generatedInternalName, classGenUtilsDigest,
                localRefClassGeneratorDigest, generatedImplDummyDigest, definitionDigest));
    }

    MixinExtrasGeneratedClassCompletion completeMixinExtrasGeneratedClass(boolean definitionAdmissionRequired) {
        MixinExtrasGeneratedClassSource source = mixinExtrasGeneratedClassSources.get();
        mixinExtrasGeneratedClassSources.remove();
        if (source == null || (definitionAdmissionRequired && !source.consumed)) {
            throw new SecurityException("MixinExtras generated-class definition did not consume its source receipt");
        }
        return new MixinExtrasGeneratedClassCompletion(
                source.internalName, HexFormat.of().formatHex(source.definitionDigest), source.consumed);
    }

    void abortMixinExtrasGeneratedClass() {
        mixinExtrasGeneratedClassSources.remove();
    }

    private static MixinGeneratedSource pinnedMixinGeneratedSource(
            String generatedInternalName,
            String sourceInternalName,
            String targetInternalName,
            String mixinInternalName,
            RuntimeClassOriginSnapshot snapshot) {
        long maximumNameBytes = RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes();
        if (snapshot == null
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(generatedInternalName, maximumNameBytes)
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(sourceInternalName, maximumNameBytes)
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(targetInternalName, maximumNameBytes)
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(mixinInternalName, maximumNameBytes)
                || !sourceInternalName.startsWith(mixinInternalName + "$")
                || !generatedInternalName.startsWith(targetInternalName + "$")) {
            return null;
        }
        Path origin = snapshot.uniqueClassOrigin(sourceInternalName);
        if (origin == null || !origin.equals(snapshot.uniqueClassOrigin(mixinInternalName))
                || snapshot.modIdsForOrigin(origin).isEmpty()) {
            return null;
        }
        byte[] sourceDigest = snapshot.classDigest(origin, sourceInternalName);
        byte[] mixinDigest = snapshot.classDigest(origin, mixinInternalName);
        if (sourceDigest == null || mixinDigest == null) return null;
        return new MixinGeneratedSource(
                origin, generatedInternalName, sourceInternalName, sourceDigest,
                mixinInternalName, mixinDigest, targetInternalName);
    }

    private static void attachMixinGeneratedSource(LoadFrame frame, MixinGeneratedSource source) {
        if (frame.mixinGeneratedSource != null && !sameMixinGeneratedSource(frame.mixinGeneratedSource, source)) {
            invalidate(frame, 13);
            return;
        }
        frame.mixinGeneratedSource = source;
    }

    private static boolean sameMixinGeneratedSource(MixinGeneratedSource left, MixinGeneratedSource right) {
        return left.origin().equals(right.origin())
                && left.generatedInternalName().equals(right.generatedInternalName())
                && left.sourceInternalName().equals(right.sourceInternalName())
                && MessageDigest.isEqual(left.rawClassDigest(), right.rawClassDigest())
                && left.mixinInternalName().equals(right.mixinInternalName())
                && MessageDigest.isEqual(left.mixinClassDigest(), right.mixinClassDigest())
                && left.targetInternalName().equals(right.targetInternalName());
    }

    private static boolean sameNullableMixinGeneratedSource(
            MixinGeneratedSource left, MixinGeneratedSource right) {
        return left == null ? right == null : right != null && sameMixinGeneratedSource(left, right);
    }

    void captureGameTransformerSource(Path origin, String binaryName, byte[] exactClassBytes) {
        String internalName = binaryName == null ? null : binaryName.replace('.', '/');
        if (!RuntimeClassOriginSnapshot.isValidInternalClassName(
                internalName, RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes())) {
            internalName = null;
        }
        Path normalizedOrigin = origin == null ? null : origin.toAbsolutePath().normalize();
        byte[] digest = boundedDigest(exactClassBytes);
        if (normalizedOrigin == null || internalName == null || digest == null) {
            throw new SecurityException("pinned GameTransformer class source is invalid");
        }
        synchronized (gameTransformerSources) {
            GameTransformerSource previous = gameTransformerSources.get(internalName);
            if (previous != null) {
                if (!previous.origin().equals(normalizedOrigin)
                        || !MessageDigest.isEqual(previous.rawClassDigest(), digest)) {
                    throw new SecurityException("GameTransformer observed conflicting sources for one class name");
                }
                return;
            }
            if (gameTransformerSources.size() >= RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassEntries()) {
                throw new SecurityException("GameTransformer source receipts exceeded their inventory bound");
            }
            gameTransformerSources.put(internalName, new GameTransformerSource(normalizedOrigin, digest));
        }
    }

    void captureDefinitionBytes(Object delegate, String binaryName, byte[] bytes) {
        LoadFrame frame = currentFrame(delegate, binaryName, false);
        if (frame == null) return;
        if (frame.definitionDigest != null) {
            invalidate(frame, 3);
            return;
        }
        byte[] digest = boundedDigest(bytes);
        if (digest == null) {
            invalidate(frame, 4);
            return;
        }
        frame.definitionDigest = digest;
        postMixinCaptureCount.incrementAndGet();
    }

    Receipt consume(
            ClassLoader definingLoader,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain,
            RuntimeClassOriginSnapshot snapshot) {
        MixinExtrasGeneratedClassSource generatedSource = mixinExtrasGeneratedClassSources.get();
        if (generatedSource != null) {
            return consumeMixinExtrasGeneratedClass(
                    generatedSource, definingLoader, internalName, exactClassBytes, protectionDomain, snapshot);
        }
        ArrayDeque<LoadFrame> frames = loadFrames.get();
        if (frames == null) return rejectConsume(CONSUME_REJECTION_NO_FRAME_STACK);
        LoadFrame frame = frames.peek();
        if (frame == null) return rejectConsume(CONSUME_REJECTION_NO_TOP_FRAME);
        if (frame.loader != definingLoader || !frame.internalName.equals(internalName)) {
            // Another loader can define a dependency synchronously while Knot's outer load frame
            // remains open. It must not borrow or invalidate that unrelated source receipt.
            return rejectConsume(CONSUME_REJECTION_IDENTITY_MISMATCH);
        }
        if (frame.consumed) return rejectConsume(CONSUME_REJECTION_REPLAYED);
        if (frame.invalid || frame.definitionDigest == null
                || (frame.preMixinClassDigest == null && frame.mixinGeneratedSource == null)
                || snapshot == null || snapshot.targetClassLoader() != definingLoader) {
            lastConsumeEvidenceFlags = (frame.invalid ? 1 : 0)
                    | (frame.rawResource != null ? 2 : 0)
                    | (frame.rawClassDigest != null ? 4 : 0)
                    | (frame.definitionDigest != null ? 8 : 0)
                    | (snapshot != null ? 16 : 0)
                    | (snapshot != null && snapshot.targetClassLoader() == definingLoader ? 32 : 0)
                    | (frame.preMixinClassDigest != null ? 64 : 0)
                    | (frame.mixinGeneratedSource != null ? 128 : 0)
                    | (frame.invalidReason << 8);
            invalidate(frame, 5);
            return rejectConsume(CONSUME_REJECTION_INCOMPLETE_EVIDENCE);
        }

        byte[] exactDigest = boundedDigest(exactClassBytes);
        if (exactDigest == null || !MessageDigest.isEqual(frame.definitionDigest, exactDigest)) {
            invalidate(frame, 6);
            return rejectConsume(CONSUME_REJECTION_DEFINITION_DIGEST);
        }

        SourceIdentity sourceIdentity = sourceIdentity(frame, snapshot);
        CodeSource codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        URL codeSourceLocation = codeSource == null ? null : codeSource.getLocation();
        Path definitionOrigin = snapshot.originForLocation(codeSourceLocation);
        if (sourceIdentity == null
                || !definitionOriginMatches(frame, sourceIdentity, protectionDomain, definitionOrigin, snapshot)) {
            invalidate(frame, 7);
            return rejectConsume(CONSUME_REJECTION_ORIGIN_OR_RAW_DIGEST);
        }

        frame.consumed = true;
        lastConsumeRejectionCode = CONSUME_REJECTION_NONE;
        return new Receipt(sourceIdentity.origin(), sourceIdentity.rawClassDigest(), frame.definitionDigest,
                sourceIdentity.sourceInternalName(), sourceIdentity.mixinGeneratedSource());
    }

    private Receipt consumeMixinExtrasGeneratedClass(
            MixinExtrasGeneratedClassSource source,
            ClassLoader definingLoader,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain,
            RuntimeClassOriginSnapshot snapshot) {
        if (snapshot == null || definingLoader != snapshot.targetClassLoader()
                || !source.internalName.equals(internalName)) {
            return rejectConsume(CONSUME_REJECTION_IDENTITY_MISMATCH);
        }
        if (source.consumed) return rejectConsume(CONSUME_REJECTION_REPLAYED);
        byte[] exactDigest = boundedDigest(exactClassBytes);
        CodeSource codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        URL location = codeSource == null ? null : codeSource.getLocation();
        Path definitionOrigin = snapshot.originForLocation(location);
        if (exactDigest == null || !MessageDigest.isEqual(source.definitionDigest, exactDigest)) {
            return rejectConsume(CONSUME_REJECTION_DEFINITION_DIGEST);
        }
        if (!source.origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_CLASS_GEN_UTILS))
                || !source.origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR))
                || !source.origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_GENERATED_IMPL_DUMMY))
                || snapshot.modIdsForOrigin(source.origin).isEmpty()
                || !snapshot.matchesClassDigest(
                        source.origin, MIXINEXTRAS_CLASS_GEN_UTILS, source.classGenUtilsDigest)
                || !snapshot.matchesClassDigest(source.origin, MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR,
                        source.localRefClassGeneratorDigest)
                || !snapshot.matchesClassDigest(source.origin, MIXINEXTRAS_GENERATED_IMPL_DUMMY,
                        source.generatedImplDummyDigest)
                || (location != null && !source.origin.equals(definitionOrigin))) {
            return rejectConsume(CONSUME_REJECTION_ORIGIN_OR_RAW_DIGEST);
        }
        source.consumed = true;
        lastConsumeRejectionCode = CONSUME_REJECTION_NONE;
        lastConsumeEvidenceFlags = 0;
        return new Receipt(source.origin, source.localRefClassGeneratorDigest,
                source.definitionDigest, MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR, null);
    }

    void verifyConsumedMixinExtrasGeneratedClass(
            ClassLoader definingLoader,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain,
            RuntimeClassOriginSnapshot snapshot) {
        MixinExtrasGeneratedClassSource source = mixinExtrasGeneratedClassSources.get();
        if (source == null || !source.consumed) {
            throw new SecurityException("MixinExtras generated-class source receipt was not consumed");
        }
        if (snapshot == null || definingLoader != snapshot.targetClassLoader()
                || !source.internalName.equals(internalName)) {
            throw new SecurityException("consumed MixinExtras generated-class receipt identity changed");
        }
        byte[] exactDigest = boundedDigest(exactClassBytes);
        CodeSource codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        URL location = codeSource == null ? null : codeSource.getLocation();
        Path definitionOrigin = snapshot.originForLocation(location);
        if (exactDigest == null || !MessageDigest.isEqual(source.definitionDigest, exactDigest)) {
            throw new SecurityException("consumed MixinExtras generated-class bytes changed");
        }
        if (!source.origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_CLASS_GEN_UTILS))
                || !source.origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR))
                || !source.origin.equals(snapshot.uniqueClassOrigin(MIXINEXTRAS_GENERATED_IMPL_DUMMY))
                || snapshot.modIdsForOrigin(source.origin).isEmpty()
                || !snapshot.matchesClassDigest(
                        source.origin, MIXINEXTRAS_CLASS_GEN_UTILS, source.classGenUtilsDigest)
                || !snapshot.matchesClassDigest(source.origin, MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR,
                        source.localRefClassGeneratorDigest)
                || !snapshot.matchesClassDigest(source.origin, MIXINEXTRAS_GENERATED_IMPL_DUMMY,
                        source.generatedImplDummyDigest)
                || (location != null && !source.origin.equals(definitionOrigin))) {
            throw new SecurityException("consumed MixinExtras generated-class origin changed");
        }
    }

    void consumeOrVerifyMixinExtrasGeneratedClassDefinition(
            ClassLoader definingLoader,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain,
            RuntimeClassOriginSnapshot snapshot) {
        MixinExtrasGeneratedClassSource source = mixinExtrasGeneratedClassSources.get();
        if (source != null && source.consumed) {
            verifyConsumedMixinExtrasGeneratedClass(
                    definingLoader, internalName, exactClassBytes, protectionDomain, snapshot);
            return;
        }

        Receipt receipt = consume(definingLoader, internalName, exactClassBytes, protectionDomain, snapshot);
        if (receipt == null
                || !MIXINEXTRAS_LOCAL_REF_CLASS_GENERATOR.equals(receipt.sourceInternalName())
                || receipt.mixinGeneratedSource() != null) {
            throw new SecurityException(
                    "MixinExtras generated-class definition did not consume its exact generator source receipt");
        }
        verifyConsumedMixinExtrasGeneratedClass(
                definingLoader, internalName, exactClassBytes, protectionDomain, snapshot);
    }

    private SourceIdentity sourceIdentity(LoadFrame frame, RuntimeClassOriginSnapshot snapshot) {
        SourceIdentity captured = capturedSourceIdentity(frame);
        if (captured == null) return null;
        Path uniqueOrigin = snapshot.uniqueClassOrigin(captured.sourceInternalName());
        if (!captured.origin().equals(uniqueOrigin)
                || !snapshot.matchesClassDigest(
                        uniqueOrigin, captured.sourceInternalName(), captured.rawClassDigest())) {
            return null;
        }
        if (captured.mixinGeneratedSource() != null
                && !validMixinGeneratedSource(frame, captured.mixinGeneratedSource(), snapshot)) return null;
        return captured;
    }

    private SourceIdentity capturedSourceIdentity(LoadFrame frame) {
        if (frame.rawResource != null && frame.rawClassDigest != null) {
            URL originLocation = classResourceOrigin(frame.rawResource, frame.internalName);
            Path origin = pathForFileLocation(originLocation);
            if (origin == null) return null;
            return new SourceIdentity(origin, frame.rawClassDigest, frame.internalName, null);
        }
        if (frame.rawResource != null || frame.rawClassDigest != null) {
            return null;
        }
        if (frame.mixinGeneratedSource != null) {
            MixinGeneratedSource source = frame.mixinGeneratedSource;
            if (!source.generatedInternalName().equals(frame.internalName)) return null;
            return new SourceIdentity(source.origin(), source.rawClassDigest(),
                    source.sourceInternalName(), source);
        }
        if (frame.preMixinClassDigest == null) return null;
        GameTransformerSource source;
        synchronized (gameTransformerSources) {
            source = gameTransformerSources.get(frame.internalName);
        }
        if (source == null) return null;
        return new SourceIdentity(source.origin(), source.rawClassDigest(), frame.internalName, null);
    }

    private static boolean validMixinGeneratedSource(
            LoadFrame frame, MixinGeneratedSource source, RuntimeClassOriginSnapshot snapshot) {
        if (!frame.internalName.equals(source.generatedInternalName())
                || !source.sourceInternalName().startsWith(source.mixinInternalName() + "$")
                || !source.generatedInternalName().startsWith(source.targetInternalName() + "$")) {
            return false;
        }
        Path sourceOrigin = snapshot.uniqueClassOrigin(source.sourceInternalName());
        Path mixinOrigin = snapshot.uniqueClassOrigin(source.mixinInternalName());
        return source.origin().equals(sourceOrigin)
                && source.origin().equals(mixinOrigin)
                && !snapshot.modIdsForOrigin(source.origin()).isEmpty()
                && snapshot.matchesClassDigest(source.origin(), source.sourceInternalName(), source.rawClassDigest())
                && snapshot.matchesClassDigest(source.origin(), source.mixinInternalName(), source.mixinClassDigest());
    }

    private static boolean definitionOriginMatches(
            LoadFrame frame,
            SourceIdentity source,
            ProtectionDomain protectionDomain,
            Path definitionOrigin,
            RuntimeClassOriginSnapshot snapshot) {
        if (source.mixinGeneratedSource() == null) {
            return source.origin().equals(definitionOrigin)
                    && source.origin().equals(snapshot.uniqueClassOrigin(frame.internalName));
        }
        CodeSource codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null) return true;
        Path uniqueGeneratedOrigin = snapshot.uniqueClassOrigin(frame.internalName);
        if (uniqueGeneratedOrigin != null) return uniqueGeneratedOrigin.equals(definitionOrigin);
        Path targetOrigin = snapshot.uniqueClassOrigin(source.mixinGeneratedSource().targetInternalName());
        return definitionOrigin != null
                && (definitionOrigin.equals(targetOrigin) || definitionOrigin.equals(source.origin()));
    }

    private static Path pathForFileLocation(URL location) {
        if (location == null || !"file".equalsIgnoreCase(location.getProtocol())) return null;
        try {
            return Path.of(location.toURI()).toAbsolutePath().normalize();
        } catch (Exception invalidLocation) {
            return null;
        }
    }

    private Receipt rejectConsume(int reason) {
        lastConsumeRejectionCode = reason;
        return null;
    }

    int lastConsumeRejectionCode() {
        return lastConsumeRejectionCode;
    }

    int lastConsumeEvidenceFlags() {
        return lastConsumeEvidenceFlags;
    }

    int lastUnboundClassReceiptInternalNameHash() {
        return lastUnboundClassReceiptInternalNameHash;
    }

    int lastUnboundClassReceiptReason() {
        return lastUnboundClassReceiptReason;
    }

    void finish(Object token) {
        finish(token, null, null);
    }

    void finish(Object token, Class<?> definedClass, RuntimeClassOriginSnapshot snapshot) {
        LoadFrame frame = pop(token);
        if (frame.consumed && frame.invalid) {
            throw new SecurityException("a consumed Knot definition source receipt was invalidated");
        }
        boolean hasCompleteSourceObservation = !frame.invalid && frame.definitionDigest != null
                && (frame.preMixinClassDigest != null || frame.mixinGeneratedSource != null)
                && hasCapturedSource(frame);
        boolean returnedTargetClass = definedClass != null && definedClass.getClassLoader() == frame.loader
                && frame.internalName.equals(definedClass.getName().replace('.', '/'));
        if (definedClass != null && snapshot == null) {
            if (returnedTargetClass && hasCompleteSourceObservation) {
                SourceIdentity source = capturedSourceIdentity(frame);
                if (source != null) {
                    bindPendingClassReceipt(definedClass, frame, source);
                    recordDiagnosticKnotReceiptOutcome(frame, 1);
                } else {
                    lastUnboundClassReceiptInternalNameHash = frame.internalName.hashCode();
                    lastUnboundClassReceiptReason = 1;
                    recordDiagnosticKnotReceiptOutcome(frame, 3);
                }
            } else if (frame.consumed) {
                invalidate(frame, 12);
                throw new SecurityException("Knot definition receipt completed without its published origin snapshot");
            } else if (returnedTargetClass) {
                recordDiagnosticKnotReceiptOutcome(frame, 3);
            }
        } else if ((frame.consumed || hasCompleteSourceObservation) && definedClass != null && snapshot != null) {
            boolean exactClassIdentity = returnedTargetClass && snapshot.targetClassLoader() == frame.loader;
            SourceIdentity sourceIdentity = exactClassIdentity ? sourceIdentity(frame, snapshot) : null;
            Path rawOrigin = sourceIdentity == null ? null : sourceIdentity.origin();
            ProtectionDomain protectionDomain = exactClassIdentity ? definedClass.getProtectionDomain() : null;
            CodeSource codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
            Path definitionOrigin = codeSource == null ? null : snapshot.originForLocation(codeSource.getLocation());
            boolean exactPinnedSource = rawOrigin != null
                    && rawOrigin.equals(snapshot.uniqueClassOrigin(sourceIdentity.sourceInternalName()))
                    && snapshot.matchesClassDigest(
                            rawOrigin, sourceIdentity.sourceInternalName(), sourceIdentity.rawClassDigest())
                    && definitionOriginMatches(frame, sourceIdentity, protectionDomain, definitionOrigin, snapshot)
                    && (!snapshot.modIdsForOrigin(rawOrigin).isEmpty()
                            || snapshot.runtimeArtifactForOrigin(rawOrigin) != null);
            if (exactClassIdentity && exactPinnedSource) {
                ClassReceipt receipt = new ClassReceipt(
                        rawOrigin,
                        sourceIdentity.rawClassDigest(),
                        frame.definitionDigest,
                        snapshot.modIdsForOrigin(rawOrigin),
                        snapshot.runtimeArtifactForOrigin(rawOrigin) != null,
                        frame.consumed,
                        new WeakReference<>(protectionDomain),
                        frame.internalName,
                        sourceIdentity.mixinGeneratedSource());
                bindClassReceipt(definedClass, receipt);
                recordDiagnosticKnotReceiptOutcome(frame, 2);
            } else {
                if (exactClassIdentity) {
                    lastUnboundClassReceiptInternalNameHash = frame.internalName.hashCode();
                    lastUnboundClassReceiptReason = sourceIdentity == null ? 1
                            : rawOrigin == null ? 2
                            : !definitionOriginMatches(
                                    frame, sourceIdentity, protectionDomain, definitionOrigin, snapshot) ? 3
                            : !rawOrigin.equals(snapshot.uniqueClassOrigin(sourceIdentity.sourceInternalName())) ? 4
                            : !snapshot.matchesClassDigest(
                                    rawOrigin, sourceIdentity.sourceInternalName(), sourceIdentity.rawClassDigest()) ? 5
                            : 6;
                    recordDiagnosticKnotReceiptOutcome(frame, 4);
                }
                if (frame.consumed) {
                    invalidate(frame, 8);
                    throw new SecurityException("Knot definition receipt did not bind to its pinned Class identity");
                }
            }
        } else if (frame.consumed) {
            invalidate(frame, 12);
            throw new SecurityException("Knot definition receipt completed without its returned Class identity");
        }
        if (!frame.invalid && frame.definitionDigest != null
                && (frame.preMixinClassDigest != null || frame.mixinGeneratedSource != null)
                && (snapshot == null ? hasCapturedSource(frame) : sourceIdentity(frame, snapshot) != null)) {
            sourcePairCount.incrementAndGet();
        }
    }

    private void bindPendingClassReceipt(Class<?> definedClass, LoadFrame frame, SourceIdentity source) {
        ProtectionDomain protectionDomain = definedClass.getProtectionDomain();
        if (protectionDomain == null) return;
        PendingClassReceipt pending = new PendingClassReceipt(
                source.origin(),
                source.rawClassDigest(),
                frame.preMixinClassDigest,
                frame.definitionDigest,
                new WeakReference<>(frame.loader),
                new WeakReference<>(protectionDomain),
                frame.internalName);
        synchronized (pendingClassReceipts) {
            PendingClassReceipt previous = pendingClassReceipts.get(definedClass);
            if (previous != null && (!previous.sourceOrigin().equals(pending.sourceOrigin())
                    || !MessageDigest.isEqual(previous.rawClassDigest(), pending.rawClassDigest())
                    || !MessageDigest.isEqual(previous.definitionDigest(), pending.definitionDigest())
                    || previous.protectionDomain().get() != pending.protectionDomain().get())) {
                throw new SecurityException("a pending Knot Class receipt was rebound to different source evidence");
            }
            if (previous == null && pendingClassReceipts.size()
                    >= RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassEntries()) {
                throw new SecurityException("pending Knot Class receipts exceeded their snapshot bound");
            }
            pendingClassReceipts.putIfAbsent(definedClass, pending);
        }
    }

    private void recordDiagnosticKnotReceiptOutcome(String internalName, int outcome) {
        if (!diagnosticCaptureEnabled || internalName == null) return;
        synchronized (diagnosticKnotReceiptOutcomes) {
            if (!diagnosticKnotReceiptOutcomes.containsKey(internalName)
                    && diagnosticKnotReceiptOutcomes.size()
                            >= RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassEntries()) {
                return;
            }
            diagnosticKnotReceiptOutcomes.put(internalName, outcome);
        }
    }

    private void recordDiagnosticKnotReceiptOutcome(LoadFrame frame, int status) {
        if (!diagnosticCaptureEnabled) return;
        int flags = (frame.invalid ? 1 : 0)
                | (frame.rawResource != null ? 2 : 0)
                | (frame.rawClassDigest != null ? 4 : 0)
                | (frame.preMixinClassDigest != null ? 8 : 0)
                | (frame.definitionDigest != null ? 16 : 0)
                | (hasCapturedSource(frame) ? 32 : 0)
                | (frame.mixinGeneratedSource != null ? 64 : 0)
                | (frame.invalidReason << 8);
        recordDiagnosticKnotReceiptOutcome(frame.internalName, (status << 24) | flags);
    }

    private boolean hasCapturedSource(LoadFrame frame) {
        if (frame.rawResource != null && frame.rawClassDigest != null) return true;
        if (frame.rawResource != null || frame.rawClassDigest != null) return false;
        if (frame.mixinGeneratedSource != null) return true;
        synchronized (gameTransformerSources) {
            return gameTransformerSources.containsKey(frame.internalName);
        }
    }

    private void bindClassReceipt(Class<?> definedClass, ClassReceipt receipt) {
        synchronized (classReceipts) {
            ClassReceipt previous = classReceipts.putIfAbsent(definedClass, receipt);
            if (previous != null && (!previous.origin().equals(receipt.origin())
                    || !java.security.MessageDigest.isEqual(
                            previous.rawClassDigest(), receipt.rawClassDigest())
                    || !java.security.MessageDigest.isEqual(
                            previous.definitionDigest(), receipt.definitionDigest())
                    || !previous.modIds().equals(receipt.modIds())
                    || previous.trustedRuntimeArtifact() != receipt.trustedRuntimeArtifact()
                    || !sameNullableMixinGeneratedSource(
                            previous.mixinGeneratedSource(), receipt.mixinGeneratedSource())
                    || previous.protectionDomain().get() != receipt.protectionDomain().get())) {
                throw new SecurityException("a loaded Class identity was rebound to a different source receipt");
            }
            if (previous != null && receipt.admissionTicketConsumed() && !previous.admissionTicketConsumed()) {
                classReceipts.put(definedClass, new ClassReceipt(
                        previous.origin(),
                        previous.rawClassDigest(),
                        previous.definitionDigest(),
                        previous.modIds(),
                        previous.trustedRuntimeArtifact(),
                        true,
                        previous.protectionDomain(),
                        previous.internalName(),
                        previous.mixinGeneratedSource()));
            }
        }
    }

    ClassReceipt receiptForClass(Class<?> type) {
        if (type == null) return null;
        synchronized (classReceipts) {
            return classReceipts.get(type);
        }
    }

    ClassReceipt receiptForClass(Class<?> type, RuntimeClassOriginSnapshot snapshot) {
        ClassReceipt verified = receiptForClass(type);
        if (verified != null || type == null || snapshot == null) return verified;
        PendingClassReceipt pending;
        synchronized (pendingClassReceipts) {
            pending = pendingClassReceipts.get(type);
        }
        if (pending == null) {
            lastReceiptLookupFailureReason = 1;
            return null;
        }
        ClassLoader loader = pending.loader().get();
        ProtectionDomain protectionDomain = pending.protectionDomain().get();
        String internalName = type.getName().replace('.', '/');
        Path uniqueOrigin = snapshot.uniqueClassOrigin(internalName);
        CodeSource codeSource = type.getProtectionDomain() == null
                ? null
                : type.getProtectionDomain().getCodeSource();
        Path codeSourceOrigin = codeSource == null
                ? null
                : snapshot.originForLocation(codeSource.getLocation());
        if (loader != snapshot.targetClassLoader() || type.getClassLoader() != loader
                || pending.internalName() == null || !pending.internalName().equals(internalName)
                || protectionDomain == null || type.getProtectionDomain() != protectionDomain
                || uniqueOrigin == null || !uniqueOrigin.equals(pending.sourceOrigin())
                || !uniqueOrigin.equals(codeSourceOrigin)
                || !snapshot.matchesClassDigest(uniqueOrigin, internalName, pending.rawClassDigest())) {
            lastReceiptLookupFailureReason = loader != snapshot.targetClassLoader()
                    || type.getClassLoader() != loader ? 2
                    : protectionDomain == null || type.getProtectionDomain() != protectionDomain ? 3
                    : uniqueOrigin == null ? 4
                    : !uniqueOrigin.equals(pending.sourceOrigin()) ? 5
                    : !uniqueOrigin.equals(codeSourceOrigin) ? 6
                    : 7;
            lastUnboundClassReceiptInternalNameHash = internalName.hashCode();
            lastUnboundClassReceiptReason = uniqueOrigin == null ? 7
                    : !uniqueOrigin.equals(pending.sourceOrigin()) ? 8
                    : !uniqueOrigin.equals(codeSourceOrigin) ? 9
                    : 10;
            return null;
        }
        Set<String> modIds = snapshot.modIdsForOrigin(uniqueOrigin);
        boolean runtimeArtifact = snapshot.runtimeArtifactForOrigin(uniqueOrigin) != null;
        if (modIds.isEmpty() && !runtimeArtifact) {
            lastReceiptLookupFailureReason = 8;
            lastUnboundClassReceiptInternalNameHash = internalName.hashCode();
            lastUnboundClassReceiptReason = 11;
            return null;
        }
        ClassReceipt receipt = new ClassReceipt(
                uniqueOrigin,
                pending.rawClassDigest(),
                pending.definitionDigest(),
                modIds,
                runtimeArtifact,
                false,
                new WeakReference<>(protectionDomain),
                internalName,
                null);
        bindClassReceipt(type, receipt);
        synchronized (pendingClassReceipts) {
            pendingClassReceipts.remove(type);
        }
        lastReceiptLookupFailureReason = 0;
        recordDiagnosticKnotReceiptOutcome(internalName, 1);
        return receiptForClass(type);
    }

    int lastReceiptLookupFailureReason() {
        return lastReceiptLookupFailureReason;
    }

    int diagnosticKnotReceiptOutcome(String internalName) {
        if (!diagnosticCaptureEnabled || internalName == null) return 0;
        synchronized (diagnosticKnotReceiptOutcomes) {
            return diagnosticKnotReceiptOutcomes.getOrDefault(internalName, 0);
        }
    }

    void abort(Object token) {
        pop(token);
    }

    Metrics metrics() {
        return new Metrics(
                rawSourceCaptureCount.get(), postMixinCaptureCount.get(), sourcePairCount.get());
    }

    private LoadFrame currentFrame(Object delegate, String name, boolean classResourceName) {
        ArrayDeque<LoadFrame> frames = loadFrames.get();
        if (frames == null) return null;
        LoadFrame frame = frames.peek();
        if (frame == null) return null;
        String internalName = classResourceName ? fromClassResourceName(name) : toInternalName(name);
        if (frame.delegate != delegate || internalName == null || !frame.internalName.equals(internalName)) {
            return null;
        }
        return frame;
    }

    private static void invalidate(LoadFrame frame, int reason) {
        if (!frame.invalid) frame.invalidReason = reason;
        frame.invalid = true;
    }

    private LoadFrame pop(Object token) {
        ArrayDeque<LoadFrame> frames = loadFrames.get();
        if (frames == null || frames.peek() != token) {
            throw new SecurityException("Knot class-load receipts were not properly nested");
        }
        LoadFrame frame = frames.pop();
        if (frames.isEmpty()) loadFrames.remove();
        return frame;
    }

    private static String toInternalName(String binaryName) {
        if (binaryName == null || binaryName.isBlank() || binaryName.length() > 4096
                || binaryName.indexOf('/') >= 0 || binaryName.indexOf('[') >= 0
                || binaryName.indexOf(';') >= 0 || binaryName.startsWith(".")
                || binaryName.endsWith(".") || binaryName.contains("..")) {
            return null;
        }
        return binaryName.replace('.', '/');
    }

    private static String fromClassResourceName(String resourceName) {
        if (resourceName == null || !resourceName.endsWith(CLASS_SUFFIX)) return null;
        String internalName = resourceName.substring(0, resourceName.length() - CLASS_SUFFIX.length());
        if (internalName.isBlank() || internalName.length() > 4096 || internalName.startsWith("/")
                || internalName.endsWith("/") || internalName.contains("//")
                || internalName.indexOf('.') >= 0 || internalName.indexOf('\\') >= 0) {
            return null;
        }
        return internalName;
    }

    private static byte[] boundedDigest(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAXIMUM_CLASS_BYTES) return null;
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
    }

    private static boolean resourceNamesClass(URL resource, String internalName) {
        try {
            String expectedEntry = RuntimeClassOriginSnapshot.classEntryName(internalName);
            String external = resource.toExternalForm();
            int separator = external.indexOf("!/");
            if (resource.getProtocol().equalsIgnoreCase("jar")) {
                return separator > 4
                        && resourceEntryNamesClass(external.substring(separator + 2), internalName);
            }
            return resource.getProtocol().equalsIgnoreCase("file")
                    && Path.of(resource.toURI()).normalize().endsWith(Path.of(expectedEntry));
        } catch (Exception invalidResource) {
            return false;
        }
    }

    private static URL classResourceOrigin(URL resource, String internalName) {
        try {
            String external = resource.toExternalForm();
            int separator = external.indexOf("!/");
            if (external.startsWith("jar:") && separator > 4) {
                String entryName = external.substring(separator + 2);
                if (!resourceEntryNamesClass(entryName, internalName)) return null;
                return new URL(external.substring(4, separator));
            }
            if (!"file".equalsIgnoreCase(resource.getProtocol())) return null;
            URI uri = resource.toURI();
            Path resourcePath = Path.of(uri).toAbsolutePath().normalize();
            Path classSuffix = Path.of(RuntimeClassOriginSnapshot.classEntryName(internalName));
            if (!resourcePath.endsWith(classSuffix)) return null;
            Path origin = resourcePath;
            for (int index = 0; index < classSuffix.getNameCount(); index++) origin = origin.getParent();
            return origin == null ? null : origin.toUri().toURL();
        } catch (Exception invalidResource) {
            return null;
        }
    }

    private static boolean resourceEntryNamesClass(String entryName, String internalName) {
        String expectedEntry = RuntimeClassOriginSnapshot.classEntryName(internalName);
        if (entryName.equals(expectedEntry)) return true;
        String versionPrefix = "META-INF/versions/";
        if (!entryName.startsWith(versionPrefix)) return false;
        int versionEnd = entryName.indexOf('/', versionPrefix.length());
        if (versionEnd < 0 || !entryName.substring(versionEnd + 1).equals(expectedEntry)) return false;
        try {
            return Integer.parseInt(entryName.substring(versionPrefix.length(), versionEnd)) >= 9;
        } catch (NumberFormatException invalidVersionPath) {
            return false;
        }
    }
}
