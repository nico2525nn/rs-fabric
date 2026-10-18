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
    private static final String REFLECTION_PROBE_ENV = "RS_FABRIC_SMOKE_REFLECTION_EVIDENCE";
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
        if (System.getenv(REFLECTION_PROBE_ENV) != null) {
            assertReflectiveReadinessReportsRejected();
        }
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

    private static void assertReflectiveReadinessReportsRejected() {
        try {
            Class<?> agent = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent", true, ClassLoader.getSystemClassLoader());
            for (String methodName : List.of("reportVerifiedSessionHookInstallation", "reportVerifiedSessionPath")) {
                java.lang.reflect.Method method = agent.getDeclaredMethod(methodName);
                method.setAccessible(true);
                assertReflectiveCallRejected(method, null);
            }
            Class<?> sessionTransformer = Class.forName(
                    "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer",
                    true,
                    ClassLoader.getSystemClassLoader());
            java.lang.reflect.Method sessionVerifier = sessionTransformer.getDeclaredMethod(
                    "verifyConstructedSessionPath", Object.class, int.class, Class.class, boolean.class);
            sessionVerifier.setAccessible(true);
            assertReflectiveCallRejected(sessionVerifier, null, null, 197, null, true);
            java.lang.reflect.Field providerField = agent.getDeclaredField("sessionPathEvidenceProvider");
            providerField.setAccessible(true);
            Object provider = providerField.get(null);
            if (provider == null) {
                throw new IllegalStateException("session-path readiness provider was not initialized before Mixin load");
            }
            for (String methodName : List.of("reportVerifiedHookInstallation", "reportVerifiedSessionPath")) {
                assertReflectiveCallRejected(provider.getClass().getMethod(methodName), provider);
            }
            System.setProperty("rsfabric.observer.reflectiveEvidenceCallsRejected", "true");
            System.err.println("RS_FABRIC_REFLECTIVE_READINESS_REPORTS_REJECTED");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not exercise reflective readiness callback rejection", error);
        }
    }

    private static void assertReflectiveCallRejected(
            java.lang.reflect.Method method, Object receiver, Object... arguments)
            throws ReflectiveOperationException {
        try {
            method.invoke(receiver, arguments);
        } catch (java.lang.reflect.InvocationTargetException error) {
            if (error.getCause() instanceof SecurityException) return;
            throw new IllegalStateException("reflective readiness callback failed for an unexpected reason", error);
        }
        throw new IllegalStateException("reflective readiness callback was accepted: " + method.getName());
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
        if (mixinClassName.endsWith("SessionCreationBarrierMixin")) {
            boolean entered = System.getenv("RS_FABRIC_SMOKE_SESSION_BARRIER_ENTERED") != null;
            boolean release = System.getenv("RS_FABRIC_SMOKE_SESSION_BARRIER_RELEASE") != null;
            if (entered != release) {
                throw new IllegalStateException("session path smoke barrier requires both marker paths");
            }
            if (entered) System.err.println("RS_FABRIC_SESSION_CREATION_BARRIER_MIXIN_ENABLED");
            return entered;
        }
        if (mixinClassName.endsWith("SessionDirectoryDecoyMixin")) {
            boolean enabled = System.getenv("RS_FABRIC_SMOKE_SESSION_DECOY_PATH") != null;
            if (enabled) System.err.println("RS_FABRIC_SESSION_PATH_DECOY_MIXIN_ENABLED");
            return enabled;
        }
        return true;
    }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return List.of(); }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
