package dev.rsfabric.noop;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
            Method targetLoaderMethod = snapshot.getClass().getMethod("targetClassLoader");
            Object rawModIds = modIdsMethod.invoke(snapshot);
            Object rawNoopOrigins = originsForModMethod.invoke(snapshot, "rs_fabric_noop_mod");
            Object rawTargetClassPath = targetClassPathMethod.invoke(snapshot);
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

            URL mutationUrl;
            try {
                mutationUrl = noopOrigin.toUri().toURL();
            } catch (java.net.MalformedURLException error) {
                throw new IllegalStateException("no-op Mod origin is not a local URL", error);
            }
            boolean forwardedUrlDenied = false;
            try {
                Method addUrlForward = targetLoader.getClass().getMethod("addUrlFwd", URL.class);
                addUrlForward.setAccessible(true);
                addUrlForward.invoke(targetLoader, mutationUrl);
            } catch (InvocationTargetException denied) {
                requireMutationDenied(denied, "direct reflective Knot URL forwarding");
                forwardedUrlDenied = true;
            }
            ClassLoader urlLoader = targetLoader.getParent();
            Method addUrl = urlLoader.getClass().getDeclaredMethod("addURL", URL.class);
            addUrl.setAccessible(true);
            boolean directUrlSinkDenied = false;
            try {
                addUrl.invoke(urlLoader, mutationUrl);
            } catch (InvocationTargetException denied) {
                requireMutationDenied(denied, "direct reflective Knot URL sink");
                directUrlSinkDenied = true;
            }
            if (!forwardedUrlDenied || !directUrlSinkDenied
                    || !Arrays.equals(targetUrlsBefore, targetUrls.getURLs())
                    || !codeSourcesBefore.equals(codeSourcesField.get(delegate))) {
                throw new IllegalStateException("rejected reflective URL mutation changed Knot classpath state");
            }
            Class.forName(
                            "dev.rsfabric.noop.RuntimeOriginSnapshotTcclSwapPlugin",
                            true,
                            RuntimeOriginSnapshotPreLaunchProbe.class.getClassLoader())
                    .getMethod("restoreContextClassLoaderAfterProbe")
                    .invoke(null);
            System.out.println(
                    "RS_FABRIC_RUNTIME_ORIGIN_SNAPSHOT_PRELAUNCH_CONTROL_OK"
                            + " noop_mod=true noop_source=true late_classpath_denied=true"
                            + " direct_prefix_denied=true parent_policy_denied=true policy_unchanged=true"
                            + " direct_url_forward_denied=true direct_url_sink_denied=true"
                            + " snapshot_before_mixin_plugin=true other_mod_file_mutated_after_capture=true"
                            + " tccl_shadow_ignored=true concurrent_mutation_denied=true"
                            + " target_loader=" + targetLoader.getClass().getName());
        } catch (InvocationTargetException error) {
            throw new IllegalStateException("preLaunch snapshot lookup failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("preLaunch snapshot API is unavailable", error);
        }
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
