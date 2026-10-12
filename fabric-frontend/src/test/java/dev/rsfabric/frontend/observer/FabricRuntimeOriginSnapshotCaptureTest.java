package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

final class FabricRuntimeOriginSnapshotCaptureTest {
    private static class AuthenticatedLauncher {}

    private static final class LauncherSubclass extends AuthenticatedLauncher {}

    @Test
    void requiresTheExactAuthenticatedLauncherClassInstance() {
        assertDoesNotThrow(() -> FabricRuntimeOriginSnapshotCapture.requireAuthenticatedKnotLauncher(
                AuthenticatedLauncher.class, new AuthenticatedLauncher()));
        assertThrows(IllegalStateException.class, () ->
                FabricRuntimeOriginSnapshotCapture.requireAuthenticatedKnotLauncher(
                        AuthenticatedLauncher.class, new LauncherSubclass()));
        assertThrows(IllegalStateException.class, () ->
                FabricRuntimeOriginSnapshotCapture.requireAuthenticatedKnotLauncher(
                        AuthenticatedLauncher.class, null));
    }

    @Test
    void rejectsFabricCompatibilityTargetLoaderUntilItsUrlMutationSinkIsGuarded() throws Exception {
        Class<?> compatibilityTarget = Class.forName(
                "net.fabricmc.loader.impl.launch.knot.KnotCompatibilityClassLoader", false,
                ClassLoader.getSystemClassLoader());
        assertThrows(IllegalStateException.class, () ->
                FabricRuntimeOriginSnapshotCapture.requireSupportedTargetClass(
                        compatibilityTarget, AuthenticatedLauncher.class));
        assertDoesNotThrow(() -> FabricRuntimeOriginSnapshotCapture.requireSupportedTargetClass(
                AuthenticatedLauncher.class, AuthenticatedLauncher.class));
    }
}
