package dev.rsfabric.bridge;

import java.io.ByteArrayInputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.Reader;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.InetAddress;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.TreeMap;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Authenticates FullJava server-property and startup readiness receipts. */
public final class Phase8ServerReadinessBridge {
    private static final String SERVER_CLASS =
            "net.minecraft.server.dedicated.MinecraftDedicatedServer";
    private static final String MINECRAFT_SERVER_BASE_CLASS = "net.minecraft.server.MinecraftServer";
    private static final String SERVER_NETWORK_IO_CLASS = "net.minecraft.server.ServerNetworkIo";
    private static final String NETTY_EPOLL_SERVER_SOCKET_CHANNEL = "io.netty.channel.epoll.EpollServerSocketChannel";
    private static final String NETTY_NIO_SERVER_SOCKET_CHANNEL = "io.netty.channel.socket.nio.NioServerSocketChannel";
    private static final String DEDICATED_SERVER_CLASS =
            "net.minecraft.server.dedicated.MinecraftDedicatedServer";
    private static final String ABSTRACT_PROPERTIES_HANDLER_CLASS =
            "net.minecraft.server.dedicated.AbstractPropertiesHandler";
    private static final String SERVER_PROPERTIES_HANDLER_CLASS =
            "net.minecraft.server.dedicated.ServerPropertiesHandler";
    private static final String SERVER_PROPERTIES_LOADER_CLASS =
            "net.minecraft.server.dedicated.ServerPropertiesLoader";
    private static final String SERVER_PROPERTY_ACCESSOR_CLASS =
            "net.minecraft.server.dedicated.AbstractPropertiesHandler$PropertyAccessor";
    private static final String SERVER_WORLD_GEN_PROPERTIES_CLASS =
            "net.minecraft.server.dedicated.ServerPropertiesHandler$WorldGenProperties";
    private static final String KNOT_CLASS_LOADER_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassLoader";
    private static final String KNOT_CLASS_DELEGATE_CLASS =
            "net.fabricmc.loader.impl.launch.knot.KnotClassDelegate";
    private static final String LEVEL_STORAGE_CLASS = "net.minecraft.world.level.storage.LevelStorage";
    private static final String LEVEL_STORAGE_SESSION_CLASS = LEVEL_STORAGE_CLASS + "$Session";
    private static final String SESSION_REDIRECT_HELPER = "$rsfabric$redirectWorldSessionPath$8_3";
    private static final String SESSION_REDIRECT_HELPER_DESCRIPTOR =
            "(Ljava/nio/file/Path;ILjava/lang/Class;Z)Ljava/nio/file/Path;";
    private static final String LEVEL_STORAGE_SESSION_ACCESSOR =
            "dev.rsfabric.frontend.mixin.Phase8LevelStorageSessionAccessor";
    private static final String CREATE_SESSION_DESCRIPTOR =
            "(Ljava/lang/String;)Lnet/minecraft/world/level/storage/LevelStorage$Session;";
    private static final String SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR =
            "(Ljava/lang/Thread;Lnet/minecraft/world/level/storage/LevelStorage$Session;"
                    + "Lnet/minecraft/resource/ResourcePackManager;Lnet/minecraft/server/SaveLoader;"
                    + "Lnet/minecraft/server/dedicated/ServerPropertiesLoader;Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/util/ApiServices;"
                    + "Lnet/minecraft/server/WorldGenerationProgressListenerFactory;)V";
    private static final String SERVER_RESOURCE_PACK_PROPERTIES_CLASS =
            "net.minecraft.server.MinecraftServer$ServerResourcePackProperties";
    private static final String DATA_PACK_SETTINGS_CLASS = "net.minecraft.resource.DataPackSettings";
    private static final String GENERATOR_OPTIONS_CLASS = "net.minecraft.world.gen.GeneratorOptions";
    private static final int MAX_SERVER_PROPERTIES_BYTES = 1024 * 1024;
    private static final int MAX_SERVER_PROPERTIES_ENTRIES = 65_536;
    private static final long MAX_SERVER_PROPERTIES_CODE_UNITS = 524_288;
    private static final String DIGEST_DOMAIN = "rs-fabric-phase8-loaded-server-properties-v2\0";
    private static final String HANDLER_DIGEST_DOMAIN = "rs-fabric-phase8-loaded-server-handler-v1\0";
    private static final String MAP_DIGEST_DOMAIN = "rs-fabric-phase8-server-properties-map-v2\0";
    private static final String MISSING_PROPERTIES_SHA256 =
            "64ffd8a3cb4bcd836d75b2cc1b4286e3aac673f24bbbbe88162f6696467c4560";
    private static final StackWalker CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final PrintStream RAW_STDERR =
            new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
    private static final AtomicReference<ClassLoader> VERIFIED_KNOT_LOADER = new AtomicReference<>();
    private static final AtomicReference<Path> VERIFIED_WORLD_DIRECTORY = new AtomicReference<>();
    private static final AtomicReference<ServerPropertiesReceipt> SERVER_PROPERTIES_RECEIPT =
            new AtomicReference<>();
    private static final AtomicBoolean SESSION_REDIRECT_RECEIPT_SENT = new AtomicBoolean();
    private static final AtomicBoolean SERVER_BIND_RECEIPT_SENT = new AtomicBoolean();
    private static final ThreadLocal<Object> SERVER_STARTUP_CONTEXT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> POST_LOAD_VALIDATION =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private Phase8ServerReadinessBridge() {}

    private static native void onVerifiedKnotLoader(ClassLoader loader);

    private static native void onSessionRedirected();

    private static native void onServerPropertiesLoaded(String loadedPropertiesDigest, String rawSha256);

    private static native void onServerNetworkBindCompleted(
            Object channel, InetAddress requestedAddress, int requestedPort);

    private static native void onServerReady();

    private static native void onServerStartupRejected();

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
        requireAuthenticTransformerCallback();
        if (loader == null
                || !isKnotLoader(loader)) {
            throw new SecurityException("Phase 8 readiness Knot loader registration was not authenticated");
        }
        int descriptor;
        try {
            descriptor = Integer.parseInt(System.getProperty("rsfabric.worldAuthority.fd", "-1"));
        } catch (NumberFormatException error) {
            throw new SecurityException("Phase 8 world authority descriptor is not a decimal integer", error);
        }
        if (descriptor < 3) {
            throw new SecurityException("Phase 8 world authority descriptor is unavailable");
        }
        Path worldDirectory = Path.of("/proc/self/fd", Integer.toString(descriptor));
        while (true) {
            ClassLoader previous = VERIFIED_KNOT_LOADER.get();
            if (previous == loader) {
                Path previousWorldDirectory = VERIFIED_WORLD_DIRECTORY.get();
                if (previousWorldDirectory == null || !previousWorldDirectory.equals(worldDirectory)) {
                    throw new SecurityException("Phase 8 readiness cannot change its world authority descriptor");
                }
                return;
            }
            if (previous != null) {
                throw new SecurityException("Phase 8 readiness cannot change its verified Knot loader identity");
            }
            if (VERIFIED_KNOT_LOADER.compareAndSet(null, loader)) {
                VERIFIED_WORLD_DIRECTORY.set(worldDirectory);
                onVerifiedKnotLoader(loader);
                return;
            }
        }
    }

    /** Called after Minecraft's constructor has installed the loaded properties handler. */
    public static void reportPropertiesLoaded(Object server) {
        requireDedicatedServerCaller(server, "<init>", SERVER_PROPERTIES_CONSTRUCTOR_DESCRIPTOR);
        Object handler = loadedServerPropertiesHandler(server);
        String loadedDigest = effectivePropertiesDigest(handler);
        String handlerDigest = effectiveHandlerDigest(handler);
        String loadedMapDigest = propertiesMapDigest(handler);
        PropertiesSnapshot current = readServerProperties(Path.of("server.properties"));
        if (!loadedMapDigest.equals(current.propertyMapDigest())) {
            reject("server.properties on disk differs from Minecraft's loaded effective settings");
        }
        requireDerivedSettingsMatchNormalizedProperties(handler);
        ServerPropertiesReceipt receipt =
                new ServerPropertiesReceipt(loadedDigest, handlerDigest, current.sha256());
        if (!SERVER_PROPERTIES_RECEIPT.compareAndSet(null, receipt)) {
            reject("Minecraft reported server.properties more than once");
        }
        onServerPropertiesLoaded(receipt.loadedPropertiesDigest(), receipt.rawSha256());
    }

    /** Revalidates the in-memory settings and backing file before server startup. */
    public static void reportServerStartup(Object server) {
        requireDedicatedServerCaller(server, "setupServer", "()Z");
        requirePropertiesUnchanged(server);
        Object activeServer = SERVER_STARTUP_CONTEXT.get();
        if (activeServer != null && activeServer != server) {
            rejectServerStartup("Minecraft setupServer changed its authenticated server object");
        }
        SERVER_STARTUP_CONTEXT.set(server);
    }

    /** Rejects a virtual-dispatch receiver that is not the exact authenticated Knot network server. */
    public static void assertVerifiedServerNetworkIo(Object networkIo) {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames
                .filter(frame -> frame.getDeclaringClass() != Phase8ServerReadinessBridge.class)
                .filter(frame -> {
                    String name = frame.getClassName();
                    return !name.startsWith("java.lang.reflect.")
                            && !name.startsWith("jdk.internal.reflect.")
                            && !name.startsWith("sun.reflect.");
                })
                .findFirst()
                .orElse(null));
        ClassLoader loader = verifiedKnotLoader();
        if (caller == null
                || !SERVER_CLASS.equals(caller.getClassName())
                || !"setupServer".equals(caller.getMethodName())
                || !"()Z".equals(caller.getDescriptor())
                || caller.getDeclaringClass().getClassLoader() != loader
                || !isKnotLoader(loader)
                || !isExactClassFromLoader(networkIo, SERVER_NETWORK_IO_CLASS, loader)) {
            String actual = networkIo == null
                    ? "<null>"
                    : networkIo.getClass().getName() + "@" + networkIo.getClass().getClassLoader();
            String source = caller == null
                    ? "<missing>"
                    : caller.getClassName() + "." + caller.getMethodName() + caller.getDescriptor();
            rejectServerStartup("Minecraft setupServer selected an unverified ServerNetworkIo receiver: "
                    + actual + "; caller=" + source);
        }
    }

    /** Checks the actual address and port passed to Minecraft's authenticated bind call. */
    public static void assertVerifiedServerNetworkBind(
            Object server, Object networkIo, InetAddress address, int port) {
        requireDedicatedServerCaller(server, "setupServer", "()Z");
        ClassLoader loader = verifiedKnotLoader();
        if (!isExactClassFromLoader(networkIo, SERVER_NETWORK_IO_CLASS, loader)) {
            rejectServerBinding("Minecraft attempted to bind through an unverified ServerNetworkIo receiver");
        }
        Object handler = loadedServerPropertiesHandler(server);
        requireDerivedSettingsMatchNormalizedProperties(handler);
        try {
            String configuredIp = (String) handler.getClass().getField("serverIp").get(handler);
            int configuredPort = handler.getClass().getField("serverPort").getInt(handler);
            if (!configuredBindAddressMatches(configuredIp, address) || configuredPort != port) {
                rejectServerBinding("Minecraft selected a bind endpoint that differs from authenticated settings: "
                        + "configured=" + configuredIp + ":" + configuredPort
                        + " actual=" + address + ":" + port);
            }
        } catch (ReflectiveOperationException error) {
            rejectServerBinding("cannot verify the actual Minecraft bind endpoint: " + error.getClass().getName());
        }
    }

    /** Uses Minecraft's already resolved address for hostnames and parses literals without DNS. */
    static boolean configuredBindAddressMatches(String configuredIp, InetAddress minecraftAddress) {
        if (configuredIp == null) {
            return false;
        }
        if (configuredIp.isEmpty()) {
            return minecraftAddress == null;
        }
        boolean ipv4DigitsAndDots = configuredIp.chars().allMatch(
                character -> character == '.' || character >= '0' && character <= '9');
        boolean numericAddressCandidate = configuredIp.indexOf(':') >= 0 || ipv4DigitsAndDots;
        InetAddress numericAddress = parseNumericAddressLiteral(configuredIp);
        if (numericAddressCandidate) {
            return numericAddress != null && numericAddress.equals(minecraftAddress);
        }
        // ServerNetworkIo has already resolved a configured hostname before this check.
        return minecraftAddress != null;
    }

    private static InetAddress parseNumericAddressLiteral(String value) {
        boolean ipv4DigitsAndDots = !value.isEmpty() && value.chars().allMatch(
                character -> character == '.' || character >= '0' && character <= '9');
        if (ipv4DigitsAndDots) {
            try {
                // Numeric-only IPv4 forms are parsed locally by InetAddress, including Java's
                // supported abbreviated forms; they cannot name a DNS host.
                InetAddress address = InetAddress.getByName(value);
                return address instanceof java.net.Inet4Address ? address : null;
            } catch (java.net.UnknownHostException invalidLiteral) {
                return null;
            }
        }
        if (value.indexOf(':') < 0) {
            return null;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (!(character == ':' || character == '.' || character == '%'
                    || character >= '0' && character <= '9'
                    || character >= 'a' && character <= 'z'
                    || character >= 'A' && character <= 'Z'
                    || character == '_' || character == '-')) {
                return null;
            }
        }
        try {
            // A colon makes this an IPv6 literal path in InetAddress; it does not consult DNS.
            return InetAddress.getByName(value);
        } catch (java.net.UnknownHostException invalidLiteral) {
            return null;
        }
    }

    /** Confirms Netty retained a live kernel-backed server channel after bind returned. */
    public static void assertServerNetworkBindCompleted(
            Object server, Object networkIo, InetAddress address, int port) {
        requireDedicatedServerCaller(server, "setupServer", "()Z");
        ClassLoader loader = verifiedKnotLoader();
        if (!isExactClassFromLoader(networkIo, SERVER_NETWORK_IO_CLASS, loader)) {
            rejectServerBinding("Minecraft completed a bind through an unverified ServerNetworkIo receiver");
        }
        try {
            Class<?> networkIoType = loadClass(SERVER_NETWORK_IO_CLASS, loader);
            Field channelsField = networkIoType.getDeclaredField("channels");
            if (channelsField.getDeclaringClass() != networkIoType
                    || channelsField.getType() != java.util.List.class
                    || Modifier.isStatic(channelsField.getModifiers())
                    || !Modifier.isFinal(channelsField.getModifiers())) {
                rejectServerBinding("Minecraft ServerNetworkIo channel registry differs from the pinned 1.20.1 layout");
            }
            channelsField.setAccessible(true);
            Object rawChannels = channelsField.get(networkIo);
            if (!(rawChannels instanceof java.util.List<?>)) {
                rejectServerBinding("Minecraft ServerNetworkIo has no active channel registry");
                throw new AssertionError("Phase 8 bind rejection returned unexpectedly");
            }
            java.util.List<?> channels = (java.util.List<?>) rawChannels;
            java.util.List<?> channelSnapshot;
            synchronized (channels) {
                channelSnapshot = java.util.List.copyOf(channels);
            }

            Class<?> futureType = loadClass("io.netty.channel.ChannelFuture", loader);
            int matchingServerChannels = 0;
            Object verifiedChannel = null;
            for (Object future : channelSnapshot) {
                if (!futureType.isInstance(future)) {
                    rejectServerBinding("Minecraft ServerNetworkIo retained a non-Netty bind future");
                }
                Object channel = futureType.getMethod("channel").invoke(future);
                if (!isExpectedServerSocketChannel(channel, loader)) {
                    continue;
                }
                matchingServerChannels++;
                verifiedChannel = channel;
            }
            if (matchingServerChannels != 1) {
                rejectServerBinding("Minecraft bind did not retain exactly one Netty TCP server channel");
            }
            if (!SERVER_BIND_RECEIPT_SENT.compareAndSet(false, true)) {
                rejectServerBinding("Minecraft attempted to publish more than one completed server bind endpoint");
            }
            // Native code inspects the channel's real kernel descriptor. Netty's public
            // isActive/localAddress/future accessors are virtual and cannot attest a bind.
            try {
                onServerNetworkBindCompleted(verifiedChannel, address, port);
            } catch (Throwable failure) {
                rejectServerBinding("native kernel validation rejected Minecraft's Netty bind: "
                        + failure.getClass().getName());
            }
        } catch (ReflectiveOperationException error) {
            rejectServerBinding("cannot verify the completed Minecraft Netty bind: " + error.getClass().getName());
        }
    }

    private static boolean isExpectedServerSocketChannel(Object channel, ClassLoader loader) {
        return isResolvedClass(channel, NETTY_EPOLL_SERVER_SOCKET_CHANNEL, loader)
                || isResolvedClass(channel, NETTY_NIO_SERVER_SOCKET_CHANNEL, loader);
    }

    private static boolean isResolvedClass(Object value, String binaryName, ClassLoader loader) {
        if (value == null || loader == null) {
            return false;
        }
        try {
            return Class.forName(binaryName, false, loader) == value.getClass();
        } catch (ClassNotFoundException error) {
            return false;
        }
    }

    static boolean isExactClassFromLoader(Object value, String binaryName, ClassLoader expectedLoader) {
        return value != null
                && expectedLoader != null
                && binaryName.equals(value.getClass().getName())
                && value.getClass().getClassLoader() == expectedLoader;
    }

    private static void rejectServerStartup(String message) {
        writeBestEffortDiagnostic("RS_FABRIC_PHASE8_SERVER_NETWORK_IO_REJECTED reason=" + message, RAW_STDERR);
        try {
            Runtime.getRuntime().halt(86);
        } catch (Throwable ignored) {
            // Preserve fail-closed startup behavior if immediate process termination is denied.
        }
        throw new IllegalStateException(message);
    }

    private static void rejectServerBinding(String message) {
        writeBestEffortDiagnostic("RS_FABRIC_PHASE8_SERVER_BIND_REJECTED reason=" + message, RAW_STDERR);
        try {
            Runtime.getRuntime().halt(86);
        } catch (Throwable ignored) {
            // Preserve fail-closed startup behavior if immediate process termination is denied.
        }
        throw new IllegalStateException(message);
    }

    /** Reports post-load readiness and stops the server when the final property check rejects startup. */
    public static void reportServerDoneAndStopOnFailure() {
        requireDedicatedServerCallerFrame("setupServer", "()Z");
        Object server = SERVER_STARTUP_CONTEXT.get();
        if (server == null) {
            rejectServerStartup("Minecraft setupServer completed without its authenticated server context");
        }
        requireDedicatedServerCaller(server, "setupServer", "()Z");
        try {
            if (!completeServerDoneReport(server)) {
                onServerStartupRejected();
                stopServerAfterReadinessRejection(server);
            } else {
                onServerReady();
            }
        } finally {
            SERVER_STARTUP_CONTEXT.remove();
        }
    }

    /** Clears startup context on every non-ready return from the pinned Minecraft method. */
    public static void clearServerStartupState() {
        dedicatedServerCallerFrame("setupServer", "()Z");
        SERVER_STARTUP_CONTEXT.remove();
    }

    private static boolean completeServerDoneReport(Object server) {
        POST_LOAD_VALIDATION.set(Boolean.TRUE);
        try {
            requirePropertiesUnchanged(server);
        } catch (PostLoadReadinessRejection rejection) {
            writeBestEffortDiagnostic(
                    "RS_FABRIC_PHASE8_SERVER_STARTUP_STOP_REQUESTED reason=" + rejection.getMessage(), System.err);
            return false;
        } finally {
            POST_LOAD_VALIDATION.remove();
        }
        return true;
    }

    private static void stopServerAfterReadinessRejection(Object server) {
        ClassLoader loader = verifiedKnotLoader();
        try {
            Class<?> dedicatedServer = loadClass(DEDICATED_SERVER_CLASS, loader);
            Class<?> serverBase = loadClass(MINECRAFT_SERVER_BASE_CLASS, loader);
            if (!isExactClassFromLoader(server, DEDICATED_SERVER_CLASS, loader)
                    || !serverBase.isAssignableFrom(dedicatedServer)) {
                throw new SecurityException("Minecraft startup rejection has an unauthenticated server object");
            }
            MethodHandles.Lookup dedicatedServerLookup = MethodHandles.privateLookupIn(
                    dedicatedServer, MethodHandles.lookup());
            MethodHandle stop = dedicatedServerLookup.findSpecial(
                    serverBase,
                    "stop",
                    MethodType.methodType(void.class, boolean.class),
                    dedicatedServer);
            stop.bindTo(server).invokeExact(false);
        } catch (Throwable error) {
            rejectServerStartup("cannot stop Minecraft after readiness rejection: " + error.getClass().getName());
        }
    }

    /** Called after the transformed createSession method has constructed its real Session object. */
    public static void reportVerifiedRedirectReady(Object session) {
        requireVerifiedSessionCaller(session);
        if (SESSION_REDIRECT_RECEIPT_SENT.get()) {
            return;
        }
        Path expectedDirectory = VERIFIED_WORLD_DIRECTORY.get();
        Path actualDirectory = sessionWorldDirectory(session);
        try {
            if (expectedDirectory == null || !Files.isSameFile(actualDirectory, expectedDirectory)) {
                reject("constructed Minecraft Session does not retain the inherited world authority inode");
            }
        } catch (IOException error) {
            reject("cannot verify constructed Minecraft Session world directory: " + error.getClass().getName());
        }
        if (SESSION_REDIRECT_RECEIPT_SENT.compareAndSet(false, true)) {
            onSessionRedirected();
        }
    }

    /** Stops before Minecraft logs a path authority violation through a Mod-controlled PrintStream. */
    public static void abortWorldPathSession(String reason, Class<?> levelStorageClass) {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames
                .filter(frame -> !Phase8ServerReadinessBridge.class.getName().equals(frame.getClassName()))
                .filter(frame -> !isReflectionFrame(frame.getClassName()))
                .findFirst()
                .orElse(null));
        ClassLoader loader = levelStorageClass == null ? null : levelStorageClass.getClassLoader();
        Class<?> callerClass = caller == null ? null : caller.getDeclaringClass();
        Class<?> expectedClass = loader == null ? null : loadClass(LEVEL_STORAGE_CLASS, loader);
        boolean authenticated = caller != null
                && LEVEL_STORAGE_CLASS.equals(caller.getClassName())
                && SESSION_REDIRECT_HELPER.equals(caller.getMethodName())
                && SESSION_REDIRECT_HELPER_DESCRIPTOR.equals(caller.getDescriptor())
                && levelStorageClass != null
                && callerClass == levelStorageClass
                && loader != null
                && loader == verifiedKnotLoader()
                && isKnotLoader(loader)
                && levelStorageClass == expectedClass;
        if (!authenticated) {
            throw new SecurityException(
                    "Phase 8 world-path rejection did not originate in verified Knot LevelStorage");
        }
        writeWorldPathRejectionDiagnostic(reason, RAW_STDERR);
        try {
            Runtime.getRuntime().halt(86);
        } catch (Throwable ignored) {
            // Keep the rejection terminal if a SecurityManager or runtime hook denies halt.
        }
        throw new IllegalStateException(reason);
    }

    static void writeWorldPathRejectionDiagnostic(String reason, PrintStream errorStream) {
        try {
            if (errorStream != null) {
                errorStream.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_PATH_REJECTED detail=" + reason);
            }
        } catch (Throwable ignored) {
            // Mod-controlled System.err must never prevent the unconditional halt below.
        }
    }

    private static void requireAuthenticTransformerCallback() {
        java.util.List<StackWalker.StackFrame> frames = CALLER_WALKER.walk(stream -> stream
                .skip(2)
                .filter(frame -> !isReflectionFrame(frame.getClassName()))
                .limit(4)
                .toList());
        if (!isLegacyJvmTransformerCallback(frames) && !isKnotPostMixinTransformerCallback(frames)) {
            throw new SecurityException("Phase 8 Knot loader registration did not originate in the JVM transformer");
        }
    }

    private static boolean isLegacyJvmTransformerCallback(java.util.List<StackWalker.StackFrame> frames) {
        return frames.size() == 4
                && isSystemFrame(frames.get(0),
                        "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer",
                        "registerVerifiedKnotLoader", "(Ljava/lang/ClassLoader;)V")
                && isSystemFrame(frames.get(1),
                        "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer",
                        "transform",
                        "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                                .concat("Ljava/security/ProtectionDomain;[B)[B"))
                && isSystemFrame(frames.get(2), "sun.instrument.TransformerManager", "transform",
                        "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                                .concat("Ljava/security/ProtectionDomain;[B)[B"))
                && isSystemFrame(frames.get(3), "sun.instrument.InstrumentationImpl", "transform",
                        "(Ljava/lang/Module;Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Class;"
                                .concat("Ljava/security/ProtectionDomain;[BZ)[B"));
    }

    private static boolean isKnotPostMixinTransformerCallback(java.util.List<StackWalker.StackFrame> frames) {
        if (frames.size() != 4
                || !isSystemFrame(frames.get(0),
                        "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer",
                        "registerVerifiedKnotLoader", "(Ljava/lang/ClassLoader;)V")
                || !isSystemFrame(frames.get(1),
                        "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer",
                        "transformPostMixinClassFromKnot",
                        "(Ljava/lang/String;[BLjava/lang/ClassLoader;)[B")
                || !isSystemFrame(frames.get(2),
                        "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                        "transformWorldAuthorityClassBytesFromKnot",
                        "(Ljava/lang/Object;Ljava/lang/String;[B)[B")) {
            return false;
        }
        StackWalker.StackFrame knotCaller = frames.get(3);
        if (!KNOT_CLASS_DELEGATE_CLASS.equals(knotCaller.getClassName())
                || !"getPostMixinClassByteArray".equals(knotCaller.getMethodName())
                || !"(Ljava/lang/String;Z)[B".equals(knotCaller.getDescriptor())) {
            return false;
        }
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> delegateClass = Class.forName(KNOT_CLASS_DELEGATE_CLASS, false, systemLoader);
            Class<?> knotLoaderClass = Class.forName(KNOT_CLASS_LOADER_CLASS, false, systemLoader);
            return delegateClass == knotCaller.getDeclaringClass()
                    && delegateClass.getClassLoader() == systemLoader
                    && knotLoaderClass.getClassLoader() == systemLoader
                    && delegateClass.getProtectionDomain() != null
                    && knotLoaderClass.getProtectionDomain() != null
                    && delegateClass.getProtectionDomain().getCodeSource() != null
                    && knotLoaderClass.getProtectionDomain().getCodeSource() != null
                    && delegateClass.getProtectionDomain().getCodeSource().getLocation().equals(
                            knotLoaderClass.getProtectionDomain().getCodeSource().getLocation());
        } catch (ClassNotFoundException failure) {
            return false;
        }
    }

    private static boolean isSystemFrame(
            StackWalker.StackFrame frame, String className, String methodName, String descriptor) {
        return className.equals(frame.getClassName())
                && methodName.equals(frame.getMethodName())
                && descriptor.equals(frame.getDescriptor())
                && frame.getDeclaringClass().getClassLoader() == ClassLoader.getSystemClassLoader();
    }

    private static void requireVerifiedSessionCaller(Object session) {
        ClassLoader loader = session == null ? null : session.getClass().getClassLoader();
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames
                .skip(2)
                .filter(frame -> !isReflectionFrame(frame.getClassName()))
                .findFirst()
                .orElse(null));
        if (loader == null
                || loader != verifiedKnotLoader()
                || !isKnotLoader(loader)
                || session.getClass() != loadClass(LEVEL_STORAGE_SESSION_CLASS, loader)
                || caller == null
                || caller.getDeclaringClass() != loadClass(LEVEL_STORAGE_CLASS, loader)
                || !CREATE_SESSION_DESCRIPTOR.equals(caller.getDescriptor())
                || !"createSession".equals(caller.getMethodName())) {
            throw new SecurityException("Phase 8 redirect receipt did not originate from Knot Session creation");
        }
    }

    private static Path sessionWorldDirectory(Object session) {
        ClassLoader loader = session.getClass().getClassLoader();
        try {
            Class<?> accessor = Class.forName(LEVEL_STORAGE_SESSION_ACCESSOR, true, loader);
            Object levelSave = accessor.getMethod("rsfabric$getDirectory").invoke(session);
            if (levelSave == null) {
                reject("Minecraft Session has no level directory object");
            }
            Object path = levelSave.getClass().getMethod("path").invoke(levelSave);
            if (!(path instanceof Path)) {
                reject("Minecraft Session directory did not expose its backing Path");
            }
            return (Path) path;
        } catch (ReflectiveOperationException error) {
            reject("cannot inspect constructed Minecraft Session directory: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException error) {
            throw new SecurityException("Phase 8 pinned Minecraft class is unavailable: " + name, error);
        }
    }

    private static boolean isReflectionFrame(String className) {
        return className.startsWith("java.lang.reflect.")
                || className.startsWith("jdk.internal.reflect.")
                || className.startsWith("sun.reflect.");
    }

    private static void requirePropertiesUnchanged(Object server) {
        ServerPropertiesReceipt receipt = SERVER_PROPERTIES_RECEIPT.get();
        if (receipt == null) {
            reject("Minecraft startup reached a readiness checkpoint without a properties receipt");
        }
        Object handler = loadedServerPropertiesHandler(server);
        String loadedDigest = effectivePropertiesDigest(handler);
        String handlerDigest = effectiveHandlerDigest(handler);
        String loadedMapDigest = propertiesMapDigest(handler);
        PropertiesSnapshot current = readServerProperties(Path.of("server.properties"));
        if (!receipt.loadedPropertiesDigest().equals(loadedDigest)
                || !receipt.effectiveHandlerDigest().equals(handlerDigest)
                || !loadedMapDigest.equals(current.propertyMapDigest())
                || !receipt.rawSha256().equals(current.sha256())) {
            reject("server.properties changed after Minecraft loaded its startup settings");
        }
        requireDerivedSettingsMatchNormalizedProperties(handler);
    }

    private static Object loadedServerPropertiesHandler(Object server) {
        if (server == null || !DEDICATED_SERVER_CLASS.equals(server.getClass().getName())) {
            reject("server properties receipt requires the pinned MinecraftDedicatedServer class");
        }
        ClassLoader loader = server.getClass().getClassLoader();
        try {
            if (loader == null || loader != verifiedKnotLoader() || !isKnotLoader(loader)) {
                reject("Minecraft server properties require the authenticated Knot class loader");
            }
            Class<?> serverType = loadClass(DEDICATED_SERVER_CLASS, loader);
            Class<?> propertiesLoaderType = loadClass(SERVER_PROPERTIES_LOADER_CLASS, loader);
            Class<?> handlerType = loadClass(SERVER_PROPERTIES_HANDLER_CLASS, loader);
            Field loaderField = serverType.getDeclaredField("propertiesLoader");
            if (server.getClass() != serverType
                    || loaderField.getDeclaringClass() != serverType
                    || loaderField.getType() != propertiesLoaderType
                    || Modifier.isStatic(loaderField.getModifiers())
                    || !Modifier.isFinal(loaderField.getModifiers())) {
                reject("Minecraft dedicated-server propertiesLoader field differs from the pinned 1.20.1 layout");
            }
            loaderField.setAccessible(true);
            Object propertiesLoader = loaderField.get(server);
            if (!isExactClassFromLoader(propertiesLoader, SERVER_PROPERTIES_LOADER_CLASS, loader)) {
                reject("Minecraft dedicated server has no loaded properties loader");
            }
            var getter = propertiesLoaderType.getDeclaredMethod("getPropertiesHandler");
            if (getter.getParameterCount() != 0 || getter.getReturnType() != handlerType) {
                reject("Minecraft ServerPropertiesLoader handler accessor differs from the pinned 1.20.1 layout");
            }
            Object handler = getter.invoke(propertiesLoader);
            if (!isExactClassFromLoader(handler, SERVER_PROPERTIES_HANDLER_CLASS, loader)) {
                reject("Minecraft dedicated server has no active properties handler");
            }
            return handler;
        } catch (ReflectiveOperationException error) {
            reject("cannot read Minecraft's active server.properties handler: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static void requireDedicatedServerCaller(Object server, String methodName, String descriptor) {
        StackWalker.StackFrame caller = dedicatedServerCallerFrame(methodName, descriptor);
        ClassLoader loader = server == null ? null : server.getClass().getClassLoader();
        if (server == null
                || caller.getDeclaringClass() != server.getClass()
                || loader == null
                || loader != verifiedKnotLoader()) {
            String callerDescription = caller.getClassName() + "." + caller.getMethodName() + caller.getDescriptor();
            throw new SecurityException(
                    "Phase 8 readiness callback did not originate in authenticated Knot Minecraft: caller="
                            + callerDescription);
        }
    }

    private static void requireDedicatedServerCallerFrame(String methodName, String descriptor) {
        dedicatedServerCallerFrame(methodName, descriptor);
    }

    private static StackWalker.StackFrame dedicatedServerCallerFrame(String methodName, String descriptor) {
        StackWalker.StackFrame caller = CALLER_WALKER.walk(frames -> frames
                .filter(frame -> {
                    String name = frame.getClassName();
                    return !Phase8ServerReadinessBridge.class.getName().equals(name)
                            && !name.startsWith(Phase8ServerReadinessBridge.class.getName() + "$")
                            && !name.startsWith("java.lang.StackWalker")
                            && !name.startsWith("java.lang.reflect.")
                            && !name.startsWith("jdk.internal.reflect.")
                            && !name.startsWith("sun.reflect.")
                            && !name.startsWith("java.lang.invoke.")
                            && !name.startsWith("jdk.internal.invoke.");
                })
                .findFirst()
                .orElse(null));
        if (caller == null
                || !SERVER_CLASS.equals(caller.getClassName())
                || !methodName.equals(caller.getMethodName())
                || !descriptor.equals(caller.getDescriptor())
                || caller.getDeclaringClass().getClassLoader() != verifiedKnotLoader()
                || !isKnotLoader(verifiedKnotLoader())) {
            String callerDescription = caller == null
                    ? "<missing>"
                    : caller.getClassName() + "." + caller.getMethodName() + caller.getDescriptor();
            throw new SecurityException(
                    "Phase 8 readiness callback did not originate in authenticated Knot Minecraft: caller="
                            + callerDescription);
        }
        return caller;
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
        return VERIFIED_KNOT_LOADER.get();
    }

    private static PropertiesSnapshot readServerProperties(Path path) {
        try {
            BasicFileAttributes before;
            try {
                before = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException error) {
                return new PropertiesSnapshot(
                        MISSING_PROPERTIES_SHA256,
                        minecraftEffectivePropertiesMapDigest(new Properties(), verifiedKnotLoader()));
            }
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
            Properties properties = loadProperties(bytes);
            return new PropertiesSnapshot(
                    sha256(bytes), minecraftEffectivePropertiesMapDigest(properties, verifiedKnotLoader()));
        } catch (IOException error) {
            reject("cannot read bounded server.properties readiness snapshot: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static String minecraftEffectivePropertiesMapDigest(Properties properties, ClassLoader loader) {
        if (loader == null || loader != verifiedKnotLoader() || !isKnotLoader(loader)) {
            reject("server.properties normalization requires the verified Minecraft Knot loader");
        }
        try {
            Class<?> handlerClass = Class.forName(SERVER_PROPERTIES_HANDLER_CLASS, true, loader);
            Object handler = handlerClass.getConstructor(Properties.class).newInstance(properties);
            return propertiesMapDigest(handler);
        } catch (ReflectiveOperationException | LinkageError error) {
            reject("cannot normalize server.properties using Minecraft 1.20.1: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static String effectivePropertiesDigest(Object handler) {
        Properties properties = propertiesFromHandler(handler);
        try {
            return canonicalDigest(
                    properties,
                    announcePlayerAchievements(handler),
                    effectiveResourcePackSha1(handler));
        } catch (ReflectiveOperationException | LinkageError error) {
            reject("cannot read Minecraft server.properties derived settings: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static String effectiveHandlerDigest(Object handler) {
        Properties properties = propertiesFromHandler(handler);
        try {
            return canonicalPropertiesDigest(
                    properties,
                    HANDLER_DIGEST_DOMAIN,
                    announcePlayerAchievements(handler),
                    effectiveResourcePackSha1(handler),
                    effectiveHandlerFields(handler),
                    true,
                    true);
        } catch (ReflectiveOperationException | LinkageError error) {
            reject("cannot attest Minecraft's derived server-properties fields: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static String propertiesMapDigest(Object handler) {
        return canonicalPropertiesMapDigest(propertiesFromHandler(handler));
    }

    private static Properties propertiesFromHandler(Object handler) {
        if (handler == null || !SERVER_PROPERTIES_HANDLER_CLASS.equals(handler.getClass().getName())) {
            reject("server.properties normalization returned an unexpected handler class");
        }
        ClassLoader loader = handler.getClass().getClassLoader();
        try {
            Class<?> baseType = loadClass(ABSTRACT_PROPERTIES_HANDLER_CLASS, loader);
            Field propertiesField = baseType.getDeclaredField("properties");
            if (!baseType.isAssignableFrom(handler.getClass())
                    || propertiesField.getType() != Properties.class
                    || Modifier.isStatic(propertiesField.getModifiers())
                    || !Modifier.isFinal(propertiesField.getModifiers())) {
                reject("Minecraft AbstractPropertiesHandler map field differs from the pinned 1.20.1 layout");
            }
            propertiesField.setAccessible(true);
            Object value = propertiesField.get(handler);
            if (!(value instanceof Properties)) {
                reject("Minecraft server.properties handler returned no effective Properties map");
            }
            Properties properties = new Properties();
            synchronized (value) {
                properties.putAll((Properties) value);
            }
            return properties;
        } catch (ReflectiveOperationException | LinkageError error) {
            reject("cannot read Minecraft server.properties map: " + error.getClass().getName());
            throw new AssertionError("Phase 8 rejection returned unexpectedly", error);
        }
    }

    private static void requireDerivedSettingsMatchNormalizedProperties(Object handler) {
        Properties actualProperties = propertiesFromHandler(handler);
        ClassLoader loader = handler.getClass().getClassLoader();
        try {
            Class<?> handlerType = loadClass(SERVER_PROPERTIES_HANDLER_CLASS, loader);
            boolean compareGeneratorSeed = generatorSeedWasConfigured(actualProperties, loader);
            Object normalizedHandler = handlerType.getConstructor(Properties.class)
                    .newInstance(copyProperties(actualProperties));
            if (normalizedHandler.getClass() != handlerType) {
                reject("Minecraft server.properties normalization returned an unexpected handler class");
            }
            for (Field field : handlerType.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
                field.setAccessible(true);
                if (!sameEffectiveSetting(
                        field.get(handler), field.get(normalizedHandler), compareGeneratorSeed)) {
                    reject("Minecraft derived server setting differs from its pinned properties normalization: "
                            + field.getName());
                }
            }
        } catch (ReflectiveOperationException | LinkageError error) {
            reject("cannot verify Minecraft's derived server.properties settings: " + error.getClass().getName());
        }
    }

    static boolean generatorSeedWasConfigured(Properties properties, ClassLoader loader) {
        if (properties == null || loader == null) {
            reject("generator seed normalization requires Minecraft properties and a class loader");
        }
        try {
            Class<?> generatorOptions = loadClass(GENERATOR_OPTIONS_CLASS, loader);
            Object parsed = generatorOptions.getMethod("parseSeed", String.class)
                    .invoke(null, properties.getProperty("level-seed", ""));
            if (!(parsed instanceof OptionalLong seed)) {
                reject("Minecraft GeneratorOptions returned an invalid parsed level seed");
            }
            return ((OptionalLong) parsed).isPresent();
        } catch (ReflectiveOperationException | LinkageError error) {
            reject("cannot normalize Minecraft level seed: " + error.getClass().getName());
            return false;
        }
    }

    private static boolean sameEffectiveSetting(
            Object actual, Object expected, boolean compareGeneratorSeed) throws ReflectiveOperationException {
        if (actual == expected) return true;
        if (actual == null || expected == null || actual.getClass() != expected.getClass()) return false;
        if (actual instanceof Optional<?> actualOptional && expected instanceof Optional<?> expectedOptional) {
            return actualOptional.isEmpty() == expectedOptional.isEmpty()
                    && (actualOptional.isEmpty()
                            || sameEffectiveSetting(
                                    actualOptional.get(), expectedOptional.get(), compareGeneratorSeed));
        }
        String className = actual.getClass().getName();
        if (SERVER_PROPERTY_ACCESSOR_CLASS.equals(className)) {
            return java.util.Objects.deepEquals(actual.getClass().getMethod("get").invoke(actual),
                    expected.getClass().getMethod("get").invoke(expected));
        }
        if (GENERATOR_OPTIONS_CLASS.equals(className)) {
            return (!compareGeneratorSeed
                            || java.util.Objects.equals(invoke(actual, "getSeed"), invoke(expected, "getSeed")))
                    && java.util.Objects.equals(
                            invoke(actual, "shouldGenerateStructures"),
                            invoke(expected, "shouldGenerateStructures"))
                    && java.util.Objects.equals(invoke(actual, "hasBonusChest"), invoke(expected, "hasBonusChest"))
                    && java.util.Objects.equals(
                            invoke(actual, "isLegacyCustomizedType"),
                            invoke(expected, "isLegacyCustomizedType"))
                    && java.util.Objects.deepEquals(
                            declaredField(actual, "legacyCustomOptions"),
                            declaredField(expected, "legacyCustomOptions"));
        }
        if (DATA_PACK_SETTINGS_CLASS.equals(className)) {
            return java.util.Objects.deepEquals(invoke(actual, "getEnabled"), invoke(expected, "getEnabled"))
                    && java.util.Objects.deepEquals(invoke(actual, "getDisabled"), invoke(expected, "getDisabled"));
        }
        if (SERVER_WORLD_GEN_PROPERTIES_CLASS.equals(className)) {
            return java.util.Objects.deepEquals(
                            invoke(actual, "generatorSettings"), invoke(expected, "generatorSettings"))
                    && java.util.Objects.equals(invoke(actual, "levelType"), invoke(expected, "levelType"));
        }
        if (SERVER_RESOURCE_PACK_PROPERTIES_CLASS.equals(className)) {
            return java.util.Objects.equals(invoke(actual, "url"), invoke(expected, "url"))
                    && java.util.Objects.equals(invoke(actual, "hash"), invoke(expected, "hash"))
                    && java.util.Objects.equals(invoke(actual, "isRequired"), invoke(expected, "isRequired"))
                    && sameText(invoke(actual, "prompt"), invoke(expected, "prompt"));
        }
        return java.util.Objects.deepEquals(actual, expected);
    }

    private static Object invoke(Object receiver, String methodName) throws ReflectiveOperationException {
        return receiver.getClass().getMethod(methodName).invoke(receiver);
    }

    private static Object declaredField(Object receiver, String fieldName) throws ReflectiveOperationException {
        Field field = receiver.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.get(receiver);
    }

    private static boolean sameText(Object actual, Object expected) throws ReflectiveOperationException {
        if (actual == expected) return true;
        if (actual == null || expected == null) return false;
        if (java.util.Objects.deepEquals(actual, expected)) return true;
        return java.util.Objects.equals(invoke(actual, "getString"), invoke(expected, "getString"))
                && java.util.Objects.equals(
                        String.valueOf(invoke(actual, "getStyle")),
                        String.valueOf(invoke(expected, "getStyle")));
    }

    private static Properties copyProperties(Properties source) {
        Properties copy = new Properties();
        synchronized (source) {
            copy.putAll(source);
        }
        return copy;
    }

    private static String effectiveHandlerFields(Object handler) throws ReflectiveOperationException {
        Field[] fields = handler.getClass().getDeclaredFields();
        Arrays.sort(fields, Comparator.comparing(Field::getName));
        StringBuilder canonical = new StringBuilder();
        for (Field field : fields) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) continue;
            field.setAccessible(true);
            String name = field.getName();
            String type = field.getType().getName();
            String value = String.valueOf(field.get(handler));
            canonical.append(name.length()).append(':').append(name)
                    .append(type.length()).append(':').append(type)
                    .append(value.length()).append(':').append(value);
        }
        return canonical.toString();
    }

    private static Boolean announcePlayerAchievements(Object handler) throws ReflectiveOperationException {
        Object value = handler.getClass().getField("announcePlayerAchievements").get(handler);
        if (value == null || value instanceof Boolean) {
            return (Boolean) value;
        }
        reject("Minecraft returned an invalid deprecated achievement setting");
        throw new AssertionError("Phase 8 rejection returned unexpectedly");
    }

    private static String effectiveResourcePackSha1(Object handler) throws ReflectiveOperationException {
        Object value = handler.getClass().getField("serverResourcePackProperties").get(handler);
        if (!(value instanceof Optional<?>)) {
            reject("Minecraft returned no optional server resource-pack properties");
            throw new AssertionError("Phase 8 rejection returned unexpectedly");
        }
        Optional<?> properties = (Optional<?>) value;
        if (properties.isEmpty()) {
            return "";
        }
        Object resourcePack = properties.get();
        if (resourcePack == null || !SERVER_RESOURCE_PACK_PROPERTIES_CLASS.equals(resourcePack.getClass().getName())) {
            reject("Minecraft returned an unexpected server resource-pack properties class");
        }
        Object sha1 = resourcePack.getClass().getMethod("hash").invoke(resourcePack);
        if (sha1 instanceof String valueSha1) {
            return valueSha1;
        }
        reject("Minecraft returned an invalid effective resource-pack hash");
        throw new AssertionError("Phase 8 rejection returned unexpectedly");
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

    static String canonicalDigest(
            Properties properties, Boolean announcePlayerAchievements, String effectiveResourcePackSha1) {
        return canonicalPropertiesDigest(
                properties,
                DIGEST_DOMAIN,
                announcePlayerAchievements,
                effectiveResourcePackSha1,
                "",
                true,
                false);
    }

    static String canonicalDigest(
            Properties properties,
            Boolean announcePlayerAchievements,
            String effectiveResourcePackSha1,
            String effectiveHandlerFields) {
        return canonicalPropertiesDigest(
                properties,
                DIGEST_DOMAIN,
                announcePlayerAchievements,
                effectiveResourcePackSha1,
                effectiveHandlerFields,
                true,
                true);
    }

    private static String canonicalPropertiesMapDigest(Properties properties) {
        return canonicalPropertiesDigest(properties, MAP_DIGEST_DOMAIN, null, "", "", false, false);
    }

    private static String canonicalPropertiesDigest(
            Properties properties,
            String domain,
            Boolean announcePlayerAchievements,
            String effectiveResourcePackSha1,
            String effectiveHandlerFields,
            boolean includeMinecraftSemantics,
            boolean includeHandlerFields) {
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
            digest.update(domain.getBytes(StandardCharsets.US_ASCII));
            updateLittleEndianLong(digest, ordered.size());
            for (Map.Entry<String, String> entry : ordered.entrySet()) {
                updateUtf16Field(digest, entry.getKey());
                updateUtf16Field(digest, entry.getValue());
            }
            if (includeMinecraftSemantics) {
                digest.update((byte) 1);
                digest.update((byte) (announcePlayerAchievements == null
                        ? 0
                        : announcePlayerAchievements ? 2 : 1));
                updateUtf16Field(digest, effectiveResourcePackSha1);
                if (includeHandlerFields) {
                    updateUtf16Field(digest, effectiveHandlerFields);
                }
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
        if (Boolean.TRUE.equals(POST_LOAD_VALIDATION.get())) {
            throw new PostLoadReadinessRejection(message);
        }
        writeBestEffortDiagnostic("RS_FABRIC_PHASE8_SERVER_PROPERTIES_REJECTED reason=" + message, System.err);
        try {
            Runtime.getRuntime().halt(86);
        } catch (Throwable ignored) {
            // The exception below keeps the startup path rejected if process termination is denied.
        }
        throw new IllegalStateException(message);
    }

    static void writeBestEffortDiagnostic(String message, PrintStream errorStream) {
        try {
            if (errorStream != null) {
                errorStream.println(message);
                errorStream.flush();
            }
        } catch (Throwable ignored) {
            // Mod-controlled stderr is diagnostic only and must not bypass startup rejection.
        }
    }

    private record PropertiesSnapshot(String sha256, String propertyMapDigest) {}

    private record ServerPropertiesReceipt(
            String loadedPropertiesDigest, String effectiveHandlerDigest, String rawSha256) {}

    private static final class PostLoadReadinessRejection extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private PostLoadReadinessRejection(String message) {
            super(message);
        }
    }
}
