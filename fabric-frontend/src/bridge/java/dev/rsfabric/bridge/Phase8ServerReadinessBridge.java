package dev.rsfabric.bridge;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.ref.WeakReference;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/** Authenticates FullJava server-property and startup readiness receipts. */
public final class Phase8ServerReadinessBridge {
    private static final String SERVER_CLASS =
            "net.minecraft.server.dedicated.MinecraftDedicatedServer";
    private static final String KNOT_CLASS_LOADER_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/util/ApiServices;"
                    + "Lnet/minecraft/server/WorldGenerationProgressListenerFactory;)V";
    private static final String PROPERTIES_LOADER_ACCESSOR =
            "dev.rsfabric.frontend.mixin.Phase8DedicatedServerPropertiesLoaderAccessor";
    private static final String PROPERTIES_HANDLER_ACCESSOR =
            "dev.rsfabric.frontend.mixin.Phase8PropertiesHandlerAccessor";
    private static final int MAX_SERVER_PROPERTIES_BYTES = 1024 * 1024;
    private static final int MAX_SERVER_PROPERTIES_ENTRIES = 65_536;
    private static final long MAX_SERVER_PROPERTIES_CODE_UNITS = 524_288;
    private static final String DIGEST_DOMAIN = "rs-fabric-phase8-loaded-server-properties-v1\0";
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final AtomicReference<WeakReference<ClassLoader>> VERIFIED_KNOT_LOADER =
            new AtomicReference<>(new WeakReference<>(null));
    private static final AtomicReference<ServerPropertiesReceipt> SERVER_PROPERTIES_RECEIPT =
            new AtomicReference<>();

    private Phase8ServerReadinessBridge() {}

    private static native void onServerPropertiesLoaded(String loadedPropertiesDigest, String rawSha256);

    private static native void onServerReady();

    /** Used by the native agent to authenticate each private readiness write. */
    private static void requireAuthenticatedNativeCallback(
            String nativeMethod,
            String nativeDescriptor,
            String wrapperMethod,
            String wrapperDescriptor) {
        java.util.List<StackWalker.StackFrame> frames = CALLER_WALKER.walk(stream -> stream.limit(3).toList());
        if (frames.size() != 3
                || frames.get(1).getDeclaringClass() != Phase8ServerReadinessBridge.class
                || !nativeMethod.equals(frames.get(1).getMethodName())
                || !nativeDescriptor.equals(frames.get(1).getDescriptor())
                || frames.get(2).getDeclaringClass() != Phase8ServerReadinessBridge.class
                || !wrapperMethod.equals(frames.get(2).getMethodName())
                || !wrapperDescriptor.equals(frames.get(2).getDescriptor())) {
            throw new SecurityException("private Phase 8 readiness JNI callback was not authenticated");
        }
    }

    /** Called by the system-loaded authority transformer after authenticating Knot. */
    public static void registerVerifiedKnotLoader(ClassLoader loader) {
        Class<?> caller = CALLER_WALKER.getCallerClass();
        if (caller.getClassLoader() != ClassLoader.getSystemClassLoader()
                || !"dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer".equals(caller.getName())
                || !isKnotLoader(loader)) {
            throw new SecurityException("Phase 8 readiness Knot loader registration was not authenticated");
        }
        while (true) {
            WeakReference<ClassLoader> current = VERIFIED_KNOT_LOADER.get();
            ClassLoader previous = current.get();
            if (previous == loader) {
                return;
            }
            if (previous != null) {
                throw new SecurityException("Phase 8 readiness cannot change its verified Knot loader identity");
            }
            if (VERIFIED_KNOT_LOADER.compareAndSet(current, new WeakReference<>(loader))) {
                return;
            }
        }
    }

    /** Called after Minecraft's constructor has installed the loaded properties handler. */
    public static void reportPropertiesLoaded(Object server) {
        requireDedicatedServerCaller(server, "<init>", SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR);
        Properties loaded = loadedServerProperties(server);
        PropertiesSnapshot current = readServerProperties(Path.of("server.properties"));
        String loadedDigest = canonicalDigest(loaded);
        if (!loadedDigest.equals(canonicalDigest(current.properties()))) {
            reject("Minecraft loaded server.properties does not match its backing file");
        }
        ServerPropertiesReceipt receipt = new ServerPropertiesReceipt(loadedDigest, current.sha256());
        if (!SERVER_PROPERTIES_RECEIPT.compareAndSet(null, receipt)) {
            reject("Minecraft reported server.properties more than once");
        }
        onServerPropertiesLoaded(receipt.loadedPropertiesDigest(), receipt.rawSha256());
    }

    /** Revalidates the in-memory settings and backing file before server startup. */
    public static void reportServerStartup(Object server) {
        requireDedicatedServerCaller(server, "setupServer", "()Z");
        requirePropertiesUnchanged(server);
    }

    /** Called immediately after Minecraft emits its pinned DedicatedServer Done log call. */
    public static void reportServerDone(Object server) {
        requireDedicatedServerCaller(server, "setupServer", "()Z");
        requirePropertiesUnchanged(server);
        onServerReady();
    }

    private static void requirePropertiesUnchanged(Object server) {
        ServerPropertiesReceipt receipt = SERVER_PROPERTIES_RECEIPT.get();
        if (receipt == null) {
            reject("Minecraft startup reached a readiness checkpoint without a properties receipt");
        }
        String loadedDigest = canonicalDigest(loadedServerProperties(server));
        PropertiesSnapshot current = readServerProperties(Path.of("server.properties"));
        if (!receipt.loadedPropertiesDigest().equals(loadedDigest)
                || !receipt.loadedPropertiesDigest().equals(canonicalDigest(current.properties()))
                || !receipt.rawSha256().equals(current.sha256())) {
            reject("server.properties changed after Minecraft loaded its startup settings");
        }
    }

    private static Properties loadedServerProperties(Object server) {
        if (server == null || !SERVER_CLASS.equals(server.getClass().getName())) {
            reject("server properties receipt requires the pinned MinecraftDedicatedServer class");
        }
        ClassLoader loader = server.getClass().getClassLoader();
        try {
            Class<?> serverAccessor = Class.forName(PROPERTIES_LOADER_ACCESSOR, true, loader);
            Object propertiesLoader = serverAccessor.getMethod("rsfabric$getPropertiesLoader").invoke(server);
            if (propertiesLoader == null) {
                reject("Minecraft dedicated server has no loaded properties loader");
            }
            Object handler = propertiesLoader.getClass().getMethod("getPropertiesHandler").invoke(propertiesLoader);
            if (handler == null) {
                reject("Minecraft dedicated server has no active properties handler");
            }
            Class<?> propertiesAccessor = Class.forName(PROPERTIES_HANDLER_ACCESSOR, true, loader);
            Object value = propertiesAccessor.getMethod("rsfabric$getProperties").invoke(handler);
            if (!(value instanceof Properties)) {
                reject("Minecraft active properties handler returned no Properties map");
            }
            Properties properties = (Properties) value;
            Properties snapshot = new Properties();
            synchronized (properties) {
                snapshot.putAll(properties);
            }
            return snapshot;
        } catch (ReflectiveOperationException error) {
            reject("cannot read Minecraft's active server.properties map: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static void requireDedicatedServerCaller(Object server, String methodName, String descriptor) {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames
                .skip(2)
                .filter(frame -> {
                    String name = frame.getClassName();
                    return !name.startsWith("java.lang.reflect.")
                            && !name.startsWith("jdk.internal.reflect.")
                            && !name.startsWith("sun.reflect.");
                })
                .findFirst()
                .orElse(null));
        ClassLoader loader = server == null ? null : server.getClass().getClassLoader();
        if (caller == null
                || !SERVER_CLASS.equals(caller.getClassName())
                || !methodName.equals(caller.getMethodName())
                || !descriptor.equals(caller.getDescriptor())
                || server == null
                || caller.getDeclaringClass() != server.getClass()
                || loader == null
                || loader != verifiedKnotLoader()
                || !isKnotLoader(loader)) {
            String callerDescription = caller == null
                    ? "<missing>"
                    : caller.getClassName() + "." + caller.getMethodName() + caller.getDescriptor();
            throw new SecurityException(
                    "Phase 8 readiness callback did not originate in authenticated Knot Minecraft: caller="
                            + callerDescription);
        }
    }

    private static boolean isKnotLoader(ClassLoader loader) {
        if (loader == null) {
            return false;
        }
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> knotClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
            return knotClass.getClassLoader() == systemLoader && loader.getClass() == knotClass;
        } catch (ClassNotFoundException error) {
            return false;
        }
    }

    private static ClassLoader verifiedKnotLoader() {
        WeakReference<ClassLoader> reference = VERIFIED_KNOT_LOADER.get();
        return reference == null ? null : reference.get();
    }

    private static PropertiesSnapshot readServerProperties(Path path) {
        try {
            BasicFileAttributes before = Files.readAttributes(
                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || Files.isSymbolicLink(path) || before.size() > MAX_SERVER_PROPERTIES_BYTES) {
                reject("server.properties must be a bounded regular file");
            }
            byte[] bytes;
            try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_SERVER_PROPERTIES_BYTES + 1);
                if (bytes.length > MAX_SERVER_PROPERTIES_BYTES || input.read() != -1) {
                    reject("server.properties exceeds the 1 MiB readiness limit");
                }
            }
            BasicFileAttributes after = Files.readAttributes(
                    path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile()
                    || Files.isSymbolicLink(path)
                    || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !java.util.Objects.equals(before.fileKey(), after.fileKey())
                    || bytes.length != after.size()) {
                reject("server.properties changed while taking its readiness snapshot");
            }
            return new PropertiesSnapshot(loadProperties(bytes), sha256(bytes));
        } catch (IOException error) {
            reject("cannot read bounded server.properties readiness snapshot: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static Properties loadProperties(byte[] bytes) throws IOException {
        try (InputStream input = new ByteArrayInputStream(bytes);
                Reader reader = new InputStreamReader(
                        input,
                        StandardCharsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT))) {
            Properties properties = new Properties();
            properties.load(reader);
            return properties;
        } catch (CharacterCodingException malformedUtf8) {
            try (Reader reader = new InputStreamReader(
                    new ByteArrayInputStream(bytes), StandardCharsets.ISO_8859_1)) {
                Properties properties = new Properties();
                properties.load(reader);
                return properties;
            }
        }
    }

    static String canonicalDigest(Properties properties) {
        if (properties.size() > MAX_SERVER_PROPERTIES_ENTRIES) {
            reject("Minecraft loaded an oversized server.properties map");
        }
        TreeMap<String, String> ordered = new TreeMap<>();
        long totalCodeUnits = 0;
        synchronized (properties) {
            for (Map.Entry<?, ?> entry : properties.entrySet()) {
                if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof String)) {
                    reject("Minecraft loaded a non-string server.properties entry");
                }
                String key = (String) entry.getKey();
                String value = (String) entry.getValue();
                totalCodeUnits += (long) key.length() + value.length();
                if (totalCodeUnits > MAX_SERVER_PROPERTIES_CODE_UNITS) {
                    reject("Minecraft loaded an oversized server.properties map");
                }
                ordered.put(key, value);
            }
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(DIGEST_DOMAIN.getBytes(StandardCharsets.US_ASCII));
            updateLittleEndianLong(digest, ordered.size());
            for (Map.Entry<String, String> entry : ordered.entrySet()) {
                updateUtf16Field(digest, entry.getKey());
                updateUtf16Field(digest, entry.getValue());
            }
            return hex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JVM does not provide SHA-256", impossible);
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

    private static String sha256(byte[] bytes) {
        try {
            return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JVM does not provide SHA-256", impossible);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder encoded = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            encoded.append(Character.forDigit((value >>> 4) & 0x0f, 16));
            encoded.append(Character.forDigit(value & 0x0f, 16));
        }
        return encoded.toString();
    }

    private static void reject(String message) {
        System.err.println("RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason=" + message);
        System.err.flush();
        Runtime.getRuntime().halt(86);
        throw new IllegalStateException(message);
    }

    private record PropertiesSnapshot(Properties properties, String sha256) {}

    private record ServerPropertiesReceipt(String loadedPropertiesDigest, String rawSha256) {}
}
