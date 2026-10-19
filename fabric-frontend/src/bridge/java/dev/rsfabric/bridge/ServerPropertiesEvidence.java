package dev.rsfabric.bridge;

import static dev.rsfabric.bridge.FullJavaReadinessProtocol.Capability.EFFECTIVE_PROPERTIES;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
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
    private static final String INTERMEDIARY_SERVER_PROPERTIES_LOADER_CLASS = "net.minecraft.class_3807";
    private static final String INTERMEDIARY_SERVER_PROPERTIES_HANDLER_CLASS = "net.minecraft.class_3806";
    private static final String INTERMEDIARY_ABSTRACT_PROPERTIES_HANDLER_CLASS = "net.minecraft.class_3808";
    private static final String MINECRAFT_MAIN_CLASS = "net.minecraft.server.Main";
    private static final String OBSERVER_AGENT_CLASS = "dev.rsfabric.frontend.observer.PostMixinObserverAgent";
    private static final String SERVER_PROPERTIES_INPUT_FD_PROPERTY =
            "rsfabric.serverPropertiesInputFd";
    private static final StackWalker SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
    private static final AtomicReference<ClassLoader> SERVER_PROPERTIES_EVIDENCE_SYSTEM_PROPERTIES_LOADER =
            new AtomicReference<>();
    private static final AtomicReference<ClassLoader> SERVER_PROPERTIES_EVIDENCE_KNOT_PROPERTIES_LOADER =
            new AtomicReference<>();
    private static final AtomicReference<ClassLoader> SERVER_PROPERTIES_EVIDENCE_SYSTEM_MAIN_LOADER =
            new AtomicReference<>();
    private static final AtomicReference<ClassLoader> SERVER_PROPERTIES_EVIDENCE_KNOT_MAIN_LOADER =
            new AtomicReference<>();
    private static final AtomicReference<RawServerPropertiesInput> SERVER_PROPERTIES_EVIDENCE_INPUT =
            new AtomicReference<>();
    private static final AtomicBoolean SERVER_PROPERTIES_EVIDENCE_INPUT_VERIFIED = new AtomicBoolean();
    private static final AtomicInteger SERVER_PROPERTIES_EVIDENCE_STATE = new AtomicInteger();
    private record ServerPropertiesSymbols(
            String loaderClass,
            String loaderStoreMethod,
            String handlerClass,
            String abstractHandlerClass,
            String loaderHandlerField,
            String propertiesField) {}

    private static final ServerPropertiesSymbols NAMED_PROPERTIES_SYMBOLS = new ServerPropertiesSymbols(
            SERVER_PROPERTIES_LOADER_CLASS, "store", SERVER_PROPERTIES_HANDLER_CLASS,
            ABSTRACT_PROPERTIES_HANDLER_CLASS, "propertiesHandler", "properties");
    private static final ServerPropertiesSymbols INTERMEDIARY_PROPERTIES_SYMBOLS = new ServerPropertiesSymbols(
            INTERMEDIARY_SERVER_PROPERTIES_LOADER_CLASS, "method_16719",
            INTERMEDIARY_SERVER_PROPERTIES_HANDLER_CLASS, INTERMEDIARY_ABSTRACT_PROPERTIES_HANDLER_CLASS,
            "field_16847", "field_16848");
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

    /** Records only the system or exact Knot loader that defined a fingerprint-pinned properties class. */
    public static void registerServerPropertiesEvidencePropertiesLoader(ClassLoader loader) {
        requirePropertiesTransformerCaller();
        boolean systemLoader = loader == ClassLoader.getSystemClassLoader();
        if (!systemLoader && !isTrustedKnotLoader(loader)) {
            throw new SecurityException("server-properties evidence class used an untrusted defining loader");
        }
        AtomicReference<ClassLoader> slot = systemLoader
                ? SERVER_PROPERTIES_EVIDENCE_SYSTEM_PROPERTIES_LOADER
                : SERVER_PROPERTIES_EVIDENCE_KNOT_PROPERTIES_LOADER;
        ClassLoader current = slot.get();
        if (current == null) {
            if (!slot.compareAndSet(null, loader)) {
                current = slot.get();
            } else {
                current = loader;
            }
        }
        if (current != loader) {
            throw new SecurityException("the fingerprint-pinned server-properties defining loader changed");
        }
        AtomicReference<ClassLoader> mainSlot = systemLoader
                ? SERVER_PROPERTIES_EVIDENCE_SYSTEM_MAIN_LOADER
                : SERVER_PROPERTIES_EVIDENCE_KNOT_MAIN_LOADER;
        ClassLoader pinnedMainLoader = mainSlot.get();
        if (pinnedMainLoader != null && pinnedMainLoader != loader) {
            throw new SecurityException("Minecraft Main and server properties used different defining loaders");
        }
    }

    /** Records the exact system and/or Knot loader used by a fingerprint-pinned Minecraft Main class. */
    public static void registerServerPropertiesEvidenceMainLoader(ClassLoader loader) {
        requirePropertiesTransformerCaller();
        boolean systemLoader = loader == ClassLoader.getSystemClassLoader();
        if (!systemLoader && !isTrustedKnotLoader(loader)) {
            throw new SecurityException("Minecraft Main used an untrusted class loader");
        }
        if (!systemLoader) {
            ClassLoader propertiesLoader = SERVER_PROPERTIES_EVIDENCE_KNOT_PROPERTIES_LOADER.get();
            if (propertiesLoader != null && propertiesLoader != loader) {
                throw new SecurityException("Minecraft Main and server properties used different Knot loaders");
            }
        } else {
            ClassLoader propertiesLoader = SERVER_PROPERTIES_EVIDENCE_SYSTEM_PROPERTIES_LOADER.get();
            if (propertiesLoader != null && propertiesLoader != loader) {
                throw new SecurityException("Minecraft Main and server properties used different system loaders");
            }
        }
        AtomicReference<ClassLoader> slot = systemLoader
                ? SERVER_PROPERTIES_EVIDENCE_SYSTEM_MAIN_LOADER
                : SERVER_PROPERTIES_EVIDENCE_KNOT_MAIN_LOADER;
        ClassLoader current = slot.get();
        if (current == null) {
            if (!slot.compareAndSet(null, loader)) {
                current = slot.get();
            } else {
                current = loader;
            }
        }
        if (current != loader) {
            throw new SecurityException("the fingerprint-pinned Minecraft Main loader changed during startup");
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

    private static ServerPropertiesSymbols serverPropertiesSymbols(String loaderClassName) {
        if (SERVER_PROPERTIES_LOADER_CLASS.equals(loaderClassName)) return NAMED_PROPERTIES_SYMBOLS;
        if (INTERMEDIARY_SERVER_PROPERTIES_LOADER_CLASS.equals(loaderClassName)) {
            return INTERMEDIARY_PROPERTIES_SYMBOLS;
        }
        throw new SecurityException("server-properties loader used an unrecognized Minecraft symbol mapping");
    }

    private static boolean isSupportedServerPropertiesClassName(String className) {
        return SERVER_PROPERTIES_LOADER_CLASS.equals(className)
                || INTERMEDIARY_SERVER_PROPERTIES_LOADER_CLASS.equals(className);
    }

    private static boolean isExpectedMinecraftPropertiesFrame(
            StackWalker.StackFrame frame, String namedClass, String namedMethod, String descriptor) {
        if (frame == null) return false;
        if (namedClass.equals(frame.getClassName()) && namedMethod.equals(frame.getMethodName())) {
            return descriptor.equals(frame.getDescriptor());
        }
        if (ABSTRACT_PROPERTIES_HANDLER_CLASS.equals(namedClass)
                && "loadProperties".equals(namedMethod)
                && INTERMEDIARY_ABSTRACT_PROPERTIES_HANDLER_CLASS.equals(frame.getClassName())
                && "method_16727".equals(frame.getMethodName())) {
            return descriptor.equals(frame.getDescriptor());
        }
        if (SERVER_PROPERTIES_LOADER_CLASS.equals(namedClass)
                && "store".equals(namedMethod)
                && INTERMEDIARY_SERVER_PROPERTIES_LOADER_CLASS.equals(frame.getClassName())
                && "method_16719".equals(frame.getMethodName())) {
            return descriptor.equals(frame.getDescriptor());
        }
        return false;
    }

    private static boolean isKnotDefinedBridge() {
        ClassLoader definingLoader = ServerPropertiesEvidence.class.getClassLoader();
        return definingLoader != ClassLoader.getSystemClassLoader() && isTrustedKnotLoader(definingLoader);
    }

    private static void requireKnotBridgeEntryPoint(
            String bridgeMethod,
            String bridgeDescriptor,
            String minecraftClass,
            String minecraftMethod,
            String minecraftDescriptor) {
        List<StackWalker.StackFrame> callers = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.limit(3).toList());
        ClassLoader knotLoader = ServerPropertiesEvidence.class.getClassLoader();
        if (callers.size() != 3
                || callers.get(0).getDeclaringClass() != ServerPropertiesEvidence.class
                || !"requireKnotBridgeEntryPoint".equals(callers.get(0).getMethodName())
                || callers.get(1).getDeclaringClass() != ServerPropertiesEvidence.class
                || !bridgeMethod.equals(callers.get(1).getMethodName())
                || !bridgeDescriptor.equals(callers.get(1).getDescriptor())
                || callers.get(2).getDeclaringClass().getClassLoader() != knotLoader
                || !isTrustedKnotLoader(knotLoader)
                || !isExpectedMinecraftPropertiesFrame(
                        callers.get(2), minecraftClass, minecraftMethod, minecraftDescriptor)) {
            throw new SecurityException("Knot-visible server-properties bridge was called outside pinned Minecraft");
        }
    }

    private static boolean isObserverCallbackFrame(
            StackWalker.StackFrame frame, String methodName, String descriptor) {
        return frame != null
                && OBSERVER_AGENT_CLASS.equals(frame.getClassName())
                && frame.getDeclaringClass().getClassLoader() == ClassLoader.getSystemClassLoader()
                && methodName.equals(frame.getMethodName())
                && descriptor.equals(frame.getDescriptor());
    }

    private static boolean isMinecraftFrame(
            StackWalker.StackFrame frame, String className, String methodName, String descriptor) {
        return isExpectedMinecraftPropertiesFrame(frame, className, methodName, descriptor);
    }

    private static boolean isKnotBridgeFrame(
            StackWalker.StackFrame frame, String methodName, String descriptor) {
        return frame != null
                && ServerPropertiesEvidence.class.getName().equals(frame.getClassName())
                && isTrustedKnotLoader(frame.getDeclaringClass().getClassLoader())
                && methodName.equals(frame.getMethodName())
                && descriptor.equals(frame.getDescriptor());
    }

    private static boolean isKnotAgentDelegateFrame(StackWalker.StackFrame frame) {
        return frame != null
                && ServerPropertiesEvidence.class.getName().equals(frame.getClassName())
                && isTrustedKnotLoader(frame.getDeclaringClass().getClassLoader())
                && "invokeSystemObserverAgent".equals(frame.getMethodName())
                && "(Ljava/lang/String;[Ljava/lang/Class;[Ljava/lang/Object;)Ljava/lang/Object;"
                        .equals(frame.getDescriptor());
    }

    private static Object invokeSystemObserverAgent(String methodName, Class<?>[] parameterTypes, Object... arguments)
            throws IOException {
        try {
            ClassLoader systemLoader = ClassLoader.getSystemClassLoader();
            Class<?> agentType = Class.forName(OBSERVER_AGENT_CLASS, true, systemLoader);
            if (agentType.getClassLoader() != systemLoader) {
                throw new SecurityException("observer callback was not defined by the system class loader");
            }
            Method callback = agentType.getMethod(methodName, parameterTypes);
            return callback.invoke(null, arguments);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof IOException ioError) throw ioError;
            if (cause instanceof RuntimeException runtimeError) throw runtimeError;
            if (cause instanceof Error fatalError) throw fatalError;
            throw new IllegalStateException("observer callback failed", cause);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("system observer callback is unavailable", error);
        }
    }

    private static boolean isRegisteredPropertiesLoader(ClassLoader loader) {
        return loader != null
                && (loader == SERVER_PROPERTIES_EVIDENCE_SYSTEM_PROPERTIES_LOADER.get()
                        || loader == SERVER_PROPERTIES_EVIDENCE_KNOT_PROPERTIES_LOADER.get());
    }

    private static String describeLoader(ClassLoader loader) {
        if (loader == null) return "bootstrap";
        return loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader))
                + (loader == ClassLoader.getSystemClassLoader() ? "[system]" : "");
    }

    /** Supplies Minecraft with the exact bounded bytes whose raw hash Rust authorized. */
    public static InputStream openServerPropertiesEvidenceInputStream(Path path, OpenOption[] options)
            throws IOException {
        if (isKnotDefinedBridge()) {
            requireKnotBridgeEntryPoint(
                    "openServerPropertiesEvidenceInputStream",
                    "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;",
                    ABSTRACT_PROPERTIES_HANDLER_CLASS,
                    "loadProperties",
                    "(Ljava/nio/file/Path;)Ljava/util/Properties;");
            return (InputStream) invokeSystemObserverAgent(
                    "openServerPropertiesEvidenceInputStream",
                    new Class<?>[] {Path.class, OpenOption[].class}, path, options);
        }
        requirePropertiesInputCaller(
                "openServerPropertiesEvidenceInputStream",
                "(Ljava/nio/file/Path;[Ljava/nio/file/OpenOption;)Ljava/io/InputStream;");
        if (options == null || options.length != 0) {
            throw new SecurityException("pinned Minecraft server.properties input must use the default read options");
        }
        return new ByteArrayInputStream(serverPropertiesEvidenceInput(path).bytes());
    }

    /** Supplies Minecraft's ISO-8859-1 fallback from the same immutable input snapshot. */
    public static BufferedReader openServerPropertiesEvidenceReader(Path path, Charset charset)
            throws IOException {
        if (isKnotDefinedBridge()) {
            requireKnotBridgeEntryPoint(
                    "openServerPropertiesEvidenceReader",
                    "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;",
                    ABSTRACT_PROPERTIES_HANDLER_CLASS,
                    "loadProperties",
                    "(Ljava/nio/file/Path;)Ljava/util/Properties;");
            return (BufferedReader) invokeSystemObserverAgent(
                    "openServerPropertiesEvidenceReader",
                    new Class<?>[] {Path.class, Charset.class}, path, charset);
        }
        requirePropertiesInputCaller(
                "openServerPropertiesEvidenceReader",
                "(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)Ljava/io/BufferedReader;");
        if (charset != StandardCharsets.ISO_8859_1) {
            throw new SecurityException("pinned Minecraft properties fallback must use ISO-8859-1");
        }
        return new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(serverPropertiesEvidenceInput(path).bytes()), charset));
    }

    private static void requirePropertiesInputCaller(String callbackMethod, String callbackDescriptor) {
        List<StackWalker.StackFrame> callers = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.limit(6).toList());
        boolean delegatedThroughKnotBridge = callers.size() == 6
                && isObserverCallbackFrame(
                        callers.get(2),
                        "openServerPropertiesEvidenceInputStream".equals(callbackMethod)
                                ? "openServerPropertiesEvidenceInputStream"
                                : "openServerPropertiesEvidenceReader",
                        callbackDescriptor)
                && isKnotAgentDelegateFrame(callers.get(3))
                && isKnotBridgeFrame(callers.get(4), callbackMethod, callbackDescriptor);
        boolean directSystemBridgeCall = callers.size() >= 3
                && isMinecraftFrame(
                        callers.get(2), ABSTRACT_PROPERTIES_HANDLER_CLASS, "loadProperties",
                        "(Ljava/nio/file/Path;)Ljava/util/Properties;");
        StackWalker.StackFrame minecraftCaller = directSystemBridgeCall
                ? callers.get(2)
                : delegatedThroughKnotBridge ? callers.get(5) : null;
        ClassLoader minecraftLoader = minecraftCaller == null
                ? null
                : minecraftCaller.getDeclaringClass().getClassLoader();
        boolean authenticatedBridgeCall = directSystemBridgeCall || delegatedThroughKnotBridge;
        if (!authenticatedBridgeCall
                || callers.get(0).getDeclaringClass() != ServerPropertiesEvidence.class
                || !"requirePropertiesInputCaller".equals(callers.get(0).getMethodName())
                || !"(Ljava/lang/String;Ljava/lang/String;)V".equals(callers.get(0).getDescriptor())
                || callers.get(1).getDeclaringClass() != ServerPropertiesEvidence.class
                || !callbackMethod.equals(callers.get(1).getMethodName())
                || !callbackDescriptor.equals(callers.get(1).getDescriptor())
                || !isRegisteredPropertiesLoader(minecraftLoader)
                || !isExpectedMinecraftPropertiesFrame(
                        minecraftCaller, ABSTRACT_PROPERTIES_HANDLER_CLASS, "loadProperties",
                        "(Ljava/nio/file/Path;)Ljava/util/Properties;")) {
            throw new SecurityException("server.properties bytes were requested outside Minecraft's pinned loader"
                    + " (callerLoader=" + describeLoader(minecraftLoader)
                    + ", bridgeLoader=" + describeLoader(ServerPropertiesEvidence.class.getClassLoader())
                    + ", systemPropertiesLoader="
                    + describeLoader(SERVER_PROPERTIES_EVIDENCE_SYSTEM_PROPERTIES_LOADER.get())
                    + ", knotPropertiesLoader="
                    + describeLoader(SERVER_PROPERTIES_EVIDENCE_KNOT_PROPERTIES_LOADER.get())
                    + ", frames=" + describeFrames(callers) + ")");
        }
    }

    private static String describeFrames(List<StackWalker.StackFrame> frames) {
        return frames.stream()
                .map(frame -> frame.getClassName() + "." + frame.getMethodName()
                        + frame.getDescriptor() + "@"
                        + describeLoader(frame.getDeclaringClass().getClassLoader()))
                .collect(java.util.stream.Collectors.joining(" <- "));
    }

    private static RawServerPropertiesInput serverPropertiesEvidenceInput(Path path) throws IOException {
        Path expectedPath = expectedServerPropertiesPath();
        if (!path.toAbsolutePath().normalize().equals(expectedPath)) {
            throw new SecurityException("Minecraft attempted to read an unexpected server.properties path");
        }
        RawServerPropertiesInput observed = captureAuthorizedServerPropertiesInput(path);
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
        if (isKnotDefinedBridge()) {
            requireKnotBridgeEntryPoint(
                    "reportServerPropertiesEvidenceV2",
                    "(Ljava/lang/Object;)V",
                    SERVER_PROPERTIES_LOADER_CLASS,
                    "store",
                    "()V");
            try {
                invokeSystemObserverAgent(
                        "reportServerPropertiesEvidenceV2", new Class<?>[] {Object.class}, propertiesLoader);
            } catch (IOException error) {
                throw new IllegalStateException("system observer receipt callback raised an I/O error", error);
            }
            return;
        }
        List<StackWalker.StackFrame> callers = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.limit(6).toList());
        ClassLoader propertiesLoaderClassLoader = propertiesLoader == null
                ? null
                : propertiesLoader.getClass().getClassLoader();
        boolean supportedPropertiesLoader = propertiesLoader != null
                && isSupportedServerPropertiesClassName(propertiesLoader.getClass().getName());
        ServerPropertiesSymbols symbols = supportedPropertiesLoader
                ? serverPropertiesSymbols(propertiesLoader.getClass().getName())
                : null;
        boolean delegatedThroughKnotBridge = callers.size() == 6
                && isObserverCallbackFrame(
                        callers.get(1), "reportServerPropertiesEvidenceV2", "(Ljava/lang/Object;)V")
                && isKnotAgentDelegateFrame(callers.get(2))
                && isKnotBridgeFrame(
                        callers.get(3), "reportServerPropertiesEvidenceV2", "(Ljava/lang/Object;)V");
        boolean directSystemBridgeCall = callers.size() >= 3
                && isMinecraftFrame(callers.get(1), SERVER_PROPERTIES_LOADER_CLASS, "store", "()V")
                && isMinecraftFrame(
                        callers.get(2), MINECRAFT_MAIN_CLASS, "main", "([Ljava/lang/String;)V");
        StackWalker.StackFrame storeCaller = directSystemBridgeCall
                ? callers.get(1)
                : delegatedThroughKnotBridge ? callers.get(4) : null;
        StackWalker.StackFrame mainCaller = directSystemBridgeCall
                ? callers.get(2)
                : delegatedThroughKnotBridge ? callers.get(5) : null;
        ClassLoader mainLoader = mainCaller == null
                ? null
                : mainCaller.getDeclaringClass().getClassLoader();
        boolean pinnedMainLoader = mainLoader != null
                && (mainLoader == SERVER_PROPERTIES_EVIDENCE_SYSTEM_MAIN_LOADER.get()
                        || mainLoader == SERVER_PROPERTIES_EVIDENCE_KNOT_MAIN_LOADER.get());
        if ((!directSystemBridgeCall && !delegatedThroughKnotBridge)
                || callers.get(0).getDeclaringClass() != ServerPropertiesEvidence.class
                || !"reportServerPropertiesEvidenceV2".equals(callers.get(0).getMethodName())
                || !"(Ljava/lang/Object;)V".equals(callers.get(0).getDescriptor())
                || !isRegisteredPropertiesLoader(propertiesLoaderClassLoader)
                || !pinnedMainLoader
                || !supportedPropertiesLoader
                || symbols == null
                || storeCaller == null
                || storeCaller.getDeclaringClass().getClassLoader() != propertiesLoaderClassLoader
                || !isExpectedMinecraftPropertiesFrame(
                        storeCaller, SERVER_PROPERTIES_LOADER_CLASS, "store", "()V")
                || mainCaller == null
                || !MINECRAFT_MAIN_CLASS.equals(mainCaller.getClassName())
                || !"main".equals(mainCaller.getMethodName())
                || !"([Ljava/lang/String;)V".equals(mainCaller.getDescriptor())) {
            throw new SecurityException("server-properties receipt was not called from pinned Main before world use");
        }
        RawServerPropertiesInput input = SERVER_PROPERTIES_EVIDENCE_INPUT.get();
        if (input == null || !SERVER_PROPERTIES_EVIDENCE_INPUT_VERIFIED.get()) {
            throw new SecurityException("Minecraft did not load the Rust-authorized server.properties input");
        }
        Properties properties = loadedServerProperties(propertiesLoader, propertiesLoaderClassLoader);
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
        if (isKnotDefinedBridge()) {
            requireKnotBridgeEntryPoint(
                    "requireServerPropertiesEvidenceBeforeWorldUse",
                    "()V",
                    MINECRAFT_MAIN_CLASS,
                    "main",
                    "([Ljava/lang/String;)V");
            try {
                invokeSystemObserverAgent("requireServerPropertiesEvidenceBeforeWorldUse", new Class<?>[0]);
            } catch (IOException error) {
                throw new IllegalStateException("system observer pre-world callback raised an I/O error", error);
            }
            return;
        }
        List<StackWalker.StackFrame> callers = SERVER_PROPERTIES_EVIDENCE_CALLER_WALKER.walk(
                frames -> frames.limit(5).toList());
        boolean delegatedThroughKnotBridge = callers.size() == 5
                && isObserverCallbackFrame(
                        callers.get(1), "requireServerPropertiesEvidenceBeforeWorldUse", "()V")
                && isKnotAgentDelegateFrame(callers.get(2))
                && isKnotBridgeFrame(
                        callers.get(3), "requireServerPropertiesEvidenceBeforeWorldUse", "()V");
        boolean directSystemBridgeCall = callers.size() >= 2
                && isMinecraftFrame(
                        callers.get(1), MINECRAFT_MAIN_CLASS, "main", "([Ljava/lang/String;)V");
        StackWalker.StackFrame mainCaller = directSystemBridgeCall
                ? callers.get(1)
                : delegatedThroughKnotBridge ? callers.get(4) : null;
        ClassLoader mainLoader = mainCaller == null
                ? null
                : mainCaller.getDeclaringClass().getClassLoader();
        if ((!directSystemBridgeCall && !delegatedThroughKnotBridge)
                || callers.get(0).getDeclaringClass() != ServerPropertiesEvidence.class
                || !"requireServerPropertiesEvidenceBeforeWorldUse".equals(callers.get(0).getMethodName())
                || !"()V".equals(callers.get(0).getDescriptor())
                || mainCaller == null
                || !MINECRAFT_MAIN_CLASS.equals(mainCaller.getClassName())
                || !"main".equals(mainCaller.getMethodName())
                || !"([Ljava/lang/String;)V".equals(mainCaller.getDescriptor())
                || (mainLoader != SERVER_PROPERTIES_EVIDENCE_SYSTEM_MAIN_LOADER.get()
                        && mainLoader != SERVER_PROPERTIES_EVIDENCE_KNOT_MAIN_LOADER.get())) {
            throw new SecurityException("pre-world receipt gate was not called from pinned Minecraft Main");
        }
        if (SERVER_PROPERTIES_EVIDENCE_STATE.get() != 2) {
            throw new SecurityException(
                    "Minecraft reached world-name use without a complete server-properties pre-use receipt");
        }
    }

    private static Properties loadedServerProperties(Object propertiesLoader, ClassLoader expectedLoader) {
        try {
            ServerPropertiesSymbols symbols = serverPropertiesSymbols(propertiesLoader.getClass().getName());
            Class<?> loaderType = Class.forName(symbols.loaderClass(), false, expectedLoader);
            Class<?> handlerType = Class.forName(symbols.handlerClass(), false, expectedLoader);
            Class<?> abstractHandlerType = Class.forName(symbols.abstractHandlerClass(), false, expectedLoader);
            if (propertiesLoader.getClass() != loaderType) {
                throw new SecurityException("Minecraft's active server properties loader has an unexpected identity");
            }
            Field handlerField = loaderType.getDeclaredField(symbols.loaderHandlerField());
            if (handlerField.getType() != handlerType
                    || Modifier.isStatic(handlerField.getModifiers())
                    || !handlerField.trySetAccessible()) {
                throw new SecurityException("Minecraft's active server properties handler field has an unexpected shape");
            }
            Object handler = handlerField.get(propertiesLoader);
            if (handler == null || handler.getClass() != handlerType
                    || !abstractHandlerType.isAssignableFrom(handler.getClass())) {
                throw new SecurityException("Minecraft's active server properties handler has an unexpected identity");
            }
            Field propertiesField = abstractHandlerType.getDeclaredField(symbols.propertiesField());
            if (propertiesField.getType() != Properties.class
                    || Modifier.isStatic(propertiesField.getModifiers())
                    || !propertiesField.trySetAccessible()) {
                throw new SecurityException("Minecraft's effective Properties field has an unexpected shape");
            }
            Object value = propertiesField.get(handler);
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
            throw new IllegalStateException("cannot read Minecraft's active server.properties fields", error);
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

    private static RawServerPropertiesInput captureAuthorizedServerPropertiesInput(Path path)
            throws IOException {
        String descriptorValue = System.getProperty(SERVER_PROPERTIES_INPUT_FD_PROPERTY);
        if (descriptorValue == null) return captureServerPropertiesFile(path);
        if (descriptorValue.isEmpty() || !descriptorValue.chars().allMatch(Character::isDigit)) {
            throw new SecurityException("authorized server.properties descriptor is not a decimal fd");
        }
        final int descriptor;
        try {
            descriptor = Integer.parseInt(descriptorValue);
        } catch (NumberFormatException invalidDescriptor) {
            throw new SecurityException("authorized server.properties descriptor is outside the fd range",
                    invalidDescriptor);
        }
        if (descriptor < 3) {
            throw new SecurityException("authorized server.properties descriptor must be above stderr");
        }
        Path snapshot = Path.of("/proc/self/fd", Integer.toString(descriptor));
        BasicFileAttributes attributes = Files.readAttributes(snapshot, BasicFileAttributes.class);
        final int maximumBytes = 1024 * 1024;
        if (!attributes.isRegularFile() || attributes.size() > maximumBytes) {
            throw new IOException("authorized server.properties descriptor is not a bounded regular file");
        }
        byte[] bytes;
        try (InputStream input = Files.newInputStream(snapshot)) {
            bytes = input.readNBytes(maximumBytes + 1);
            if (bytes.length > maximumBytes || input.read() != -1) {
                throw new IOException("authorized server.properties descriptor exceeds the 1 MiB bound");
            }
        }
        if (bytes.length != attributes.size()) {
            throw new IOException("authorized server.properties descriptor changed while being read");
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
