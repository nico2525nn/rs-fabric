package dev.rsfabric.frontend.observer;

import dev.rsfabric.bridge.ServerPropertiesEvidence;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/** Runs the effective-properties receipt through the production JNI agent in a separate JVM. */
public final class ServerPropertiesEvidenceJniIntegration {
    private static final String ABSTRACT_HANDLER = "net.minecraft.server.dedicated.AbstractPropertiesHandler";
    private static final String SERVER_PROPERTIES_HANDLER = "net.minecraft.server.dedicated.ServerPropertiesHandler";
    private static final String SERVER_PROPERTIES_LOADER = "net.minecraft.server.dedicated.ServerPropertiesLoader";
    private static final String MINECRAFT_MAIN = "net.minecraft.server.Main";

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 0) throw new IllegalArgumentException("integration harness takes no arguments");
        System.setProperty("rsfabric.readiness.protocol", "authenticated-v2");
        initializeReadinessProviders();

        Class<?> knotClass = Class.forName(
                "net.fabricmc.loader.impl.launch.knot.KnotClassLoader", true,
                ClassLoader.getSystemClassLoader());
        ClassLoader knotLoader = (ClassLoader) knotClass.getConstructor().newInstance();
        pinPropertiesLoader(knotLoader);
        pinMainLoader(knotLoader);
        defineMinecraftFixtures(knotLoader);

        assertWorldUseGateIsClosed();
        invokeMinecraftMain(knotLoader);

        NativeReadinessEvidenceSink sink = attachedPropertiesSink();
        sink.sessionHookInstalled();
        sink.sessionPathRedirected();
        emitAuthenticatedBind(sink);
        emitPromotionLifecycleEvidence(knotLoader);
        sink.serverSetup(!Boolean.getBoolean("rsfabric.jni.test.startupStop"));
        long keepAliveMillis = Long.getLong("rsfabric.jni.test.keepAliveMillis", 0L);
        if (keepAliveMillis < 0 || keepAliveMillis > 5000) {
            throw new IllegalArgumentException("JNI fixture keep-alive delay is outside its bound");
        }
        if (keepAliveMillis > 0) Thread.sleep(keepAliveMillis);

        String rawDigest = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of("server.properties"))));
        System.out.println("RS_FABRIC_PROPERTIES_JNI_E2E_OK raw=" + rawDigest
                + " loaded=" + loadedPropertiesDigest());
    }

    private static void emitPromotionLifecycleEvidence(ClassLoader knotLoader) throws Exception {
        defineFixture(
                knotLoader,
                "dev.rsfabric.frontend.Phase4EventProbeMod",
                fixtureBytes("dev.rsfabric.frontend.Phase4EventProbeMod"));
        defineFixture(
                knotLoader,
                "dev.rsfabric.frontend.fixture.Phase8PromotionServerFixture",
                fixtureBytes("dev.rsfabric.frontend.fixture.Phase8PromotionServerFixture"));
        Class<?> fixture = Class.forName(
                "dev.rsfabric.frontend.fixture.Phase8PromotionServerFixture", true, knotLoader);
        Object server = fixture.getConstructor().newInstance();
        Class<?> probe = Class.forName("dev.rsfabric.frontend.Phase4EventProbeMod", true, knotLoader);
        probe.getMethod("emitLifecycleFixture", Object.class).invoke(null, server);
    }

    private static void emitAuthenticatedBind(NativeReadinessEvidenceSink sink) throws Exception {
        Class<?> nettyChannelType = Class.forName("io.netty.channel.socket.nio.NioServerSocketChannel");
        InetAddress requestedAddress = InetAddress.getByName("::ffff:127.0.0.1");
        if (!(requestedAddress instanceof java.net.Inet4Address)) {
            throw new AssertionError("Java 17 did not normalize the IPv4-mapped server-ip to Inet4Address");
        }
        Object unboundNettyChannel = nettyChannelType.getConstructor().newInstance();
        ServerSocketChannel unboundSocketChannel = nettySocketChannel(unboundNettyChannel);
        try {
            assertBindRejected(sink, new Object(), requestedAddress, 0);
            assertBindRejected(sink, unboundNettyChannel, requestedAddress, 0);
        } finally {
            unboundSocketChannel.close();
        }

        Object nettyChannel = nettyChannelType.getConstructor().newInstance();
        ServerSocketChannel socketChannel = nettySocketChannel(nettyChannel);
        try {
            socketChannel.bind(new InetSocketAddress(requestedAddress, 0));
            assertBindRejected(sink, nettyChannel, InetAddress.getByName("127.0.0.2"), 0);
            sink.authenticatedBind(nettyChannel, requestedAddress, 0);
        } finally {
            socketChannel.close();
        }
    }

    private static ServerSocketChannel nettySocketChannel(Object nettyChannel) throws Exception {
        Class<?> nioChannelType = Class.forName("io.netty.channel.nio.AbstractNioChannel");
        Field channelField = nioChannelType.getDeclaredField("ch");
        if (!channelField.trySetAccessible()) throw new AssertionError("Netty channel descriptor is inaccessible");
        return (ServerSocketChannel) channelField.get(nettyChannel);
    }

    private static void assertBindRejected(
            NativeReadinessEvidenceSink sink, Object channel, InetAddress address, int port) throws Exception {
        try {
            sink.authenticatedBind(channel, address, port);
        } catch (Exception expected) {
            return;
        }
        throw new AssertionError("native bind verifier accepted an untrusted channel or endpoint");
    }

    private static void initializeReadinessProviders() throws Exception {
        Method initialize = PostMixinObserverAgent.class.getDeclaredMethod("initializeReadinessProviders");
        initialize.setAccessible(true);
        initialize.invoke(null);
    }

    private static void pinPropertiesLoader(ClassLoader knotLoader) throws Exception {
        var transformer = new ServerPropertiesEvidenceTransformer();
        var diagnostic = new ByteArrayOutputStream();
        PrintStream originalError = System.err;
        byte[] rejectedProbe;
        try (PrintStream capturedError = new PrintStream(diagnostic, true, StandardCharsets.UTF_8)) {
            System.setErr(capturedError);
            rejectedProbe = transformer.transform(
                    null,
                    knotLoader,
                    ABSTRACT_HANDLER.replace('.', '/'),
                    null,
                    null,
                    fixtureBytes(ABSTRACT_HANDLER));
        } finally {
            System.setErr(originalError);
        }
        if (rejectedProbe == null || rejectedProbe.length != 4
                || !diagnostic.toString(StandardCharsets.UTF_8)
                        .contains("differs from the pinned properties evidence contract")) {
            throw new AssertionError("properties transformer did not pin the trusted test Knot loader first");
        }
    }

    @SuppressWarnings("unchecked")
    private static void pinMainLoader(ClassLoader knotLoader) throws Exception {
        try {
            ServerPropertiesEvidence.registerServerPropertiesEvidenceMainLoader(knotLoader);
            throw new AssertionError("the integration harness must not register Minecraft Main's production loader");
        } catch (SecurityException expected) {
            if (!expected.getMessage().contains("untrusted caller")) throw expected;
        }

        // This synthetic Main fixture cannot satisfy the production post-Mixin fingerprints. Pin only
        // its loader identity for this isolated JNI flow after proving the public registration path rejects us.
        Field field = ServerPropertiesEvidence.class.getDeclaredField("SERVER_PROPERTIES_EVIDENCE_KNOT_MAIN_LOADER");
        field.setAccessible(true);
        AtomicReference<ClassLoader> mainLoader = (AtomicReference<ClassLoader>) field.get(null);
        if (!mainLoader.compareAndSet(null, knotLoader)) {
            throw new AssertionError("Minecraft Main loader test fixture was already pinned");
        }
    }

    private static void defineMinecraftFixtures(ClassLoader knotLoader) throws Exception {
        byte[] propertiesHandler = fixtureBytes(ABSTRACT_HANDLER);
        byte[] rewrittenInput = ServerPropertiesEvidenceTransformer.transformPropertiesInput(propertiesHandler);
        knotLoader.getClass().getMethod("defineKnotClass", String.class, byte[].class)
                .invoke(knotLoader, ABSTRACT_HANDLER, rewrittenInput);
        defineFixture(knotLoader, SERVER_PROPERTIES_HANDLER, fixtureBytes(SERVER_PROPERTIES_HANDLER));
        byte[] store = fixtureBytes(SERVER_PROPERTIES_LOADER);
        byte[] instrumentedStore = ServerPropertiesEvidenceTransformer.transformLoaderStore(store);
        defineFixture(knotLoader, SERVER_PROPERTIES_LOADER, instrumentedStore);

        byte[] main = fixtureBytes(MINECRAFT_MAIN);
        byte[] gatedMain = ServerPropertiesEvidenceTransformer.transformMinecraftMain(main);
        defineFixture(knotLoader, MINECRAFT_MAIN, gatedMain);
    }

    private static void defineFixture(ClassLoader knotLoader, String name, byte[] bytes) throws Exception {
        knotLoader.getClass().getMethod("defineKnotClass", String.class, byte[].class)
                .invoke(knotLoader, name, bytes);
    }

    private static byte[] fixtureBytes(String className) throws Exception {
        String resource = "/" + className.replace('.', '/') + ".class";
        try (InputStream input = ServerPropertiesEvidenceJniIntegration.class.getResourceAsStream(resource)) {
            if (input == null) throw new IllegalStateException("missing Minecraft integration fixture: " + resource);
            return input.readAllBytes();
        }
    }

    private static void assertWorldUseGateIsClosed() {
        try {
            ServerPropertiesEvidence.requireServerPropertiesEvidenceBeforeWorldUse();
            throw new AssertionError("pre-use gate accepted a direct unauthenticated call");
        } catch (SecurityException expected) {
            // The gate accepts only the callback from the fingerprint-pinned transformed Main.
        }
    }

    private static void invokeMinecraftMain(ClassLoader knotLoader) throws Exception {
        Class<?> main = Class.forName(MINECRAFT_MAIN, true, knotLoader);
        try {
            main.getMethod("main", String[].class).invoke(null, (Object) new String[0]);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof Exception exception) throw exception;
            if (cause instanceof Error error) throw error;
            throw new AssertionError(cause);
        }
    }

    private static NativeReadinessEvidenceSink attachedPropertiesSink() throws Exception {
        Field providerField = ServerPropertiesEvidence.class.getDeclaredField("EFFECTIVE_PROPERTIES_PROVIDER");
        providerField.setAccessible(true);
        Object provider = ((AtomicReference<?>) providerField.get(null)).get();
        if (provider == null) throw new AssertionError("effective-properties provider was not attached");
        Field sinkField = provider.getClass().getDeclaredField("sink");
        sinkField.setAccessible(true);
        Object sink = sinkField.get(provider);
        if (!(sink instanceof NativeReadinessEvidenceSink readinessSink)) {
            throw new AssertionError("effective-properties provider is not attached to the native sink");
        }
        return readinessSink;
    }

    private static String loadedPropertiesDigest() throws Exception {
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(Path.of("server.properties"), StandardCharsets.ISO_8859_1)) {
            properties.load(reader);
        }
        Method digest = ServerPropertiesEvidence.class.getDeclaredMethod(
                "canonicalServerPropertiesDigest", Properties.class);
        digest.setAccessible(true);
        return (String) digest.invoke(null, properties);
    }

    private ServerPropertiesEvidenceJniIntegration() {}
}
