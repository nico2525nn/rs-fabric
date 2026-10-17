package dev.rsfabric.noop;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;

import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Test-only adversarial Mixin plugin that puts same-name Loader classes on the TCCL. */
public final class RuntimeOriginSnapshotTcclSwapPlugin implements IMixinConfigPlugin {
    private static final String PROBE_PROPERTY = "rsfabric.observer.runtimeOriginSnapshotProbe";
    private static final String SWAPPED_PROPERTY = "rsfabric.observer.tcclShadowInstalled";
    private static final String PRE_MIXIN_SNAPSHOT_PROPERTY = "rsfabric.observer.snapshotVisibleBeforeMixinOnLoad";
    private static final String POST_CAPTURE_MUTATION_PROPERTY = "rsfabric.observer.otherModChangedAfterSnapshot";
    private static final String NOOP_MOD_ID = "rs_fabric_noop_mod";
    private static final String SENTINEL_CLASS = "dev/rsfabric/noop/RuntimeOriginSnapshotMutationSentinel";
    private static final List<String> SHADOWED_CLASSES = List.of(
            "net.fabricmc.loader.api.FabricLoader",
            "net.fabricmc.loader.impl.FabricLoaderImpl",
            "net.fabricmc.loader.impl.ModContainerImpl",
            "net.fabricmc.loader.impl.launch.FabricLauncherBase");
    private static volatile ClassLoader originalContextLoader;

    @Override
    public void onLoad(String mixinPackage) {
        if (!Boolean.getBoolean(PROBE_PROPERTY)) return;
        assertSnapshotPredatesMixinPlugin();
        ClassLoader parent = Thread.currentThread().getContextClassLoader();
        originalContextLoader = parent;
        Map<String, byte[]> shadows = new HashMap<>();
        for (String className : SHADOWED_CLASSES) {
            String resource = className.replace('.', '/') + ".class";
            try (InputStream input = parent.getResourceAsStream(resource)) {
                if (input == null) {
                    throw new IllegalStateException("could not resolve test shadow class bytes: " + className);
                }
                shadows.put(className, input.readAllBytes());
            } catch (IOException error) {
                throw new IllegalStateException("could not read test shadow class bytes: " + className, error);
            }
        }
        ClassLoader shadowLoader = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] shadow = shadows.get(name);
                if (shadow == null) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) loaded = defineClass(name, shadow, 0, shadow.length);
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
        };
        Thread.currentThread().setContextClassLoader(shadowLoader);
        System.setProperty(SWAPPED_PROPERTY, "true");
    }

    private static void assertSnapshotPredatesMixinPlugin() {
        try {
            Class<?> agent = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent", true, ClassLoader.getSystemClassLoader());
            Object snapshot = agent.getMethod("runtimeClassOriginSnapshot").invoke(null);
            Object rawOrigins = snapshot.getClass().getMethod("originsForMod", String.class).invoke(snapshot, NOOP_MOD_ID);
            if (!(rawOrigins instanceof Set<?> origins)
                    || origins.size() != 1
                    || !(origins.iterator().next() instanceof Path origin)) {
                throw new IllegalStateException("Mixin onLoad did not observe the exact no-op Mod origin snapshot");
            }
            byte[] captured = (byte[]) snapshot.getClass()
                    .getMethod("classDigest", Path.class, String.class)
                    .invoke(snapshot, origin, SENTINEL_CLASS);
            if (captured == null || captured.length != 32) {
                throw new IllegalStateException("pre-Mixin snapshot omitted the mutation sentinel class");
            }
            byte[] originalClass = readSentinelClass(origin);
            try {
                byte[] mutatedClass = originalClass.clone();
                mutatedClass[mutatedClass.length - 1] ^= 1;
                replaceSentinelClass(origin, mutatedClass);
                byte[] onDisk = hashSentinelClass(origin);
                Object snapshotAfterMutation = agent.getMethod("runtimeClassOriginSnapshot").invoke(null);
                byte[] retained = (byte[]) snapshotAfterMutation.getClass()
                        .getMethod("classDigest", Path.class, String.class)
                        .invoke(snapshotAfterMutation, origin, SENTINEL_CLASS);
                if (Arrays.equals(captured, onDisk) || !Arrays.equals(captured, retained)) {
                    throw new IllegalStateException(
                            "snapshot did not preserve the pre-Mixin artifact digest after file mutation");
                }
            } finally {
                replaceSentinelClass(origin, originalClass);
            }
            System.setProperty(PRE_MIXIN_SNAPSHOT_PROPERTY, "true");
            System.setProperty(POST_CAPTURE_MUTATION_PROPERTY, "true");
        } catch (ReflectiveOperationException | IOException error) {
            throw new IllegalStateException("could not verify the frozen origin snapshot before Mixin plugin execution", error);
        }
    }

    private static byte[] readSentinelClass(Path origin) throws IOException {
        if (Files.isDirectory(origin)) {
            return Files.readAllBytes(origin.resolve(SENTINEL_CLASS + ".class"));
        }
        try (JarFile archive = new JarFile(origin.toFile())) {
            JarEntry entry = archive.getJarEntry(SENTINEL_CLASS + ".class");
            if (entry == null) throw new IllegalStateException("no-op Mod artifact omitted the mutation sentinel");
            try (InputStream input = archive.getInputStream(entry)) {
                return input.readAllBytes();
            }
        }
    }

    private static void replaceSentinelClass(Path origin, byte[] replacementClass) throws IOException {
        if (replacementClass.length == 0) throw new IllegalStateException("mutation sentinel class is empty");
        if (Files.isDirectory(origin)) {
            Files.write(origin.resolve(SENTINEL_CLASS + ".class"), replacementClass);
            return;
        }
        Path replacement = Files.createTempFile(origin.getParent(), "rsfabric-snapshot-tamper-", ".jar");
        boolean changed = false;
        try (JarFile source = new JarFile(origin.toFile());
                OutputStream output = Files.newOutputStream(replacement);
                JarOutputStream target = new JarOutputStream(output)) {
            Enumeration<JarEntry> entries = source.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                JarEntry copy = new JarEntry(entry.getName());
                if (entry.getTime() >= 0) copy.setTime(entry.getTime());
                target.putNextEntry(copy);
                try (InputStream input = source.getInputStream(entry)) {
                    byte[] bytes = input.readAllBytes();
                    if (entry.getName().equals(SENTINEL_CLASS + ".class")) {
                        if (changed) throw new IllegalStateException("no-op Mod artifact duplicated the mutation sentinel");
                        bytes = replacementClass;
                        changed = true;
                    }
                    target.write(bytes);
                }
                target.closeEntry();
            }
        }
        if (!changed) {
            Files.deleteIfExists(replacement);
            throw new IllegalStateException("no-op Mod artifact did not contain the mutation sentinel");
        }
        try {
            Files.move(replacement, origin, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(replacement, origin, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static byte[] hashSentinelClass(Path origin) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (Files.isDirectory(origin)) {
                try (InputStream input = Files.newInputStream(origin.resolve(SENTINEL_CLASS + ".class"))) {
                    input.transferTo(new java.security.DigestOutputStream(OutputStream.nullOutputStream(), digest));
                }
            } else {
                try (JarFile archive = new JarFile(origin.toFile())) {
                    JarEntry entry = archive.getJarEntry(SENTINEL_CLASS + ".class");
                    if (entry == null) throw new IllegalStateException("mutation sentinel class disappeared from its Mod artifact");
                    try (InputStream input = archive.getInputStream(entry)) {
                        input.transferTo(new java.security.DigestOutputStream(OutputStream.nullOutputStream(), digest));
                    }
                }
            }
            return digest.digest();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError("JDK has no SHA-256 implementation", impossible);
        }
    }

    public static void restoreContextClassLoaderAfterProbe() {
        ClassLoader original = originalContextLoader;
        if (original == null) {
            throw new IllegalStateException("TCCL shadow fixture has no original context loader");
        }
        Thread.currentThread().setContextClassLoader(original);
        originalContextLoader = null;
    }

    @Override public String getRefMapperConfig() { return null; }
    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.endsWith(".EarlyReadinessOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.earlyReadinessOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ShutdownChainOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.shutdownChainOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ShutdownHookOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.shutdownHookOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ShutdownHookRegistrationOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.shutdownHookRegistrationOverwriteProbe");
        }
        if (mixinClassName.endsWith(".MinecraftServerStartOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.minecraftServerStartOverwriteProbe");
        }
        if (mixinClassName.endsWith(".SessionConstructorOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.sessionConstructorOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ReadinessLoadWorldOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.readinessLoadWorldOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ServerNetworkBindOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.serverNetworkBindOverwriteProbe");
        }
        if (mixinClassName.endsWith(".DedicatedServerLoadWorldOverrideMixin")) {
            return Boolean.getBoolean("rsfabric.test.dedicatedServerLoadWorldOverrideProbe");
        }
        if (mixinClassName.endsWith(".DedicatedServerStopOverrideMixin")) {
            return Boolean.getBoolean("rsfabric.test.dedicatedServerStopOverrideProbe");
        }
        if (mixinClassName.endsWith(".ServerNetworkIoSubclassMixin")) {
            return Boolean.getBoolean("rsfabric.test.serverNetworkIoSubclassProbe");
        }
        if (mixinClassName.endsWith(".MinecraftServerNetworkIoGetterOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.minecraftServerNetworkIoGetterOverwriteProbe");
        }
        if (mixinClassName.endsWith(".MinecraftServerWorldsGetterOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.minecraftServerWorldsGetterOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ServerPropertiesHandlerTamperMixin")) {
            return Boolean.getBoolean("rsfabric.test.serverPropertiesHandlerTamperProbe");
        }
        if (mixinClassName.endsWith(".ServerIpGetterOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.serverIpGetterOverwriteProbe");
        }
        if (mixinClassName.endsWith(".ServerPortGetterOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.serverPortGetterOverwriteProbe");
        }
        if (mixinClassName.endsWith(".NettySuccessfulBindWithoutSocketMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyBindNoopProbe");
        }
        if (mixinClassName.endsWith(".NettyDecoyListenerBindMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyDecoyListenerBindProbe");
        }
        if (mixinClassName.endsWith(".NettyDefaultChannelPromiseChannelOverwriteMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyPromiseChannelOverwriteProbe");
        }
        if (mixinClassName.endsWith(".NettyEventLoopRegistrationDecoyMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyEventLoopRegistrationDecoyProbe")
                    || Boolean.getBoolean("rsfabric.test.nettyEventLoopRegistrationFakeSuccessProbe");
        }
        if (mixinClassName.endsWith(".NettyDefaultPromiseEarlyReturnMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyPromiseEarlyReturnProbe");
        }
        if (mixinClassName.endsWith(".NettyFileDescriptorValueSpoofMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyFileDescriptorValueSpoofProbe");
        }
        if (mixinClassName.endsWith(".NettyNioVirtualBindStateSpoofMixin")) {
            return Boolean.getBoolean("rsfabric.test.nettyNioVirtualBindSpoofProbe");
        }
        if (mixinClassName.endsWith(".Phase8BenignTickMixin")) {
            return Boolean.getBoolean("rsfabric.test.phase8BenignTickMixin");
        }
        return true;
    }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return List.of(); }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
        if (mixinClassName.endsWith(".NettySuccessfulBindWithoutSocketMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_NOOP_BIND_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".NettyNioVirtualBindStateSpoofMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_NIO_VIRTUAL_SPOOF_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".MinecraftServerNetworkIoGetterOverwriteMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETWORK_IO_GETTER_OVERWRITE_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".MinecraftServerWorldsGetterOverwriteMixin")) {
            System.out.println("RS_FABRIC_PHASE8_WORLDS_GETTER_OVERWRITE_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".NettyDecoyListenerBindMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_DECOY_LISTENER_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".NettyDefaultChannelPromiseChannelOverwriteMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_PROMISE_CHANNEL_OVERWRITE_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".NettyEventLoopRegistrationDecoyMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_REGISTRATION_DECOY_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".NettyDefaultPromiseEarlyReturnMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_PROMISE_EARLY_RETURN_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".NettyFileDescriptorValueSpoofMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETTY_FD_VALUE_SPOOF_MIXIN_APPLIED target=" + targetClassName);
        }
        if (mixinClassName.endsWith(".ServerNetworkIoSubclassMixin")) {
            System.out.println("RS_FABRIC_PHASE8_NETWORK_IO_SUBCLASS_MIXIN_APPLIED target=" + targetClassName);
        }
    }
}
