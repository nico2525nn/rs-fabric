package dev.rsfabric.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.FilterInputStream;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Parent-loaded JNI target and lifecycle handle for the embedded Fabric test server. */
public final class Phase4NativeEventBridge {
    private static final int MAX_RUNTIME_REQUIREMENT_KIND_CHARS = 64;
    private static final int MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS = 1024;
    private static final String MINECRAFT_DEDICATED_SERVER_CLASS =
            "net.minecraft.server.dedicated.MinecraftDedicatedServer";
    private static final String WORLD_AUTHORITY_TRANSFORMER_CLASS =
            "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer";
    private static final String LEVEL_STORAGE_CLASS = "net.minecraft.world.level.storage.LevelStorage";
    private static final String SERVER_SETUP_METHOD = "setupServer";
    private static final String SERVER_SETUP_DESCRIPTOR = "()Z";
    private static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/util/ApiServices;"
                    + "Lnet/minecraft/server/WorldGenerationProgressListenerFactory;)V";
    private static final String EXPECTED_SERVER_PROPERTIES_DIGEST =
            "rsfabric.phase8.expectedServerPropertiesDigest";
    private static final String EXPECTED_SERVER_PROPERTIES_RAW_SHA256 =
            "rsfabric.phase8.expectedServerPropertiesRawSha256";
    private static final String EXPECTED_SERVER_PROPERTIES_INPUT_RAW_SHA256 =
            "rsfabric.phase8.expectedServerPropertiesInputRawSha256";
    private static final String PROMOTION_PROBE_PROPERTY = "rsfabric.phase8.promotionProbe";
    private static final String SERVER_PROPERTIES_READ_GATE_DIRECTORY =
            "rsfabric.phase8.serverPropertiesReadGateDirectory";
    private static final String SERVER_PROPERTIES_READ_GATE_PHASE =
            "rsfabric.phase8.serverPropertiesReadGatePhase";
    private static final String KNOT_CLASS_LOADER_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String PHASE8_SERVER_PROPERTIES_LOADER_ACCESSOR =
            "dev.rsfabric.frontend.mixin.Phase8DedicatedServerPropertiesLoaderAccessor";
    private static final String PHASE8_PROPERTIES_HANDLER_ACCESSOR =
            "dev.rsfabric.frontend.mixin.Phase8PropertiesHandlerAccessor";

    private static final String RUST_TICK_FIELD = "rsfabric$phase4RustTick";
    private static final AtomicReference<Object> SERVER = new AtomicReference<>();
    private static final AtomicReference<Method> RUST_EVENT_DISPATCHER = new AtomicReference<>();
    private static final AtomicReference<JavaObjectMaterializer> JAVA_OBJECT_MATERIALIZER =
            new AtomicReference<>();
    private static final AtomicReference<ClassLoader> PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER =
            new AtomicReference<>();
    private static final RuntimeDispatchAdmission RUNTIME_DISPATCH_ADMISSION =
            new RuntimeDispatchAdmission();
    private static final Object PHASE8_SOURCE_REQUIREMENT_CAPABILITY = new Object();
    private static final AtomicBoolean PHASE8_SOURCE_REQUIREMENT_CAPABILITY_ISSUED = new AtomicBoolean();
    private static final AtomicBoolean PHASE8_SOURCE_REQUIREMENT_REPORTED = new AtomicBoolean();
    private static final Phase8GeneratedClassRequirementScope PHASE8_SOURCE_REQUIREMENT_SCOPE =
            new Phase8GeneratedClassRequirementScope();
    private static final java.lang.StackWalker PHASE8_SOURCE_CALLER_WALKER =
            java.lang.StackWalker.getInstance(java.lang.StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final java.lang.StackWalker SERVER_DONE_CALLER_WALKER =
            java.lang.StackWalker.getInstance(java.lang.StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final java.lang.StackWalker PHASE8_NATIVE_CALLER_WALKER =
            java.lang.StackWalker.getInstance(java.lang.StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final java.lang.StackWalker PHASE8_WORLD_AUTHORITY_NATIVE_CALLER_WALKER =
            java.lang.StackWalker.getInstance(java.lang.StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final java.lang.StackWalker PHASE8_WORLD_AUTHORITY_LOADER_CALLER_WALKER =
            java.lang.StackWalker.getInstance(java.lang.StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static volatile Thread launcherThread;
    private static final ThreadLocal<Long> ACTIVE_RUST_DISPATCH_SEQUENCE = new ThreadLocal<>();
    private static volatile boolean serverStarted;
    private static volatile boolean serverStopped;
    private static volatile String launchFailure;

    private Phase4NativeEventBridge() {}

    /** Used by native callbacks to reject direct reflective calls to private JNI methods. */
    private static void requireAuthenticatedNativeCallback(
            String nativeMethodName,
            String nativeMethodDescriptor,
            String wrapperMethodName,
            String wrapperMethodDescriptor) {
        java.util.List<java.lang.StackWalker.StackFrame> frames = PHASE8_NATIVE_CALLER_WALKER.walk(
                stream -> stream.limit(3).toList());
        if (frames.size() != 3
                || frames.get(1).getDeclaringClass() != Phase4NativeEventBridge.class
                || !nativeMethodName.equals(frames.get(1).getMethodName())
                || !nativeMethodDescriptor.equals(frames.get(1).getDescriptor())
                || frames.get(2).getDeclaringClass() != Phase4NativeEventBridge.class
                || !wrapperMethodName.equals(frames.get(2).getMethodName())
                || !wrapperMethodDescriptor.equals(frames.get(2).getDescriptor())) {
            throw new SecurityException(
                    "private Phase 8 JNI callback was not called by its authenticated bridge wrapper");
        }
    }

    /** Authenticates JVMTI-bound readiness methods on classes outside this bridge. */
    private static void requireAuthenticatedWorldAuthorityNativeCallback(
            Class<?> callbackOwner,
            String nativeMethodName,
            String nativeMethodDescriptor,
            String wrapperMethodName,
            String wrapperMethodDescriptor,
            String callerMethodName,
            String callerMethodDescriptor) {
        int expectedFrames = callerMethodName.isEmpty() ? 3 : 4;
        java.util.List<java.lang.StackWalker.StackFrame> frames =
                PHASE8_WORLD_AUTHORITY_NATIVE_CALLER_WALKER.walk(
                        stream -> stream.limit(expectedFrames).toList());
        if (callbackOwner == null
                || !isTrustedWorldAuthorityNativeOwner(callbackOwner)
                || nativeMethodName == null
                || nativeMethodDescriptor == null
                || wrapperMethodName == null
                || wrapperMethodDescriptor == null
                || callerMethodName == null
                || callerMethodDescriptor == null
                || frames.size() != expectedFrames
                || frames.get(0).getDeclaringClass() != Phase4NativeEventBridge.class
                || !"requireAuthenticatedWorldAuthorityNativeCallback".equals(frames.get(0).getMethodName())
                || frames.get(1).getDeclaringClass() != callbackOwner
                || !nativeMethodName.equals(frames.get(1).getMethodName())
                || !nativeMethodDescriptor.equals(frames.get(1).getDescriptor())
                || frames.get(2).getDeclaringClass() != callbackOwner
                || !wrapperMethodName.equals(frames.get(2).getMethodName())
                || !wrapperMethodDescriptor.equals(frames.get(2).getDescriptor())
                || (expectedFrames == 4
                        && (frames.get(3).getDeclaringClass() != callbackOwner
                                || !callerMethodName.equals(frames.get(3).getMethodName())
                                || !callerMethodDescriptor.equals(frames.get(3).getDescriptor())))) {
            throw new SecurityException(
                    "world authority JNI readiness was not reported by its authenticated transformation path");
        }
    }

    /** Binds redirect proof to the exact Knot loader that defined the transformed LevelStorage. */
    public static void registerPhase8WorldAuthorityKnotLoader(ClassLoader loader) {
        java.util.List<java.lang.StackWalker.StackFrame> frames =
                PHASE8_WORLD_AUTHORITY_LOADER_CALLER_WALKER.walk(stream -> stream.limit(2).toList());
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
            Class<?> transformerClass = Class.forName(WORLD_AUTHORITY_TRANSFORMER_CLASS, false, systemLoader);
            if (frames.size() != 2
                    || frames.get(0).getDeclaringClass() != Phase4NativeEventBridge.class
                    || !"registerPhase8WorldAuthorityKnotLoader".equals(frames.get(0).getMethodName())
                    || frames.get(1).getDeclaringClass() != transformerClass
                    || !"transform".equals(frames.get(1).getMethodName())
                    || !"(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                            .concat("Ljava/security/ProtectionDomain;[B)[B")
                            .equals(frames.get(1).getDescriptor())
                    || transformerClass.getClassLoader() != systemLoader
                    || knotClass.getClassLoader() != systemLoader
                    || loader == null
                    || loader.getClass() != knotClass) {
                throw new SecurityException("world authority Knot loader registration was not made by the verified transformer");
            }
            ClassLoader registered = PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER.get();
            if (registered == null) {
                PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER.compareAndSet(null, loader);
                registered = PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER.get();
            }
            if (registered != loader) {
                throw new SecurityException("world authority readiness was presented by a second Knot loader");
            }
        } catch (ClassNotFoundException error) {
            throw new SecurityException("the active Fabric Knot loader could not be authenticated", error);
        }
    }

    static boolean isTrustedWorldAuthorityNativeOwner(Class<?> callbackOwner) {
        if (callbackOwner == null) return false;
        ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
        try {
            if (WORLD_AUTHORITY_TRANSFORMER_CLASS.equals(callbackOwner.getName())) {
                return callbackOwner.getClassLoader() == systemLoader
                        && Class.forName(WORLD_AUTHORITY_TRANSFORMER_CLASS, false, systemLoader) == callbackOwner;
            }
            if (LEVEL_STORAGE_CLASS.equals(callbackOwner.getName())) {
                ClassLoader trustedKnotLoader = PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER.get();
                if (trustedKnotLoader == null) {
                    return false;
                }
                Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
                return callbackOwner.getClassLoader() == trustedKnotLoader
                        && trustedKnotLoader.getClass() == knotClass
                        && knotClass.getClassLoader() == systemLoader;
            }
            return false;
        } catch (ClassNotFoundException error) {
            throw new SecurityException("the active world authority class loader could not be authenticated", error);
        }
    }

    public static native void onServerStarted(Object server);

    public static native void onServerStopped(Object server);

    public static native void onTickListenerRegistered();

    public static native void onLaunchFailure(String message);

    private static native void onRuntimeRequirement(String kind, String subject);

    private static native void onPhase8PromotionSavedState(
            long sequence, String modState, String playerUuid, int diamondCount);

    private static native void onPhase8PromotionSaveFailed(String message);

    private static native void onPhase8PromotionWorldStateRestored();

    private static native void onPhase8PromotionPlayerRestored();

    private static native void onMinecraftServerPropertiesLoaded(
            String loadedPropertiesDigest, String rawServerPropertiesSha256);

    private static native void onMinecraftServerReady();

    /** Called when the pinned dedicated-server constructor has installed its loaded property handler. */
    public static void reportMinecraftServerPropertiesLoaded(Object server) {
        java.lang.StackWalker.StackFrame caller = SERVER_DONE_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        boolean authenticatedCaller = isAuthenticatedDedicatedServerCaller(
                caller, server, "<init>", SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR);
        boolean worldAuthorityOpen = hasOpenWorldAuthorityDescriptor();
        if (!authenticatedCaller || !worldAuthorityOpen) {
            ClassLoader verifiedWorldAuthorityLoader = PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER.get();
            throw new SecurityException(
                    "loaded server.properties caller authentication failed: caller="
                            + describeStackFrame(caller)
                            + " server_loader="
                            + describeClassLoader(server == null ? null : server.getClass())
                            + " verified_world_loader="
                            + (verifiedWorldAuthorityLoader == null
                                    ? "unset"
                                    : describeClassLoader(verifiedWorldAuthorityLoader))
                            + " world_authority_fd_open="
                            + worldAuthorityOpen
                            + " bridge="
                            + describeBridgeClassIdentity());
        }
        ServerPropertiesReceipt receipt = requirePromotionServerProperties(server);
        onMinecraftServerPropertiesLoaded(receipt.loadedPropertiesDigest(), receipt.rawServerPropertiesSha256());
    }

    /** Supplies Minecraft with the byte snapshot whose exact Hybrid-pinned hash was verified. */
    public static InputStream openPromotionServerPropertiesInputStream(
            Path path, java.nio.file.OpenOption[] options) throws IOException {
        if (!Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)) {
            return Files.newInputStream(path, options);
        }
        return openPinnedPromotionServerPropertiesInput(path);
    }

    /** Supplies Minecraft's ISO-8859-1 fallback from the same verified input bytes. */
    public static java.io.BufferedReader openPromotionServerPropertiesReader(
            Path path, java.nio.charset.Charset charset) throws IOException {
        if (!Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)) {
            return Files.newBufferedReader(path, charset);
        }
        return promotionServerPropertiesReader(openPinnedPromotionServerPropertiesInput(path), charset);
    }

    private static InputStream openPinnedPromotionServerPropertiesInput(Path path) {
        String expectedRawSha256 = expectedPromotionServerPropertiesInputRawSha256();
        byte[] bytes = requireHybridPinnedServerPropertiesBytes(path, expectedRawSha256);
        Path gateDirectory = promotionServerPropertiesReadGateDirectory();
        boolean gateAfterRead = gateDirectory != null
                && "after-read".equals(System.getProperty(SERVER_PROPERTIES_READ_GATE_PHASE));
        return new FilterInputStream(new ByteArrayInputStream(bytes)) {
            private boolean endOfInputObserved;

            private void waitAfterRead() throws IOException {
                if (endOfInputObserved) return;
                endOfInputObserved = true;
                if (gateAfterRead) {
                    try {
                        awaitPromotionServerPropertiesReadGate(
                                gateDirectory, "input-bytes-consumed", "input-bytes-release");
                    } catch (IOException error) {
                        rejectPromotionServerPropertiesInput(
                                "server.properties post-read verification gate failed: " + error.getMessage());
                    }
                }
                try {
                    requirePromotionServerPropertiesInputUnchanged(expectedRawSha256, path);
                } catch (RuntimeException error) {
                    rejectPromotionServerPropertiesInput(error.getMessage());
                }
            }

            @Override
            public int read() throws IOException {
                int value = super.read();
                if (value == -1) waitAfterRead();
                return value;
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                int count = super.read(bytes, offset, length);
                if (count == -1) waitAfterRead();
                return count;
            }
        };
    }

    static java.io.BufferedReader promotionServerPropertiesReader(InputStream input, java.nio.charset.Charset charset) {
        return new java.io.BufferedReader(new InputStreamReader(
                input,
                charset.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)));
    }

    private static byte[] requireHybridPinnedServerPropertiesBytes(Path path, String expectedRawSha256) {
        Path expectedPath = Path.of("server.properties").toAbsolutePath().normalize();
        if (path == null
                || !path.toAbsolutePath().normalize().equals(expectedPath)
                || expectedRawSha256 == null
                || !expectedRawSha256.matches("[0-9a-f]{64}")) {
            rejectPromotionServerPropertiesInput(
                    "FullJava server.properties input is not the exact Hybrid-pinned game-directory file");
        }
        Path gateDirectory = promotionServerPropertiesReadGateDirectory();
        if (gateDirectory != null && "before-snapshot".equals(System.getProperty(SERVER_PROPERTIES_READ_GATE_PHASE))) {
            try {
                awaitPromotionServerPropertiesReadGate(
                        gateDirectory, "input-snapshot-ready", "input-snapshot-release");
            } catch (IOException error) {
                rejectPromotionServerPropertiesInput(
                        "server.properties pre-snapshot verification gate failed: " + error.getMessage());
            }
        }
        RawServerPropertiesSnapshot snapshot;
        try {
            snapshot = rawServerPropertiesSnapshot(path);
        } catch (RuntimeException error) {
            rejectPromotionServerPropertiesInput(
                    "cannot capture the exact server.properties input bytes: " + error.getMessage());
            throw new AssertionError("server.properties rejection must halt the promotion child", error);
        }
        if (!expectedRawSha256.equals(snapshot.sha256())) {
            rejectPromotionServerPropertiesInput(
                    "server.properties input bytes differ from the pinned startup snapshot");
        }
        return snapshot.bytes();
    }

    private static String expectedPromotionServerPropertiesInputRawSha256() {
        String expected = System.getProperty(EXPECTED_SERVER_PROPERTIES_INPUT_RAW_SHA256);
        if (expected == null) expected = System.getProperty(EXPECTED_SERVER_PROPERTIES_RAW_SHA256);
        if (expected == null || !expected.matches("[0-9a-f]{64}")) {
            rejectPromotionServerPropertiesInput(
                    "server.properties input has no valid pinned SHA-256 startup snapshot");
        }
        return expected;
    }

    private static Path promotionServerPropertiesReadGateDirectory() {
        String configured = System.getProperty(SERVER_PROPERTIES_READ_GATE_DIRECTORY);
        if (configured == null) return null;
        try {
            Path directory = Path.of(configured);
            if (!directory.isAbsolute()
                    || Files.isSymbolicLink(directory)
                    || !Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    || !directory.normalize().equals(directory)) {
                rejectPromotionServerPropertiesInput(
                        "server.properties verification gate must be a canonical absolute directory");
            }
            String phase = System.getProperty(SERVER_PROPERTIES_READ_GATE_PHASE);
            if (!"before-snapshot".equals(phase) && !"after-read".equals(phase)) {
                rejectPromotionServerPropertiesInput("server.properties verification gate phase is invalid");
            }
            return directory;
        } catch (RuntimeException error) {
            rejectPromotionServerPropertiesInput(
                    "server.properties verification gate path is invalid: " + error.getMessage());
            throw new AssertionError("server.properties gate rejection must halt the promotion child", error);
        }
    }

    private static void awaitPromotionServerPropertiesReadGate(Path directory, String readyName, String releaseName)
            throws IOException {
        Path ready = directory.resolve(readyName);
        Path release = directory.resolve(releaseName);
        Files.writeString(
                ready,
                "ready\n",
                StandardCharsets.US_ASCII,
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (System.nanoTime() < deadline) {
            if (Files.isRegularFile(release, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(release)) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting for the server.properties verification gate", error);
            }
        }
        throw new IOException("timed out waiting for the server.properties verification gate release");
    }

    private static void rejectPromotionServerPropertiesInput(String reason) {
        String boundedReason = reason == null || reason.isEmpty()
                ? "server.properties input did not match the Hybrid pin"
                : reason.replace('\n', ' ').replace('\r', ' ');
        System.err.println("RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason=" + boundedReason);
        System.err.flush();
        Runtime.getRuntime().halt(86);
        throw new IllegalStateException("FullJava server.properties input failed its Hybrid pin");
    }

    /** Rechecks the loaded settings and their backing file before setupServer can bind or load a world. */
    public static void reportMinecraftServerStartup(Object server) {
        java.lang.StackWalker.StackFrame caller = SERVER_DONE_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (!isAuthenticatedDedicatedServerCaller(
                        caller, server, SERVER_SETUP_METHOD, SERVER_SETUP_DESCRIPTOR)
                || !hasOpenWorldAuthorityDescriptor()) {
            throw new SecurityException(
                    "server.properties were not revalidated by authenticated dedicated setupServer");
        }
        requirePromotionServerProperties(server);
    }

    private static ServerPropertiesReceipt requirePromotionServerProperties(Object server) {
        try {
            return verifyPromotionServerProperties(server);
        } catch (RuntimeException error) {
            if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)) {
                String reason = error.getMessage();
                if (reason == null || reason.isEmpty()) reason = error.getClass().getName();
                System.err.println(
                        "RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason="
                                + reason.replace('\n', ' ').replace('\r', ' '));
                System.err.flush();
                // Minecraft's dedicated-server main catches constructor/setup
                // exceptions and can leave the Hybrid worker alive without a
                // server. Terminate the isolated worker before it can be
                // mistaken for a running server or consume its startup timeout.
                Runtime.getRuntime().halt(86);
            }
            throw error;
        }
    }

    private static ServerPropertiesReceipt verifyPromotionServerProperties(Object server) {
        Properties loadedProperties = phase8LoadedServerProperties(server);
        String loadedPropertiesDigest = canonicalServerPropertiesDigest(loadedProperties);
        String expectedDigest = System.getProperty(EXPECTED_SERVER_PROPERTIES_DIGEST);
        if (expectedDigest != null && !expectedDigest.equals(loadedPropertiesDigest)) {
            throw new SecurityException(
                    "FullJava loaded server.properties differs from the settings loaded by Hybrid");
        }
        String rawServerPropertiesSha256 = rawServerPropertiesSha256(Path.of("server.properties"));
        if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)) {
            Properties currentProperties;
            try {
                currentProperties = loadServerProperties(Path.of("server.properties"));
            } catch (IOException | IllegalArgumentException error) {
                throw new IllegalStateException(
                        "cannot synchronously verify server.properties before dedicated-server startup", error);
            }
            if (!loadedPropertiesDigest.equals(canonicalServerPropertiesDigest(currentProperties))) {
                throw new SecurityException(
                        "server.properties differs from the settings loaded by Minecraft");
            }
        }
        return new ServerPropertiesReceipt(loadedPropertiesDigest, rawServerPropertiesSha256);
    }

    static void requirePromotionServerPropertiesRawSha256(String expected, String actual) {
        if (expected == null
                || !expected.matches("[0-9a-f]{64}")
                || actual == null
                || !actual.matches("[0-9a-f]{64}")
                || !expected.equals(actual)) {
            throw new SecurityException(
                    "server.properties raw bytes differ from the Hybrid-pinned startup snapshot");
        }
    }

    static void requirePromotionServerPropertiesInputUnchanged(String expectedRawSha256, Path path) {
        requirePromotionServerPropertiesRawSha256(expectedRawSha256, rawServerPropertiesSha256(path));
    }

    private record ServerPropertiesReceipt(String loadedPropertiesDigest, String rawServerPropertiesSha256) {}

    static String rawServerPropertiesSha256(Path path) {
        return rawServerPropertiesSnapshot(path).sha256();
    }

    private record RawServerPropertiesSnapshot(byte[] bytes, String sha256) {}

    private static RawServerPropertiesSnapshot rawServerPropertiesSnapshot(Path path) {
        final int maximumBytes = 1024 * 1024;
        try {
            java.nio.file.attribute.BasicFileAttributes before = Files.readAttributes(
                    path,
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || Files.isSymbolicLink(path) || before.size() > maximumBytes) {
                throw new IllegalStateException("server.properties must be a bounded regular file");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(maximumBytes + 1);
                if (bytes.length > maximumBytes || input.read() != -1) {
                    throw new IllegalStateException("server.properties exceeds the 1 MiB snapshot limit");
                }
            }
            java.nio.file.attribute.BasicFileAttributes after = Files.readAttributes(
                    path,
                    java.nio.file.attribute.BasicFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile()
                    || Files.isSymbolicLink(path)
                    || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !java.util.Objects.equals(before.fileKey(), after.fileKey())
                    || bytes.length != after.size()) {
                throw new IllegalStateException("server.properties changed while capturing its readiness snapshot");
            }
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder encoded = new StringBuilder(64);
            for (byte value : digest) {
                encoded.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                encoded.append(Character.forDigit(value & 0x0f, 16));
            }
            return new RawServerPropertiesSnapshot(bytes, encoded.toString());
        } catch (IOException | NoSuchAlgorithmException error) {
            throw new IllegalStateException("cannot capture server.properties readiness snapshot", error);
        }
    }

    static Properties loadServerProperties(Path path) throws IOException {
        try (InputStream input = Files.newInputStream(path);
                Reader reader = new InputStreamReader(
                        input,
                        StandardCharsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            Properties properties = new Properties();
            properties.load(reader);
            return properties;
        } catch (CharacterCodingException malformedUtf8) {
            try (Reader reader = Files.newBufferedReader(path, StandardCharsets.ISO_8859_1)) {
                Properties properties = new Properties();
                properties.load(reader);
                return properties;
            }
        }
    }

    /** Called immediately after the pinned MinecraftDedicatedServer Done logger invocation. */
    public static void reportMinecraftServerDone(Object server) {
        java.lang.StackWalker.StackFrame caller = SERVER_DONE_CALLER_WALKER.walk(
                frames -> frames.skip(1).findFirst().orElse(null));
        if (!isAuthenticatedDedicatedServerCaller(
                        caller, server, SERVER_SETUP_METHOD, SERVER_SETUP_DESCRIPTOR)
                || !hasOpenWorldAuthorityDescriptor()) {
            throw new SecurityException(
                    "Minecraft Done was not reported by authenticated dedicated setupServer with world authority");
        }
        if (Boolean.getBoolean(PROMOTION_PROBE_PROPERTY)) {
            requirePromotionServerProperties(server);
        }
        onMinecraftServerReady();
    }

    private static boolean isAuthenticatedDedicatedServerCaller(
            java.lang.StackWalker.StackFrame caller,
            Object server,
            String methodName,
            String descriptor) {
        if (caller == null
                || !MINECRAFT_DEDICATED_SERVER_CLASS.equals(caller.getClassName())
                || !methodName.equals(caller.getMethodName())
                || !descriptor.equals(caller.getDescriptor())
                || server == null
                || caller.getDeclaringClass() != server.getClass()) {
            return false;
        }
        ClassLoader verifiedWorldAuthorityLoader =
                PHASE8_VERIFIED_WORLD_AUTHORITY_KNOT_LOADER.get();
        if (verifiedWorldAuthorityLoader == null
                || caller.getDeclaringClass().getClassLoader() != verifiedWorldAuthorityLoader) {
            return false;
        }
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> knotLoaderClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
            return knotLoaderClass.getClassLoader() == systemLoader
                    && caller.getDeclaringClass().getClassLoader() != null
                    && caller.getDeclaringClass().getClassLoader().getClass() == knotLoaderClass;
        } catch (ClassNotFoundException error) {
            throw new SecurityException("the active Fabric Knot loader could not be authenticated", error);
        }
    }

    private static String describeStackFrame(java.lang.StackWalker.StackFrame frame) {
        if (frame == null) return "<missing>";
        return frame.getClassName()
                + "."
                + frame.getMethodName()
                + frame.getDescriptor()
                + "@"
                + describeClassLoader(frame.getDeclaringClass());
    }

    private static String describeClassLoader(Class<?> type) {
        return type == null ? "<missing>" : describeClassLoader(type.getClassLoader());
    }

    private static String describeClassLoader(ClassLoader loader) {
        return loader == null
                ? "bootstrap"
                : loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader));
    }

    private static String describeBridgeClassIdentity() {
        Class<?> activeBridge = Phase4NativeEventBridge.class;
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> systemBridge = Class.forName(
                    "dev.rsfabric.bridge.Phase4NativeEventBridge", false, systemLoader);
            return "class_identity="
                    + Integer.toHexString(System.identityHashCode(activeBridge))
                    + " loader="
                    + describeClassLoader(activeBridge)
                    + " system_identity="
                    + Integer.toHexString(System.identityHashCode(systemBridge))
                    + " same_as_system="
                    + (activeBridge == systemBridge);
        } catch (ClassNotFoundException error) {
            return "class_identity="
                    + Integer.toHexString(System.identityHashCode(activeBridge))
                    + " loader="
                    + describeClassLoader(activeBridge)
                    + " system_bridge=unavailable";
        }
    }

    static String canonicalServerPropertiesDigest(Properties properties) {
        if (properties == null || properties.size() > 65_536) {
            throw new IllegalStateException("Minecraft loaded an invalid or oversized server.properties map");
        }

        TreeMap<String, String> ordered = new TreeMap<>();
        long totalCodeUnits = 0;
        synchronized (properties) {
            for (Map.Entry<?, ?> entry : properties.entrySet()) {
                if (!(entry.getKey() instanceof String key)
                        || !(entry.getValue() instanceof String value)) {
                    throw new IllegalStateException("Minecraft loaded a non-string server.properties entry");
                }
                totalCodeUnits += (long) key.length() + value.length();
                if (totalCodeUnits > 524_288) {
                    throw new IllegalStateException("Minecraft loaded an oversized server.properties map");
                }
                ordered.put(key, value);
            }
        }

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("rs-fabric-phase8-loaded-server-properties-v1\0".getBytes(StandardCharsets.US_ASCII));
            updateLittleEndianLong(digest, ordered.size());
            for (Map.Entry<String, String> entry : ordered.entrySet()) {
                updateUtf16Field(digest, entry.getKey());
                updateUtf16Field(digest, entry.getValue());
            }
            StringBuilder encoded = new StringBuilder(64);
            for (byte value : digest.digest()) {
                encoded.append(Character.forDigit((value >>> 4) & 0x0f, 16));
                encoded.append(Character.forDigit(value & 0x0f, 16));
            }
            return encoded.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JVM does not provide SHA-256", impossible);
        }
    }

    private static Properties phase8LoadedServerProperties(Object server) {
        if (!MINECRAFT_DEDICATED_SERVER_CLASS.equals(server.getClass().getName())) {
            throw new SecurityException("server properties receipt requires the pinned dedicated server class");
        }
        ClassLoader gameLoader = server.getClass().getClassLoader();
        try {
            Class<?> serverAccessor = Class.forName(PHASE8_SERVER_PROPERTIES_LOADER_ACCESSOR, true, gameLoader);
            Object loader = serverAccessor.getMethod("rsfabric$getPropertiesLoader").invoke(server);
            if (loader == null) {
                throw new IllegalStateException("Minecraft dedicated server has no loaded properties loader");
            }
            Object handler = loader.getClass().getMethod("getPropertiesHandler").invoke(loader);
            if (handler == null) {
                throw new IllegalStateException("Minecraft dedicated server has no active properties handler");
            }
            Class<?> propertiesAccessor = Class.forName(PHASE8_PROPERTIES_HANDLER_ACCESSOR, true, gameLoader);
            Object value = propertiesAccessor.getMethod("rsfabric$getProperties").invoke(handler);
            if (!(value instanceof Properties loaded)) {
                throw new IllegalStateException("Minecraft active properties handler returned no Properties map");
            }
            Properties snapshot = new Properties();
            synchronized (loaded) {
                snapshot.putAll(loaded);
            }
            return snapshot;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("cannot read Minecraft's active server.properties map", error);
        }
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

    private static boolean hasOpenWorldAuthorityDescriptor() {
        String descriptor = System.getProperty("rsfabric.worldAuthority.fd");
        if (descriptor == null || descriptor.length() > 10 || descriptor.isEmpty()) {
            return false;
        }
        for (int index = 0; index < descriptor.length(); index++) {
            if (!Character.isDigit(descriptor.charAt(index))) {
                return false;
            }
        }
        try {
            int number = Integer.parseInt(descriptor);
            return number >= 3 && Files.isDirectory(Path.of("/proc/self/fd", descriptor));
        } catch (NumberFormatException error) {
            return false;
        }
    }

    /** Closes Rust event dispatch after a runtime policy invalidation. */
    static void reportRuntimeRequirement(String kind, String subject) {
        reportRuntimeRequirement(
                RUNTIME_DISPATCH_ADMISSION, kind, subject, Phase4NativeEventBridge::onRuntimeRequirement);
    }

    static void reportRuntimeRequirement(
            RuntimeDispatchAdmission admission,
            String kind,
            String subject,
            BiConsumer<String, String> publish) {
        if (kind == null
                || kind.isEmpty()
                || subject == null
                || subject.isEmpty()
                || kind.length() > MAX_RUNTIME_REQUIREMENT_KIND_CHARS
                || subject.length() > MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS) {
            kind = "observer-failure";
            subject = "invalid runtime requirement report input";
        }
        String reportedKind = kind;
        String reportedSubject = subject;
        admission.invalidate(() -> publish.accept(reportedKind, reportedSubject));
    }

    /** Issues the source-receipt reporting capability only to the loaded observer agent. */
    public static Object registerPhase8SourceRequirementCapability() {
        Class<?> caller = PHASE8_SOURCE_CALLER_WALKER.getCallerClass();
        if (!Boolean.getBoolean("rsfabric.phase8.sourceRequirementProbe")
                || !Boolean.getBoolean("rsfabric.observer.runtimeGuard")
                || caller.getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"dev.rsfabric.frontend.observer.PostMixinObserverAgent".equals(caller.getName())
                || !PHASE8_SOURCE_REQUIREMENT_CAPABILITY_ISSUED.compareAndSet(false, true)) {
            throw new SecurityException("Phase 8 source-receipt authority registration was not made by the observer agent");
        }
        return PHASE8_SOURCE_REQUIREMENT_CAPABILITY;
    }

    /** Reports a completed generated-class definition against the currently active Rust dispatch. */
    public static long reportPhase8GeneratedClassRequirement(
            Object capability, String generatedInternalName, String definitionSha256) {
        Class<?> caller = PHASE8_SOURCE_CALLER_WALKER.getCallerClass();
        if (capability != PHASE8_SOURCE_REQUIREMENT_CAPABILITY
                || caller.getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"dev.rsfabric.frontend.observer.PostMixinObserverAgent".equals(caller.getName())
                || !Boolean.getBoolean("rsfabric.phase8.sourceRequirementProbe")
                || !Boolean.getBoolean("rsfabric.observer.runtimeGuard")
                || !"com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalBooleanRefImpl"
                        .equals(generatedInternalName)
                || definitionSha256 == null
                || definitionSha256.length() != 64
                || !definitionSha256.matches("[0-9a-f]{64}")) {
            throw new SecurityException("Phase 8 requirement did not carry the exact pinned LocalBooleanRef receipt");
        }
        Long activeSequence = ACTIVE_RUST_DISPATCH_SEQUENCE.get();
        long sequence = activeSequence == null ? 0 : activeSequence;
        if (sequence != PHASE8_SOURCE_REQUIREMENT_SCOPE.requireCurrent(sequence)
                || sequence < 41
                || !PHASE8_SOURCE_REQUIREMENT_REPORTED.compareAndSet(false, true)) {
            throw new SecurityException(
                    "Phase 8 LocalBooleanRef definition was outside its fixture-scoped Rust dispatch thread");
        }
        String subject = generatedInternalName + "@rust-sequence=" + sequence + "#sha256=" + definitionSha256;
        if (subject.length() > MAX_RUNTIME_REQUIREMENT_SUBJECT_CHARS
                || !RUNTIME_DISPATCH_ADMISSION.invalidate(
                        () -> onRuntimeRequirement("unplanned-class-definition", subject))) {
            throw new SecurityException("Phase 8 LocalBooleanRef requirement could not close active Rust dispatch");
        }
        return sequence;
    }

    /** Opens the one fixture-only scope in which the expected generated class may report a receipt. */
    public static Object beginPhase8GeneratedClassRequirementScope(long expectedSequence) {
        Class<?> caller = PHASE8_SOURCE_CALLER_WALKER.getCallerClass();
        Long activeSequence = ACTIVE_RUST_DISPATCH_SEQUENCE.get();
        if (!Boolean.getBoolean("rsfabric.phase8.sourceRequirementProbe")
                || !Boolean.getBoolean("rsfabric.observer.runtimeGuard")
                || !"dev.rsfabric.frontend.Phase4EventProbeMod".equals(caller.getName())
                || !isActiveKnotClassLoader(caller.getClassLoader())
                || activeSequence == null
                || expectedSequence != activeSequence
                || expectedSequence != 41) {
            throw new SecurityException("Phase 8 receipt scope was not opened by the pinned fixture during Rust sequence 41");
        }
        return PHASE8_SOURCE_REQUIREMENT_SCOPE.open(expectedSequence);
    }

    /** Closes the fixture-only receipt scope even when class generation or invocation fails. */
    public static void endPhase8GeneratedClassRequirementScope(Object scope) {
        Class<?> caller = PHASE8_SOURCE_CALLER_WALKER.getCallerClass();
        if (!"dev.rsfabric.frontend.Phase4EventProbeMod".equals(caller.getName())
                || !isActiveKnotClassLoader(caller.getClassLoader())) {
            throw new SecurityException("Phase 8 receipt scope was not closed by the pinned fixture");
        }
        PHASE8_SOURCE_REQUIREMENT_SCOPE.close(scope);
    }

    private static boolean isActiveKnotClassLoader(ClassLoader loader) {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> knotLoader = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
            return knotLoader.getClassLoader() == systemLoader
                    && loader != null
                    && loader.getClass() == knotLoader;
        } catch (ClassNotFoundException error) {
            return false;
        }
    }

    /** Resolves the effective level name with the JDK properties parser Minecraft uses. */
    public static String resolveWorldName(String gameDirectory) {
        try {
            Properties properties = new Properties();
            Path serverProperties = Path.of(gameDirectory).resolve("server.properties");
            try (InputStream input = Files.newInputStream(serverProperties)) {
                properties.load(input);
            }
            return properties.getProperty("level-name", "world");
        } catch (IOException | IllegalArgumentException error) {
            throw new IllegalStateException("could not resolve the Minecraft world name", error);
        }
    }

    public static native void onJavaOwnedTypeRegistered(
            String registryKey, String typeId, String runtimeClass);

    /** Returns 1 for Java-owned and 0 for unclassified. */
    public static native int classifyType(String registryKey, String typeId);

    /** Observes a live Java object for one exact registered type without retaining it. */
    public static native int onJavaOwnedTypeInstance(
            String registryKey, String typeId, Object instance);

    public static long requestJavaMaterialization(Object server, long rustObjectId) {
        if (rustObjectId <= 0 || requireLiveServerThread() != server) {
            throw new IllegalStateException(
                    "Java object materialization must use a positive Rust object id on the captured server thread");
        }
        return nativeRequestJavaMaterialization(server, rustObjectId);
    }

    /** Returns null only when the supplied handle is stale or invalid. */
    public static Object resolveJavaObject(long handle) {
        requireLiveServerThread();
        return nativeResolveJavaObject(handle);
    }

    public static void releaseJavaObject(long rustObjectId, long handle) {
        if (rustObjectId <= 0) {
            throw new IllegalStateException("Java object release needs a positive Rust object id");
        }
        requireLiveServerThread();
        nativeReleaseJavaObject(rustObjectId, handle);
    }

    private static native long nativeRequestJavaMaterialization(Object server, long rustObjectId);

    private static native Object nativeResolveJavaObject(long handle);

    private static native void nativeReleaseJavaObject(long rustObjectId, long handle);

    public static void validatePhase7ContaminationCheckpoint(int stage) {
        requireLiveServerThread();
        nativeValidatePhase7ContaminationCheckpoint(stage);
    }

    private static native void nativeValidatePhase7ContaminationCheckpoint(int stage);

    public interface JavaObjectMaterializer {
        JavaObjectMaterialization materialize(long rustObjectId, Object server);

        void rollback(long rustObjectId, Object server, Object instance);
    }

    /** Installs the Fabric-owned factory used only for explicit Rust materialization requests. */
    public static void installJavaObjectMaterializer(JavaObjectMaterializer materializer) {
        if (materializer == null || !JAVA_OBJECT_MATERIALIZER.compareAndSet(null, materializer)) {
            throw new IllegalStateException("Java object materializer was missing or installed more than once");
        }
    }

    /** Called synchronously by Rust while servicing a Java access on the Minecraft server thread. */
    public static JavaObjectMaterialization materializeJavaObject(long rustObjectId, Object server) {
        JavaObjectMaterializer materializer = JAVA_OBJECT_MATERIALIZER.get();
        if (rustObjectId <= 0 || materializer == null || requireLiveServerThread() != server) {
            throw new IllegalStateException("Java object materialization request is invalid or unregistered");
        }
        return materializer.materialize(rustObjectId, server);
    }

    /** Coarse metadata captured atomically with the Java-owned object reference. */
    public record JavaObjectMaterialization(
            Object instance,
            String registryKey,
            String typeId,
            String dimensionKey,
            int blockX,
            int blockZ) {
        public JavaObjectMaterialization {
            if (instance == null || registryKey == null || typeId == null || dimensionKey == null) {
                throw new IllegalArgumentException("Java object materialization metadata is incomplete");
            }
        }
    }

    /** Removes a Fabric object when Rust cannot commit its JNI handle after creation. */
    public static void rollbackJavaMaterializedObject(long rustObjectId, Object server, Object instance) {
        JavaObjectMaterializer materializer = JAVA_OBJECT_MATERIALIZER.get();
        if (rustObjectId <= 0 || instance == null || materializer == null
                || requireLiveServerThread() != server) {
            throw new IllegalStateException("Java object rollback request is invalid or unregistered");
        }
        materializer.rollback(rustObjectId, server, instance);
    }

    private static Object requireLiveServerThread() {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("Java object access requires a live Fabric server");
        }
        try {
            Method isOnThread = server.getClass().getMethod("isOnThread");
            if (!Boolean.TRUE.equals(isOnThread.invoke(server))) {
                throw new IllegalStateException(
                        "Java object access must run synchronously on the Minecraft server thread");
            }
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not verify the Minecraft server thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Minecraft server thread check is unavailable", error);
        }
        return server;
    }

    public static String minecraftServerRuntimeClass(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Fabric server lifecycle received a null server");
        }
        Class<?> runtimeClass = server.getClass();
        for (Class<?> type = runtimeClass; type != null; type = type.getSuperclass()) {
            if (type.getName().equals("net.minecraft.server.MinecraftServer")) {
                return runtimeClass.getName();
            }
        }
        throw new IllegalArgumentException(
                "Fabric lifecycle object is not a MinecraftServer: " + runtimeClass.getName());
    }

    public static void registerRustServerTickDispatcher(Method dispatcher) {
        if (dispatcher == null
                || !Modifier.isStatic(dispatcher.getModifiers())
                || dispatcher.getParameterCount() != 2
                || dispatcher.getParameterTypes()[0] != Object.class
                || dispatcher.getParameterTypes()[1] != long.class
                || dispatcher.getReturnType() != long.class) {
            throw new IllegalArgumentException("Rust Fabric dispatcher must have signature (Object,long)long");
        }
        if (!RUST_EVENT_DISPATCHER.compareAndSet(null, dispatcher)) {
            throw new IllegalStateException("Rust Fabric event dispatcher was registered more than once");
        }
        onTickListenerRegistered();
    }

    /** Called by Rust once per fixed tick only when the listener-interest bit is set. */
    public static long dispatchRustServerTick(long sequence) {
        if (sequence < 1) {
            throw new IllegalArgumentException("Rust tick dispatch sequence must be positive");
        }
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot dispatch a Rust tick before the Fabric server is running");
        }
        Method dispatcher = RUST_EVENT_DISPATCHER.get();
        if (dispatcher == null) {
            throw new IllegalStateException("Rust tick dispatch has no registered Fabric listener");
        }

        CompletableFuture<Long> dispatched = new CompletableFuture<>();
        Runnable invoke = () -> {
            try {
                Object result = dispatcher.invoke(null, server, sequence);
                if (!(result instanceof Long observed) || observed.longValue() != sequence) {
                    throw new IllegalStateException(
                            "Fabric event returned " + result + " for Rust tick " + sequence);
                }
                dispatched.complete(observed);
            } catch (InvocationTargetException error) {
                dispatched.completeExceptionally(error.getCause());
            } catch (Throwable error) {
                dispatched.completeExceptionally(error);
            }
        };

        try {
            // The Fabric test server is launched on its own Java thread, while Rust
            // invokes this method from the Valence runtime thread.
            Method execute = server.getClass().getMethod("execute", Runnable.class);
            Runnable queuedDispatch = () -> {
                if (!RUNTIME_DISPATCH_ADMISSION.runIfOpen(() -> {
                    if (ACTIVE_RUST_DISPATCH_SEQUENCE.get() != null) {
                        throw new IllegalStateException("nested Rust tick sequence is already active");
                    }
                    ACTIVE_RUST_DISPATCH_SEQUENCE.set(sequence);
                    try {
                        invoke.run();
                    } finally {
                        ACTIVE_RUST_DISPATCH_SEQUENCE.remove();
                    }
                })) {
                    dispatched.complete(0L);
                }
            };
            boolean submitted = RUNTIME_DISPATCH_ADMISSION.submitIfOpen(
                    () -> execute.invoke(server, queuedDispatch));
            if (!submitted) {
                return 0L;
            }
            long observed = dispatched.get(30, TimeUnit.SECONDS);
            if (observed != sequence) {
                throw new IllegalStateException(
                        "Fabric event completed Rust tick " + observed + ", expected " + sequence);
            }
            return observed;
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for the Fabric tick event", error);
        } catch (ReflectiveOperationException | java.util.concurrent.TimeoutException error) {
            throw new IllegalStateException("could not dispatch Rust tick on the Fabric server thread", error);
        } catch (java.util.concurrent.ExecutionException error) {
            Throwable cause = error.getCause();
            String detail = cause == null
                    ? "unknown callback failure"
                    : cause.getClass().getName() + ": " + cause.getMessage();
            throw new IllegalStateException("Fabric tick event failed: " + detail, cause);
        }
    }

    public static long writeAndReadRustTickState(Object server, long rustTick) {
        if (SERVER.get() != server) {
            throw new IllegalStateException(
                    "Rust callback server identity mismatch: captured="
                            + describeServer(SERVER.get()) + ", tick=" + describeServer(server));
        }
        try {
            Field field = rustTickField(server);
            field.setLong(server, rustTick);
            return field.getLong(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Rust callback could not access the Mixin-owned tick state", error);
        }
    }

    public static long readRustTickState(Object server) {
        try {
            Field field = rustTickField(server);
            return field.getLong(server);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Phase 4 Mixin tick state is unavailable", error);
        }
    }

    private static Field rustTickField(Object server) throws NoSuchFieldException {
        for (Class<?> type = server.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(RUST_TICK_FIELD);
                if (!type.getName().equals("net.minecraft.server.MinecraftServer")) {
                    throw new NoSuchFieldException(
                            RUST_TICK_FIELD + " was not declared on MinecraftServer");
                }
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException missingOnThisClass) {
                if (type.getName().equals("net.minecraft.server.MinecraftServer")) {
                    throw missingOnThisClass;
                }
            }
        }
        throw new NoSuchFieldException("MinecraftServer hierarchy has no " + RUST_TICK_FIELD);
    }

    public static void serverStarted(Object server) {
        minecraftServerRuntimeClass(server);
        if (!SERVER.compareAndSet(null, server)) {
            throw new IllegalStateException("Fabric runtime replaced or recaptured the MinecraftServer object");
        }
        serverStopped = false;
        serverStarted = true;
        System.out.printf(
                "RS_FABRIC_PHASE4_SERVER_CAPTURE bridge_class=%s bridge_loader=%s runtime_class=%s identity=%d%n",
                Integer.toHexString(System.identityHashCode(Phase4NativeEventBridge.class)),
                Phase4NativeEventBridge.class.getClassLoader(),
                server.getClass().getName(),
                System.identityHashCode(server));
        onServerStarted(server);
    }

    public static void serverStopped(Object server) {
        if (SERVER.get() != server || !serverStarted || serverStopped) {
            throw new IllegalStateException("Fabric server stop lifecycle did not match the captured server");
        }
        serverStarted = false;
        serverStopped = true;
        try {
            onServerStopped(server);
        } finally {
            boolean materializerReleased = JAVA_OBJECT_MATERIALIZER.getAndSet(null) != null;
            boolean dispatcherReleased = RUST_EVENT_DISPATCHER.getAndSet(null) != null;
            boolean serverReleased = SERVER.compareAndSet(server, null);
            if (materializerReleased) {
                System.out.println("RS_FABRIC_PHASE6_MATERIALIZER_RELEASED");
            }
            System.out.printf(
                    "RS_FABRIC_PHASE4_STOP_REFERENCES_RELEASED server=%s rust_dispatcher=%s java_materializer=%s%n",
                    serverReleased, dispatcherReleased, materializerReleased);
        }
    }

    public static void phase8PromotionSavedStateVerified(
            Object server, long sequence, String modState, String playerUuid, int diamondCount) {
        requirePhase8PromotionProbeCallback(server);
        if (sequence < 1 || modState == null || playerUuid == null || diamondCount < 0) {
            throw new IllegalArgumentException("Phase 8 promotion save proof is incomplete");
        }
        onPhase8PromotionSavedState(sequence, modState, playerUuid, diamondCount);
    }

    public static void phase8PromotionSaveFailed(Object server, String message) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionSaveFailed(message == null ? "unknown save verification failure" : message);
    }

    public static void phase8PromotionWorldStateRestored(Object server) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionWorldStateRestored();
    }

    public static void phase8PromotionPlayerRestored(Object server) {
        requirePhase8PromotionProbeCallback(server);
        onPhase8PromotionPlayerRestored();
    }

    private static void requirePhase8PromotionProbeCallback(Object server) {
        if (server == null) {
            throw new IllegalArgumentException("Phase 8 promotion callback requires its live server");
        }
        ClassLoader serverLoader = server.getClass().getClassLoader();
        if (serverLoader == null
                || !"net.fabricmc.loader.impl.launch.knot.KnotClassLoader"
                        .equals(serverLoader.getClass().getName())) {
            throw new IllegalStateException("Phase 8 promotion callback did not originate in the active Knot server");
        }
        try {
            Class<?> trustedProbe = Class.forName(
                    "dev.rsfabric.frontend.Phase4EventProbeMod", false, serverLoader);
            Class<?> caller = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(frames -> frames
                            .map(StackWalker.StackFrame::getDeclaringClass)
                            .filter(type -> type.getClassLoader() == serverLoader)
                            .findFirst()
                            .orElse(null));
            if (caller != trustedProbe) {
                throw new IllegalStateException("Phase 8 promotion callback was not made by its registered probe Mod");
            }
            Method isOnThread = server.getClass().getMethod("isOnThread");
            if (!Boolean.TRUE.equals(isOnThread.invoke(server))) {
                throw new IllegalStateException("Phase 8 promotion callback must run on the Minecraft server thread");
            }
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("could not validate the Phase 8 server thread", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not validate the Phase 8 promotion callback", error);
        }
    }

    public static synchronized void startFabricServer(String mainClass, String[] arguments) {
        if (launcherThread != null) {
            throw new IllegalStateException("embedded Fabric server was already started");
        }
        if (Phase4NativeEventBridge.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IllegalStateException("JNI bridge is not defined by the JVM system class loader");
        }
        System.out.println("RS_FABRIC_PHASE4_BRIDGE_LOADER system");
        launcherThread = new Thread(() -> {
            try {
                Class<?> launcher = Class.forName(mainClass, true, ClassLoader.getSystemClassLoader());
                Method main = launcher.getMethod("main", String[].class);
                main.invoke(null, (Object) arguments.clone());
            } catch (InvocationTargetException error) {
                reportLaunchFailure(error.getCause());
            } catch (ReflectiveOperationException | LinkageError error) {
                reportLaunchFailure(error);
            }
        }, "rs-fabric-embedded-server");
        launcherThread.setContextClassLoader(ClassLoader.getSystemClassLoader());
        launcherThread.setDaemon(false);
        launcherThread.start();
    }

    private static void reportLaunchFailure(Throwable error) {
        launchFailure = error.toString();
        onLaunchFailure(launchFailure);
    }

    public static synchronized void requestStop() {
        Object server = SERVER.get();
        if (server == null || !serverStarted || serverStopped) {
            throw new IllegalStateException("cannot stop Fabric server outside its running lifecycle");
        }
        try {
            Method execute = server.getClass().getMethod("execute", Runnable.class);
            Method stop = server.getClass().getMethod("stop", boolean.class);
            execute.invoke(server, (Runnable) () -> {
                try {
                    stop.invoke(server, false);
                } catch (ReflectiveOperationException error) {
                    throw new IllegalStateException("could not stop embedded Fabric server", error);
                }
            });
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not schedule embedded Fabric server stop", error);
        }
    }

    private static String describeServer(Object server) {
        return server == null
                ? "unset"
                : server.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(server));
    }
}
