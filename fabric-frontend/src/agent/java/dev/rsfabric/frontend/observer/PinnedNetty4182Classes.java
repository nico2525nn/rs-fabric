package dev.rsfabric.frontend.observer;

import java.util.Map;
import java.util.Set;

/** Exact post-Mixin Netty 4.1.82.Final bind path used by the supported Minecraft 1.20.1 profile. */
final class PinnedNetty4182Classes {
    static final String ABSTRACT_BOOTSTRAP = "io/netty/bootstrap/AbstractBootstrap";
    static final String SERVER_BOOTSTRAP = "io/netty/bootstrap/ServerBootstrap";
    static final String PENDING_REGISTRATION_PROMISE =
            "io/netty/bootstrap/AbstractBootstrap$PendingRegistrationPromise";
    static final String REFLECTIVE_CHANNEL_FACTORY = "io/netty/channel/ReflectiveChannelFactory";
    static final String DEFAULT_CHANNEL_PROMISE = "io/netty/channel/DefaultChannelPromise";
    static final String DEFAULT_PROMISE = "io/netty/util/concurrent/DefaultPromise";
    static final String ABSTRACT_CHANNEL = "io/netty/channel/AbstractChannel";
    static final String ABSTRACT_CHANNEL_UNSAFE = "io/netty/channel/AbstractChannel$AbstractUnsafe";
    static final String DEFAULT_CHANNEL_PIPELINE = "io/netty/channel/DefaultChannelPipeline";
    static final String DEFAULT_CHANNEL_PIPELINE_HEAD =
            "io/netty/channel/DefaultChannelPipeline$HeadContext";
    static final String NIO_SERVER_SOCKET_CHANNEL = "io/netty/channel/socket/nio/NioServerSocketChannel";
    static final String ABSTRACT_NIO_CHANNEL = "io/netty/channel/nio/AbstractNioChannel";
    static final String ABSTRACT_NIO_MESSAGE_CHANNEL = "io/netty/channel/nio/AbstractNioMessageChannel";
    static final String EPOLL_SERVER_SOCKET_CHANNEL = "io/netty/channel/epoll/EpollServerSocketChannel";
    static final String ABSTRACT_EPOLL_CHANNEL = "io/netty/channel/epoll/AbstractEpollChannel";
    static final String EPOLL_EVENT_LOOP = "io/netty/channel/epoll/EpollEventLoop";
    static final String EPOLL_NATIVE = "io/netty/channel/epoll/Native";
    static final String LINUX_SOCKET = "io/netty/channel/epoll/LinuxSocket";
    static final String NETTY_SOCKET = "io/netty/channel/unix/Socket";
    static final String NETTY_FILE_DESCRIPTOR = "io/netty/channel/unix/FileDescriptor";
    static final String NIO_EVENT_LOOP = "io/netty/channel/nio/NioEventLoop";

    private static final Map<String, String> CLASS_FINGERPRINTS = Map.ofEntries(
            Map.entry(ABSTRACT_BOOTSTRAP, "f764bcf3cf30f503a1b80b76517aa28f5f3d716dfd66dee46a5737f3e470439a"),
            Map.entry(SERVER_BOOTSTRAP, "11f641008eeaa5c2cbafc42680ea980d91f933b7e597ccf7dc2a21b0fac16161"),
            Map.entry(PENDING_REGISTRATION_PROMISE, "73ed44312785443a83cba2a43aea7b74c1e806008fcb55e16d4941a45ac6a3e6"),
            Map.entry(REFLECTIVE_CHANNEL_FACTORY, "f526a1f41b9c0a9b8fcb27ef84874b04b369bdc10ff481fa474971b42b03e070"),
            Map.entry(DEFAULT_CHANNEL_PROMISE, "332c92ea13d2aa93f6a0fa0d7e2d750bf7abf6b421f9a7f80252fb6641951041"),
            Map.entry(DEFAULT_PROMISE, "e4cbe54d08c48068f17264fbfbf4f3ed89f0896f8cde810fe82f5dbc8af23039"),
            Map.entry(ABSTRACT_CHANNEL, "1798a39d209a75dd92eab71da787a19e265ca291988200ce75133bd98d038a1b"),
            Map.entry(ABSTRACT_CHANNEL_UNSAFE, "b391cb14a906116146729afff295b29bafce42b859916e3ff5c5f43fc23e1e27"),
            Map.entry(DEFAULT_CHANNEL_PIPELINE, "df3322107ebfbbe1e9888885aaba9f0a55cb5bd1121962e8ad7dde75dd80e61e"),
            Map.entry(DEFAULT_CHANNEL_PIPELINE_HEAD, "64cb939ac413be9b0e90ff17e685bea1fdca894dc59892d06facbf1eb5312548"),
            Map.entry(NIO_SERVER_SOCKET_CHANNEL, "e9e320c3ad689eee76a049599593162df89b069696d840f538ab04b337aefd46"),
            Map.entry(ABSTRACT_NIO_CHANNEL, "b787ae1681435e860c84d2f32ebc903f782d3f064f4c905f91ef186ec7058ea2"),
            Map.entry(ABSTRACT_NIO_MESSAGE_CHANNEL, "21f2628e982ab2196cd0c08037c965e62a14e94989b4dc05394c95db56741cda"),
            Map.entry(EPOLL_SERVER_SOCKET_CHANNEL, "5d2c8a10dca1d5b71a4218b3e8c5d22c2eebeea4fbd573019a116588ec435a2c"),
            Map.entry(ABSTRACT_EPOLL_CHANNEL, "192b02d246c3097483bc04285b2d28433e748dc8152cc9f5ef80d7d6f51a6da3"),
            Map.entry(EPOLL_EVENT_LOOP, "3c3e4e0c1362a93f39773b93d5bf33bdc6c949e36e96394ddcdec1a530a89b14"),
            Map.entry(EPOLL_NATIVE, "98760eb027fd67f38935018c5ccc029c420c7e422bbb946c5a0d5aacf319a690"),
            Map.entry(LINUX_SOCKET, "52d38be8cbc6897d48afcb2f68a903dd117193a1e2a764d86c4dbe62cd79338b"),
            Map.entry(NETTY_SOCKET, "608089eac6edd9cd21799f4f3dbf2e1169960fa2060c77c7dbe9ec70c1921e61"),
            Map.entry(NETTY_FILE_DESCRIPTOR, "cc30e4502a00c237baacdca837058556d01c982652c8e0ca8f45c79479372d25"),
            Map.entry(NIO_EVENT_LOOP, "cf2fbd61948bb6afbdbb56207e23c00718ec55c75ff6dc7f565dcfc0a5355455"));

    private static final Set<String> PINNED_CLASSES = CLASS_FINGERPRINTS.keySet();

    private PinnedNetty4182Classes() {}

    static boolean isPinnedClass(String className) {
        return PINNED_CLASSES.contains(className);
    }

    static Map<String, String> expectedFingerprint(String className) {
        String expected = CLASS_FINGERPRINTS.get(className);
        return expected == null ? Map.of() : Map.of(fullClassKey(className), expected);
    }

    static Map<String, String> fingerprint(String className, byte[] classBytes) {
        if (!isPinnedClass(className)) {
            throw new IllegalArgumentException("no pinned Netty class fingerprint for " + className);
        }
        return Map.of(fullClassKey(className), PinnedMinecraft1201Methods.fingerprintWholeClass(className, classBytes));
    }

    static boolean matches(String className, byte[] classBytes) {
        try {
            return expectedFingerprint(className).equals(fingerprint(className, classBytes));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static String fullClassKey(String className) {
        return className + "#<full-class>()V";
    }
}
