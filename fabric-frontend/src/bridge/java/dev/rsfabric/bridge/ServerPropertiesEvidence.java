package dev.rsfabric.bridge;

import static dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability.EFFECTIVE_PROPERTIES;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.io.StringReader;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Authenticated-v2 bridge for the effective-properties readiness provider. */
public final class ServerPropertiesEvidence {
    private static final String SERVER_PROPERTIES_LOADER_CLASS =
            "net.minecraft.server.dedicated.ServerPropertiesLoader";
    private static final String SERVER_PROPERTIES_HANDLER_CLASS =
            "net.minecraft.server.dedicated.ServerPropertiesHandler";
    private static final String ABSTRACT_PROPERTIES_HANDLER_CLASS =
            "net.minecraft.server.dedicated.AbstractPropertiesHandler";
    private static final String MINECRAFT_MAIN_CLASS = "net.minecraft.server.Main";
    private static final StackWalker SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final AtomicReference<ClassLoader> SERVER_PROPERTIES_EVIDENCE_KNOT_LOADER =
            new AtomicReference<>();
    private static final AtomicReference<ClassLoader> SERVER_PROPERTIES_EVIDENCE_MAIN_LOADER =
            new AtomicReference<>();
    private static final AtomicReference<RawServerPropertiesInput> SERVER_PROPERTIES_EVIDENCE_INPUT =
            new AtomicReference<>();
    private static final AtomicBoolean SERVER_PROPERTIES_EVIDENCE_INPUT_VERIFIED = new AtomicBoolean();
    private static final AtomicInteger SERVER_PROPERTIES_EVIDENCE_STATE = new AtomicInteger();
    private static final AtomicReference<FullJavaReadinessProtocol.EffectivePropertiesEvidenceProvider>
            EFFECTIVE_PROPERTIES_PROVIDER = new AtomicReference<>();
    private static native void verifyAuthorizedServerPropertiesInput(String rawInputSha256);

    /** Connects the manifest-verified provider without making the bridge depend on the observer agent. */
    public static void registerEffectivePropertiesProvider(
            FullJavaReadinessProtocol.EffectivePropertiesEvidenceProvider provider) {
        requireReadinessProviderRegistrationCaller();
        if (provider == null || provider.capability() != EFFECTIVE_PROPERTIES
                || !EFFECTIVE_PROPERTIES_PROVIDER.compareAndSet(null, provider)) {
            throw new IllegalStateException("effective-properties provider is absent, mismatched, or duplicated");
        }
    }

    private static void requireReadinessProviderRegistrationCaller() {
        StackWalker.StackFrame caller = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !"dev.rsfabric.frontend.observer.PostMixinObserverAgent".equals(caller.getClassName())
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"initializeReadinessProviders".equals(caller.getMethodName())
                || !"()V".equals(caller.getDescriptor())) {
            throw new SecurityException("effective-properties provider registration came from an untrusted caller");
        }
    }

    /** JNI calls this only to prove that its private native method came through this wrapper. */
    private static void requireAuthenticatedNativeCallback(
            String nativeMethodName,
            String nativeMethodDescriptor,
            String wrapperMethodName,
            String wrapperMethodDescriptor) {
        List<StackWalker.StackFrame> frames = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                stream -> stream.limit(3).toList());
        if (frames.size() != 3
                || frames.get(1).getDeclaringClass() != ServerPropertiesEvidence.class
                || !nativeMethodName.equals(frames.get(1).getMethodName())
                || !nativeMethodDescriptor.equals(frames.get(1).getDescriptor())
                || frames.get(2).getDeclaringClass() != ServerPropertiesEvidence.class
                || !wrapperMethodName.equals(frames.get(2).getMethodName())
                || !wrapperMethodDescriptor.equals(frames.get(2).getDescriptor())) {
            throw new SecurityException("private server-properties evidence JNI callback was not authenticated");
        }
    }

    /** Records only the Knot loader that defined the pinned server properties class. */
    public static void registerServerPropertiesEvidenceKnotLoader(ClassLoader loader) {
        requirePropertiesTransformerCaller();
        if (!isTrustedKnotLoader(loader)) {
            throw new SecurityException("server-properties evidence class was not defined by the system Knot loader");
        }
        ClassLoader current = SERVER_PROPERTIES_EVIDENCE_KNOT_LOADER.get();
        if (current == null) {
            if (!SERVER_PROPERTIES_EVIDENCE_KNOT_LOADER.compareAndSet(null, loader)) {
                current = SERVER_PROPERTIES_EVIDENCE_KNOT_LOADER.get();
            } else {
                current = loader;
            }
        }
        if (current != loader) {
            throw new SecurityException("the server-properties evidence Knot loader changed during launch");
        }
    }

    /** Records the exact system or Knot loader used by the pinned Minecraft Main class. */
    public static void registerServerPropertiesEvidenceMainLoader(ClassLoader loader) {
        requirePropertiesTransformerCaller();
        if (loader != ClassLoader.getSystemClassLoader() && !isTrustedKnotLoader(loader)) {
            throw new SecurityException("Minecraft Main used an untrusted class loader");
        }
        ClassLoader current = SERVER_PROPERTIES_EVIDENCE_MAIN_LOADER.get();
        if (current == null) {
            if (!SERVER_PROPERTIES_EVIDENCE_MAIN_LOADER.compareAndSet(null, loader)) {
                current = SERVER_PROPERTIES_EVIDENCE_MAIN_LOADER.get();
            } else {
                current = loader;
            }
        }
        if (current != loader) {
            throw new SecurityException("the Minecraft Main loader changed during server startup");
        }
    }

    private static void requirePropertiesTransformerCaller() {
        StackWalker.StackFrame caller = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.skip(2).findFirst().orElse(null));
        if (caller == null
                || !"dev.rsfabric.frontend.observer.ServerPropertiesEvidenceTransformer".equals(
                        caller.getClassName())
                || !"transform".equals(caller.getMethodName())
                || caller.getDeclaringClass().getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new SecurityException("server-properties evidence loader registration came from an untrusted caller");
        }
    }

    private static boolean isTrustedKnotLoader(ClassLoader loader) {
        if (loader == null) return false;
        try {
            Class<?> knotClass = Class.forName(
                    "net.fabricmc.loader.impl.launch.knot.KnotClassLoader",
                    false,
                    ClassLoader.getSystemClassLoader());
            return knotClass.getClassLoader() == ClassLoader.getSystemClassLoader()
                    && loader.getClass() == knotClass;
        } catch (ClassNotFoundException error) {
            return false;
        }
    }

    /** Supplies Minecraft with the exact bounded bytes whose raw hash Rust authorized. */
    public static InputStream openServerPropertiesEvidenceInputStream(Path path, OpenOption[] options)
            throws IOException {
        requirePropertiesInputCaller();
        if (options == null || options.length != 0) {
            throw new SecurityException("pinned Minecraft server.properties input must use the default read options");
        }
        return new ByteArrayInputStream(serverPropertiesEvidenceInput(path).bytes());
    }

    /** Supplies Minecraft's ISO-8859-1 fallback from the same immutable input snapshot. */
    public static BufferedReader openServerPropertiesEvidenceReader(Path path, Charset charset)
            throws IOException {
        requirePropertiesInputCaller();
        if (charset != StandardCharsets.ISO_8859_1) {
            throw new SecurityException("pinned Minecraft properties fallback must use ISO-8859-1");
        }
        return new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(serverPropertiesEvidenceInput(path).bytes()), charset));
    }

    private static void requirePropertiesInputCaller() {
        StackWalker.StackFrame caller = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.skip(2).findFirst().orElse(null));
        ClassLoader expectedKnotLoader = SERVER_PROPERTIES_EVIDENCE_KNOT_LOADER.get();
        if (caller == null
                || expectedKnotLoader == null
                || caller.getDeclaringClass().getClassLoader() != expectedKnotLoader
                || !ABSTRACT_PROPERTIES_HANDLER_CLASS.equals(caller.getClassName())
                || !"loadProperties".equals(caller.getMethodName())
                || !"(Ljava/nio/file/Path;)Ljava/util/Properties;".equals(caller.getDescriptor())) {
            throw new SecurityException("server.properties bytes were requested outside Minecraft's pinned loader");
        }
    }

    private static RawServerPropertiesInput serverPropertiesEvidenceInput(Path path) throws IOException {
        Path expectedPath = expectedServerPropertiesPath();
        if (!path.toAbsolutePath().normalize().equals(expectedPath)) {
            throw new SecurityException("Minecraft attempted to read an unexpected server.properties path");
        }
        RawServerPropertiesInput observed = captureServerPropertiesFile(path);
        RawServerPropertiesInput captured = SERVER_PROPERTIES_EVIDENCE_INPUT.get();
        if (captured == null) {
            if (SERVER_PROPERTIES_EVIDENCE_INPUT.compareAndSet(null, observed)) {
                captured = observed;
            } else {
                captured = SERVER_PROPERTIES_EVIDENCE_INPUT.get();
            }
        }
        if (captured == null
                || !java.util.Arrays.equals(captured.bytes(), observed.bytes())) {
            throw new SecurityException("server.properties input changed during Minecraft property loading");
        }
        verifyCapturedServerPropertiesInput(captured.sha256());
        return captured;
    }

    /** Verifies a captured input digest against the native agent's immutable launch arguments. */
    private static void verifyCapturedServerPropertiesInput(String rawInputSha256) {
        verifyAuthorizedServerPropertiesInput(rawInputSha256);
        SERVER_PROPERTIES_EVIDENCE_INPUT_VERIFIED.set(true);
    }

    /** Called after pinned ServerPropertiesLoader.store and before Main reads levelName. */
    public static void reportServerPropertiesEvidenceV2(Object propertiesLoader) {
        List<StackWalker.StackFrame> callers = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.skip(1).limit(2).toList());
        ClassLoader expectedKnotLoader = SERVER_PROPERTIES_EVIDENCE_KNOT_LOADER.get();
        ClassLoader expectedMainLoader = SERVER_PROPERTIES_EVIDENCE_MAIN_LOADER.get();
        if (callers.size() != 2
                || expectedKnotLoader == null
                || expectedMainLoader == null
                || propertiesLoader == null
                || propertiesLoader.getClass().getClassLoader() != expectedKnotLoader
                || !SERVER_PROPERTIES_LOADER_CLASS.equals(propertiesLoader.getClass().getName())
                || callers.get(0).getDeclaringClass().getClassLoader() != expectedKnotLoader
                || !SERVER_PROPERTIES_LOADER_CLASS.equals(callers.get(0).getClassName())
                || !"store".equals(callers.get(0).getMethodName())
                || !"()V".equals(callers.get(0).getDescriptor())
                || callers.get(1).getDeclaringClass().getClassLoader() != expectedMainLoader
                || !MINECRAFT_MAIN_CLASS.equals(callers.get(1).getClassName())
                || !"main".equals(callers.get(1).getMethodName())
                || "([Ljava/lang/String;)V".equals(callers.get(1).getDescriptor()) == false) {
            throw new SecurityException("server-properties receipt was not called from pinned Main before world use");
        }
        RawServerPropertiesInput input = SERVER_PROPERTIES_EVIDENCE_INPUT.get();
        if (input == null || !SERVER_PROPERTIES_EVIDENCE_INPUT_VERIFIED.get()) {
            throw new SecurityException("Minecraft did not load the Rust-authorized server.properties input");
        }
        Properties properties = loadedServerProperties(propertiesLoader, expectedKnotLoader);
        String loadedPropertiesSha256 = canonicalServerPropertiesDigest(properties);
        Properties storedProperties;
        try {
            RawServerPropertiesInput fileAtStore = captureServerPropertiesFile(expectedServerPropertiesPath());
            storedProperties = parseStoredServerProperties(fileAtStore.bytes());
        } catch (IOException error) {
            throw new IllegalStateException("cannot verify Minecraft's stored server.properties before world use", error);
        }
        if (!loadedPropertiesSha256.equals(canonicalServerPropertiesDigest(storedProperties))) {
            throw new SecurityException(
                    "Minecraft's stored server.properties bytes do not represent the effective loaded map");
        }
        if (!SERVER_PROPERTIES_EVIDENCE_STATE.compareAndSet(0, 1)) {
            throw new SecurityException("server-properties pre-use receipt raced with a duplicate report");
        }
        FullJavaReadinessProtocol.EffectivePropertiesEvidenceProvider provider =
                EFFECTIVE_PROPERTIES_PROVIDER.get();
        if (provider == null) {
            throw new IllegalStateException("authenticated-v2 effective-properties provider is not registered");
        }
        provider.reportVerifiedEffectiveProperties(
                decodeDigest(loadedPropertiesSha256), decodeDigest(input.sha256()));
        SERVER_PROPERTIES_EVIDENCE_STATE.set(2);
    }

    /** Injected immediately before Main reads the effective level name. */
    public static void requireServerPropertiesEvidenceBeforeWorldUse() {
        if (SERVER_PROPERTIES_EVIDENCE_STATE.get() != 2) {
            throw new SecurityException(
                    "Minecraft reached world-name use without a complete server-properties pre-use receipt");
        }
    }

    private static Properties loadedServerProperties(Object propertiesLoader, ClassLoader expectedLoader) {
        try {
            Method handlerAccessor = propertiesLoader.getClass().getMethod("rsfabric$getPropertiesHandler");
            Object handler = handlerAccessor.invoke(propertiesLoader);
            if (handler == null
                    || !SERVER_PROPERTIES_HANDLER_CLASS.equals(handler.getClass().getName())
                    || handler.getClass().getClassLoader() != expectedLoader) {
                throw new SecurityException("Minecraft's active server properties handler has an unexpected identity");
            }
            Method propertiesAccessor = handler.getClass().getMethod("rsfabric$getProperties");
            Object value = propertiesAccessor.invoke(handler);
            if (value == null || value.getClass() != Properties.class) {
                throw new SecurityException("Minecraft returned a nonstandard effective Properties map");
            }
            Properties snapshot = new Properties();
            Properties source = (Properties) value;
            synchronized (source) {
                if (source.size() > 65_536) {
                    throw new SecurityException("Minecraft loaded an oversized server.properties map");
                }
                snapshot.putAll(source);
            }
            return snapshot;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("cannot read Minecraft's active server.properties handler", error);
        }
    }

    private static String canonicalServerPropertiesDigest(Properties properties) {
        TreeMap<String, String> ordered = new TreeMap<>();
        long totalCodeUnits = 0;
        synchronized (properties) {
            for (Map.Entry<?, ?> entry : properties.entrySet()) {
                if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String value)) {
                    throw new SecurityException("Minecraft loaded a non-string server.properties entry");
                }
                totalCodeUnits += (long) key.length() + value.length();
                if (totalCodeUnits > 524_288) {
                    throw new SecurityException("Minecraft loaded an oversized server.properties map");
                }
                ordered.put(key, value);
            }
        }
        MessageDigest digest = newSha256();
        digest.update("rs-fabric-server-properties-loaded-v1\0".getBytes(StandardCharsets.US_ASCII));
        updateLittleEndianLong(digest, ordered.size());
        for (Map.Entry<String, String> entry : ordered.entrySet()) {
            updateUtf16Field(digest, entry.getKey());
            updateUtf16Field(digest, entry.getValue());
        }
        return encodeDigest(digest.digest());
    }

    private static Properties parseStoredServerProperties(byte[] bytes) throws IOException {
        Properties properties = new Properties();
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException malformedUtf8) {
            text = StandardCharsets.ISO_8859_1.decode(ByteBuffer.wrap(bytes)).toString();
        }
        try (StringReader input = new StringReader(text)) {
            properties.load(input);
        }
        return properties;
    }

    private static RawServerPropertiesInput captureServerPropertiesFile(Path path) throws IOException {
        final int maximumBytes = 1024 * 1024;
        BasicFileAttributes before = Files.readAttributes(
                path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!before.isRegularFile() || Files.isSymbolicLink(path) || before.size() > maximumBytes) {
            throw new IOException("server.properties must be a bounded regular file without symlinks");
        }
        byte[] bytes = readBoundedServerPropertiesBytes(path, maximumBytes);
        BasicFileAttributes between = Files.readAttributes(
                path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!between.isRegularFile() || Files.isSymbolicLink(path)
                || before.size() != between.size()
                || !before.lastModifiedTime().equals(between.lastModifiedTime())
                || !java.util.Objects.equals(before.fileKey(), between.fileKey())) {
            throw new IOException("server.properties changed during its first bounded snapshot");
        }
        byte[] confirmation = readBoundedServerPropertiesBytes(path, maximumBytes);
        BasicFileAttributes after = Files.readAttributes(
                path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!after.isRegularFile()
                || Files.isSymbolicLink(path)
                || !java.util.Arrays.equals(bytes, confirmation)
                || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !java.util.Objects.equals(before.fileKey(), after.fileKey())
                || bytes.length != after.size()) {
            throw new IOException("server.properties changed while its bytes were captured");
        }
        return new RawServerPropertiesInput(bytes, sha256Hex(bytes));
    }

    private static byte[] readBoundedServerPropertiesBytes(Path path, int maximumBytes) throws IOException {
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximumBytes + 1);
            if (bytes.length > maximumBytes || input.read() != -1) {
                throw new IOException("server.properties exceeds the 1 MiB snapshot limit");
            }
            return bytes;
        }
    }

    private static Path expectedServerPropertiesPath() {
        // The default filesystem's working directory is fixed at JVM startup. Looking up the
        // mutable user.dir property here would allow a later plugin to redirect the evidence path.
        return Path.of("server.properties").toAbsolutePath().normalize();
    }

    private static byte[] decodeDigest(String encoded) {
        if (encoded == null || encoded.length() != 64) {
            throw new IllegalArgumentException("SHA-256 digest must contain 64 lowercase hexadecimal characters");
        }
        byte[] decoded = new byte[32];
        for (int index = 0; index < decoded.length; index++) {
            char highCharacter = encoded.charAt(index * 2);
            char lowCharacter = encoded.charAt(index * 2 + 1);
            int high = Character.digit(highCharacter, 16);
            int low = Character.digit(lowCharacter, 16);
            if (high < 0 || low < 0
                    || Character.toLowerCase(highCharacter) != highCharacter
                    || Character.toLowerCase(lowCharacter) != lowCharacter) {
                throw new IllegalArgumentException("SHA-256 digest must use lowercase hexadecimal");
            }
            decoded[index] = (byte) ((high << 4) | low);
        }
        return decoded;
    }

    private static String sha256Hex(byte[] bytes) {
        return encodeDigest(newSha256().digest(bytes));
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JVM does not provide SHA-256", impossible);
        }
    }

    private static String encodeDigest(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            encoded.append(Character.forDigit((value >>> 4) & 0x0f, 16));
            encoded.append(Character.forDigit(value & 0x0f, 16));
        }
        return encoded.toString();
    }

    private static void updateLittleEndianLong(MessageDigest digest, long value) {
        for (int shift = 0; shift < Long.SIZE; shift += Byte.SIZE) {
            digest.update((byte) (value >>> shift));
        }
    }

    private static void updateUtf16Field(MessageDigest digest, String value) {
        updateLittleEndianLong(digest, value.length());
        for (int index = 0; index < value.length(); index++) {
            char unit = value.charAt(index);
            digest.update((byte) unit);
            digest.update((byte) (unit >>> Byte.SIZE));
        }
    }

    private record RawServerPropertiesInput(byte[] bytes, String sha256) {}

    private ServerPropertiesEvidence() {}
}
