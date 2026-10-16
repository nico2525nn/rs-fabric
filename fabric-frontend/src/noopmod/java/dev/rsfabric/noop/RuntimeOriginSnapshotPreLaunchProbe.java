package dev.rsfabric.noop;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Adversarial test fixture proving the inventory is frozen before Mod entrypoints run. */
public final class RuntimeOriginSnapshotPreLaunchProbe implements PreLaunchEntrypoint {
    private static final String TEST_PROPERTY = "rsfabric.observer.runtimeOriginSnapshotProbe";
    private static final String CAPTURE_PROPERTY = "rsfabric.observer.runtimeGuard";
    private static final String TCCL_SHADOW_PROPERTY = "rsfabric.observer.tcclShadowInstalled";

    @Override
    public void onPreLaunch() {
        if (!Boolean.getBoolean(TEST_PROPERTY)) {
            return;
        }
        if (!Boolean.getBoolean(CAPTURE_PROPERTY)) {
            throw new IllegalStateException("snapshot capture activation was cleared before the Mod preLaunch phase");
        }
        if (!Boolean.getBoolean(TCCL_SHADOW_PROPERTY)) {
            throw new IllegalStateException("the adversarial Mixin plugin did not install its TCCL shadow");
        }
        if (!Boolean.getBoolean("rsfabric.observer.snapshotVisibleBeforeMixinOnLoad")
                || !Boolean.getBoolean("rsfabric.observer.otherModChangedAfterSnapshot")) {
            throw new IllegalStateException("the origin snapshot was not visible and immutable before Mixin plugin execution");
        }
        System.clearProperty(CAPTURE_PROPERTY);
        try {
            ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
            Class<?> shadowFabricLoader = Class.forName(
                    "net.fabricmc.loader.api.FabricLoader", false, contextLoader);
            Class<?> trustedFabricLoader = Class.forName(
                    "net.fabricmc.loader.api.FabricLoader", false,
                    RuntimeOriginSnapshotPreLaunchProbe.class.getClassLoader());
            if (shadowFabricLoader == trustedFabricLoader
                    || shadowFabricLoader.getClassLoader() != contextLoader
                    || trustedFabricLoader.getClassLoader() == contextLoader) {
                throw new IllegalStateException("the Mixin plugin did not install a distinct same-name Loader shadow");
            }
            Class<?> agent = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent",
                    true,
                    ClassLoader.getSystemClassLoader());
            Object snapshot = agent.getMethod("runtimeClassOriginSnapshot").invoke(null);
            Method modIdsMethod = snapshot.getClass().getMethod("modIds");
            Method originsForModMethod = snapshot.getClass().getMethod("originsForMod", String.class);
            Method classDigestMethod = snapshot.getClass().getMethod("classDigest", Path.class, String.class);
            Method targetClassPathMethod = snapshot.getClass().getMethod("targetClassPath");
            Method parentClassPathMethod = snapshot.getClass().getMethod("parentClassPath");
            Method targetLoaderMethod = snapshot.getClass().getMethod("targetClassLoader");
            Object rawModIds = modIdsMethod.invoke(snapshot);
            Object rawNoopOrigins = originsForModMethod.invoke(snapshot, "rs_fabric_noop_mod");
            Object rawTargetClassPath = targetClassPathMethod.invoke(snapshot);
            Object rawParentClassPath = parentClassPathMethod.invoke(snapshot);
            Object rawTargetLoader = targetLoaderMethod.invoke(snapshot);
            if (!(rawModIds instanceof Set<?> modIds)
                    || !modIds.contains("rs_fabric_noop_mod")) {
                throw new IllegalStateException("the target classpath snapshot omits the no-op Mod");
            }
            // Fabric Loader is system-loaded and does not own classes from the Knot target classpath.
            if (modIds.contains("fabricloader")) {
                throw new IllegalStateException("the target classpath snapshot incorrectly attributes Fabric Loader");
            }
            if (!(rawNoopOrigins instanceof Set<?> noopOrigins)
                    || noopOrigins.size() != 1
                    || !(noopOrigins.iterator().next() instanceof Path noopOrigin)) {
                throw new IllegalStateException("the no-op Mod has no exact target classpath origin");
            }
            if (!(rawTargetClassPath instanceof List<?> targetClassPath)
                    || !targetClassPath.contains(noopOrigin)
                    || !(rawTargetLoader instanceof ClassLoader targetLoader)
                    || !targetLoader.getClass().getName().equals("net.fabricmc.loader.impl.launch.knot.KnotClassLoader")) {
                throw new IllegalStateException("the preLaunch Mod observed an incomplete Fabric origin snapshot");
            }
            Object rawDigest = classDigestMethod.invoke(
                    snapshot, noopOrigin, "dev/rsfabric/noop/RuntimeOriginSnapshotPreLaunchProbe");
            if (!(rawDigest instanceof byte[] digest) || digest.length != 32) {
                throw new IllegalStateException("the preLaunch Mod is not mapped to its exact classpath artifact");
            }
            Class.forName(
                            "dev.rsfabric.frontend.observer.RuntimeClassPathMutationRaceProbe",
                            true,
                            ClassLoader.getSystemClassLoader())
                    .getMethod("assertMutationWasDeniedAfterCapture")
                    .invoke(null);

            ClassLoader fabricLoader = RuntimeOriginSnapshotPreLaunchProbe.class.getClassLoader();
            Class<?> launcherBase = Class.forName(
                    "net.fabricmc.loader.impl.launch.FabricLauncherBase", false, fabricLoader);
            Object launcher = launcherBase.getMethod("getLauncher").invoke(null);
            Class<?> launcherType = Class.forName(
                    "net.fabricmc.loader.impl.launch.FabricLauncher", false, fabricLoader);
            Method addToClassPath = launcherType.getMethod("addToClassPath", Path.class, String[].class);
            Field delegateField = targetLoader.getClass().getDeclaredField("delegate");
            delegateField.setAccessible(true);
            Object delegate = delegateField.get(targetLoader);
            Field allowedPrefixesField = delegate.getClass().getDeclaredField("allowedPrefixes");
            allowedPrefixesField.setAccessible(true);
            Field validParentField = delegate.getClass().getDeclaredField("validParentCodeSources");
            validParentField.setAccessible(true);
            Field codeSourcesField = delegate.getClass().getDeclaredField("codeSources");
            codeSourcesField.setAccessible(true);
            if (!(targetLoader.getParent() instanceof URLClassLoader targetUrls)) {
                throw new IllegalStateException("Knot target classpath is not backed by its pinned URL loader");
            }
            Map<?, ?> allowedPrefixesBefore = new HashMap<>((Map<?, ?>) allowedPrefixesField.get(delegate));
            Set<?> validParentsBefore = new HashSet<>((Set<?>) validParentField.get(delegate));
            Set<?> codeSourcesBefore = new HashSet<>((Set<?>) codeSourcesField.get(delegate));
            if (!(rawParentClassPath instanceof List<?> parentClassPath)
                    || !validParentsBefore.equals(new HashSet<>(parentClassPath))) {
                throw new IllegalStateException(
                        "the immutable origin snapshot differs from Knot's actual parent classpath allowlist");
            }
            URL[] targetUrlsBefore = targetUrls.getURLs();
            boolean lateClassPathDenied = false;
            try {
                addToClassPath.invoke(launcher, noopOrigin, (Object) new String[0]);
            } catch (InvocationTargetException denied) {
                requireMutationDenied(denied, "late addToClassPath");
                lateClassPathDenied = true;
            }
            if (!lateClassPathDenied) {
                throw new IllegalStateException("Fabric accepted a classpath addition after origin snapshot publication");
            }
            if (!allowedPrefixesBefore.equals(allowedPrefixesField.get(delegate))
                    || !codeSourcesBefore.equals(codeSourcesField.get(delegate))
                    || !Arrays.equals(targetUrlsBefore, targetUrls.getURLs())) {
                throw new IllegalStateException("rejected addToClassPath changed Knot classpath policy or URLs");
            }

            boolean directPrefixChangeDenied = false;
            try {
                launcherType.getMethod("setAllowedPrefixes", Path.class, String[].class)
                        .invoke(launcher, noopOrigin, (Object) new String[0]);
            } catch (InvocationTargetException denied) {
                requireMutationDenied(denied, "direct setAllowedPrefixes");
                directPrefixChangeDenied = true;
            }
            boolean directParentChangeDenied = false;
            try {
                launcherType.getMethod("setValidParentClassPath", java.util.Collection.class)
                        .invoke(launcher, List.of());
            } catch (InvocationTargetException denied) {
                requireMutationDenied(denied, "direct setValidParentClassPath");
                directParentChangeDenied = true;
            }
            if (!directPrefixChangeDenied || !directParentChangeDenied
                    || !allowedPrefixesBefore.equals(allowedPrefixesField.get(delegate))
                    || !validParentsBefore.equals(validParentField.get(delegate))
                    || !codeSourcesBefore.equals(codeSourcesField.get(delegate))
                    || !Arrays.equals(targetUrlsBefore, targetUrls.getURLs())) {
                throw new IllegalStateException("rejected classpath policy mutation changed Knot state");
            }

            ClassLoader urlLoader = targetLoader.getParent();
            Method addUrl = urlLoader.getClass().getDeclaredMethod("addURL", URL.class);
            addUrl.setAccessible(true);
            String lateClassName = "dev.rsfabric.noop.blocked.LateUrlProbe_"
                    + UUID.randomUUID().toString().replace("-", "");
            Path lateClassJar = createLateUrlProbeJar(lateClassName);
            boolean forwardedUrlDenied = false;
            boolean directUrlSinkDenied = false;
            boolean reflectiveRawSinkAbsent = false;
            boolean lateUrlClassUnloadable;
            try {
                URL lateClassUrl = lateClassJar.toUri().toURL();
                try {
                    Method addUrlForward = targetLoader.getClass().getMethod("addUrlFwd", URL.class);
                    addUrlForward.setAccessible(true);
                    addUrlForward.invoke(targetLoader, lateClassUrl);
                } catch (InvocationTargetException denied) {
                    requireMutationDenied(denied, "direct reflective Knot URL forwarding");
                    forwardedUrlDenied = true;
                }
                try {
                    Method rawSink = urlLoader.getClass().getDeclaredMethod("$rsfabric$addURL", URL.class);
                    rawSink.setAccessible(true);
                    rawSink.invoke(urlLoader, lateClassUrl);
                } catch (NoSuchMethodException absent) {
                    reflectiveRawSinkAbsent = true;
                }
                try {
                    addUrl.invoke(urlLoader, lateClassUrl);
                } catch (InvocationTargetException denied) {
                    requireMutationDenied(denied, "direct reflective Knot URL sink");
                    directUrlSinkDenied = true;
                }
                try {
                    Class.forName(lateClassName, false, urlLoader);
                    lateUrlClassUnloadable = false;
                } catch (ClassNotFoundException expected) {
                    lateUrlClassUnloadable = true;
                }
                if (!forwardedUrlDenied || !reflectiveRawSinkAbsent || !directUrlSinkDenied
                        || !lateUrlClassUnloadable
                        || !Arrays.equals(targetUrlsBefore, targetUrls.getURLs())
                        || !codeSourcesBefore.equals(codeSourcesField.get(delegate))) {
                    throw new IllegalStateException(
                            "rejected reflective URL mutation changed Knot state or exposed the late URL class");
                }
            } finally {
                Files.deleteIfExists(lateClassJar);
            }
            Class.forName(
                            "dev.rsfabric.noop.RuntimeOriginSnapshotTcclSwapPlugin",
                            true,
                            RuntimeOriginSnapshotPreLaunchProbe.class.getClassLoader())
                    .getMethod("restoreContextClassLoaderAfterProbe")
                    .invoke(null);
            armDefinitionAdmissionProbe(targetLoader);
            System.out.println(
                    "RS_FABRIC_RUNTIME_ORIGIN_SNAPSHOT_PRELAUNCH_CONTROL_OK"
                            + " noop_mod=true noop_source=true late_classpath_denied=true"
                            + " direct_prefix_denied=true parent_policy_denied=true policy_unchanged=true"
                            + " parent_snapshot_matches_delegate=true"
                            + " direct_url_forward_denied=true direct_url_sink_denied=true"
                            + " reflective_raw_sink_absent=true late_url_class_unloadable=true"
                            + " snapshot_before_mixin_plugin=true other_mod_file_mutated_after_capture=true"
                            + " tccl_shadow_ignored=true concurrent_mutation_denied=true"
                            + " target_loader=" + targetLoader.getClass().getName());
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("preLaunch snapshot lookup failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("preLaunch snapshot API is unavailable", error);
        } catch (IOException error) {
            throw new IllegalStateException("could not create the late URL classpath mutation probe", error);
        }
    }

    private static Path createLateUrlProbeJar(String className) throws IOException {
        String internalName = className.replace('.', '/');
        Path jar = Files.createTempFile("rsfabric-runtime-origin-late-url-", ".jar");
        boolean complete = false;
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
            output.putNextEntry(new JarEntry(internalName + ".class"));
            output.write(minimalPublicClass(internalName));
            output.closeEntry();
            complete = true;
            return jar;
        } finally {
            if (!complete) Files.deleteIfExists(jar);
        }
    }

    private static void armDefinitionAdmissionProbe(ClassLoader targetLoader) {
        if (!Boolean.getBoolean("rsfabric.definitionAdmission.fabricLiveProbe")) return;
        try {
            Class<?> agent = Class.forName(
                    "dev.rsfabric.frontend.observer.RuntimeDefinitionAdmissionFabricSmokeTestAgent",
                    true,
                    ClassLoader.getSystemClassLoader());
            agent.getMethod("arm", ClassLoader.class, String.class, String.class).invoke(
                    null,
                    targetLoader,
                    "dev.rsfabric.noop.RuntimeDefinitionAdmissionReceiptBackedProbe",
                    "dev.rsfabric.noop.RuntimeDefinitionAdmissionReceiptlessProbe");
            System.out.printf(
                    "RS_FABRIC_RUNTIME_DEFINITION_ADMISSION_ARMED transformer_registration_closed=true target_loader=%s%n",
                    targetLoader.getClass().getName());
        } catch (InvocationTargetException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            if (cause instanceof Error fatal) throw fatal;
            throw new IllegalStateException("could not arm the Fabric live definition gate", cause);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Fabric live definition test agent is unavailable", failure);
        }
    }

    private static byte[] minimalPublicClass(String internalName) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(128);
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(0xCAFEBABE);
            output.writeShort(0);
            output.writeShort(61);
            output.writeShort(10);
            output.writeByte(1);
            output.writeUTF(internalName);
            output.writeByte(7);
            output.writeShort(1);
            output.writeByte(1);
            output.writeUTF("java/lang/Object");
            output.writeByte(7);
            output.writeShort(3);
            output.writeByte(1);
            output.writeUTF("<init>");
            output.writeByte(1);
            output.writeUTF("()V");
            output.writeByte(1);
            output.writeUTF("Code");
            output.writeByte(12);
            output.writeShort(5);
            output.writeShort(6);
            output.writeByte(10);
            output.writeShort(4);
            output.writeShort(8);
            output.writeShort(0x0021);
            output.writeShort(2);
            output.writeShort(4);
            output.writeShort(0);
            output.writeShort(0);
            output.writeShort(1);
            output.writeShort(1);
            output.writeShort(5);
            output.writeShort(6);
            output.writeShort(1);
            output.writeShort(7);
            output.writeInt(17);
            output.writeShort(1);
            output.writeShort(1);
            output.writeInt(5);
            output.writeByte(0x2a);
            output.writeByte(0xb7);
            output.writeShort(9);
            output.writeByte(0xb1);
            output.writeShort(0);
            output.writeShort(0);
            output.writeShort(0);
        }
        return bytes.toByteArray();
    }

    private static void requireMutationDenied(InvocationTargetException denied, String operation) {
        Throwable cause = denied.getCause();
        if (!(cause instanceof IllegalStateException)
                || cause.getMessage() == null
                || !cause.getMessage().contains("RS_FABRIC_RUNTIME_CLASS_PATH_ADDITION_DENIED")) {
            throw new IllegalStateException(operation + " failed for an unexpected reason", cause);
        }
    }
}
