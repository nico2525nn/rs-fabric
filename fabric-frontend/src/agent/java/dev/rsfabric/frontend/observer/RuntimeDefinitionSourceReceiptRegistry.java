package dev.rsfabric.frontend.observer;

import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProtectionDomain;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Observes the raw and post-Mixin source bytes returned by the pinned Knot class loader.
 * This registry does not authorize class definitions; it only checks whether a later definition
 * request in the same thread would match the captured source evidence. The registry is deliberately
 * thread-local so nested class loads cannot borrow another load's evidence.
 */
final class RuntimeDefinitionSourceReceiptRegistry {
    private static final int MAXIMUM_NESTED_LOADS = 64;
    private static final int MAXIMUM_CLASS_BYTES = 16 * 1024 * 1024;
    private static final String CLASS_SUFFIX = ".class";

    record Receipt(Path origin, byte[] rawClassDigest, byte[] definitionDigest) {
        Receipt {
            if (origin == null || rawClassDigest == null || rawClassDigest.length != 32
                    || definitionDigest == null || definitionDigest.length != 32) {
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

    record Metrics(long rawSourceCaptureCount, long postMixinCaptureCount, long sourcePairCount) {}

    private static final class LoadFrame {
        final Object delegate;
        final ClassLoader loader;
        final String internalName;
        URL rawResource;
        byte[] rawClassDigest;
        byte[] definitionDigest;
        boolean invalid;
        boolean consumed;

        LoadFrame(Object delegate, ClassLoader loader, String internalName) {
            this.delegate = delegate;
            this.loader = loader;
            this.internalName = internalName;
        }
    }

    private final ThreadLocal<ArrayDeque<LoadFrame>> loadFrames = new ThreadLocal<>();
    private final AtomicLong rawSourceCaptureCount = new AtomicLong();
    private final AtomicLong postMixinCaptureCount = new AtomicLong();
    private final AtomicLong sourcePairCount = new AtomicLong();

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
        frames.push(frame);
        return frame;
    }

    void captureRaw(Object delegate, String resourceName, URL resource, byte[] bytes) {
        LoadFrame frame = currentFrame(delegate, resourceName, true);
        if (frame == null) return;
        if (frame.rawResource != null || frame.rawClassDigest != null) {
            frame.invalid = true;
            return;
        }
        byte[] digest = boundedDigest(bytes);
        if (resource == null || digest == null || !resourceNamesClass(resource, frame.internalName)) {
            frame.invalid = true;
            return;
        }
        frame.rawResource = resource;
        frame.rawClassDigest = digest;
        rawSourceCaptureCount.incrementAndGet();
    }

    void captureDefinitionBytes(Object delegate, String binaryName, byte[] bytes) {
        LoadFrame frame = currentFrame(delegate, binaryName, false);
        if (frame == null) return;
        if (frame.definitionDigest != null) {
            frame.invalid = true;
            return;
        }
        byte[] digest = boundedDigest(bytes);
        if (digest == null) {
            frame.invalid = true;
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
        ArrayDeque<LoadFrame> frames = loadFrames.get();
        if (frames == null) return null;
        LoadFrame frame = frames.peek();
        if (frame == null) return null;
        if (frame.loader != definingLoader || !frame.internalName.equals(internalName)) {
            // Another loader can define a dependency synchronously while Knot's outer load frame
            // remains open. It must not borrow or invalidate that unrelated source receipt.
            return null;
        }
        if (frame.invalid || frame.consumed || frame.rawResource == null
                || frame.rawClassDigest == null || frame.definitionDigest == null
                || snapshot == null || snapshot.targetClassLoader() != definingLoader) {
            frame.invalid = true;
            return null;
        }

        byte[] exactDigest = boundedDigest(exactClassBytes);
        if (exactDigest == null || !MessageDigest.isEqual(frame.definitionDigest, exactDigest)) {
            frame.invalid = true;
            return null;
        }

        Path rawOrigin = snapshot.originForLocation(classResourceOrigin(frame.rawResource, frame.internalName));
        CodeSource codeSource = protectionDomain == null ? null : protectionDomain.getCodeSource();
        URL codeSourceLocation = codeSource == null ? null : codeSource.getLocation();
        Path definitionOrigin = snapshot.originForLocation(codeSourceLocation);
        if (rawOrigin == null || !rawOrigin.equals(definitionOrigin)
                || !rawOrigin.equals(snapshot.uniqueClassOrigin(frame.internalName))
                || !snapshot.matchesClassDigest(rawOrigin, frame.internalName, frame.rawClassDigest)) {
            frame.invalid = true;
            return null;
        }

        frame.consumed = true;
        return new Receipt(rawOrigin, frame.rawClassDigest, frame.definitionDigest);
    }

    void finish(Object token) {
        LoadFrame frame = pop(token);
        if (!frame.invalid && frame.rawClassDigest != null && frame.definitionDigest != null) {
            sourcePairCount.incrementAndGet();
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
            frame.invalid = true;
            return null;
        }
        return frame;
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
                return separator > 4 && external.substring(separator + 2).equals(expectedEntry);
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
                if (!entryName.equals(RuntimeClassOriginSnapshot.classEntryName(internalName))) return null;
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
}
