package dev.rsfabric.frontend.observer;

import java.nio.file.Path;
import java.util.Set;

/** Immutable provenance attached to one definition-authority decision. */
public record RuntimeDefinitionEvidence(
        int definitionFlags,
        Path sourceOrigin,
        Set<String> sourceModIds,
        boolean definitionReceiptBacked,
        boolean lookupHostReceiptBacked,
        boolean trustedRuntimeArtifact,
        boolean hiddenClass,
        RuntimeDefinitionRoute verifiedJdkRuntimeRoute,
        boolean trustedJdkRuntimeHost) {
    static void prepareForDefinitionAdmission() {
        withoutSource(0, false, RuntimeDefinitionRoute.NONE);
        withoutSource(0x2, true, RuntimeDefinitionRoute.NONE);
        trustedJdkHidden(0xf, RuntimeDefinitionRoute.LAMBDA_METAFAC);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_DIRECT_HANDLE);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_INDY_TARGET_METHOD);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_RECORD_OBJECT_METHODS_EQUALS);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_BOOTSTRAP_VARARGS_ADAPTER);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_INDY_BOOTSTRAP_ADAPTER);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_METHOD_HANDLE_CONSTANT_LINK);
        trustedJdkHidden(0xa, RuntimeDefinitionRoute.LAMBDA_FORM_INDY_CUSTOMIZE);
        withoutSource(0, false, RuntimeDefinitionRoute.JDK_DYNAMIC_PROXY);
        new RuntimeDefinitionEvidence(0x3, Path.of("."), Set.of(), false, true,
                true, true, RuntimeDefinitionRoute.LAMBDA_METAFAC, false);
    }

    public RuntimeDefinitionEvidence {
        sourceModIds = sourceModIds == null ? Set.of() : Set.copyOf(sourceModIds);
        verifiedJdkRuntimeRoute = verifiedJdkRuntimeRoute == null
                ? RuntimeDefinitionRoute.NONE
                : verifiedJdkRuntimeRoute;
        if (sourceOrigin == null && (!sourceModIds.isEmpty() || trustedRuntimeArtifact)) {
            throw new IllegalArgumentException("definition evidence has origin owners without an origin");
        }
        if (trustedRuntimeArtifact && !sourceModIds.isEmpty()) {
            throw new IllegalArgumentException("a Mod origin cannot be treated as a trusted runtime artifact");
        }
        if (hiddenClass && definitionReceiptBacked) {
            throw new IllegalArgumentException("hidden class bytes cannot use an ordinary source receipt");
        }
        if (!hiddenClass && verifiedJdkRuntimeRoute != RuntimeDefinitionRoute.NONE
                && verifiedJdkRuntimeRoute != RuntimeDefinitionRoute.JDK_DYNAMIC_PROXY) {
            throw new IllegalArgumentException("this JDK code-generation route requires a hidden class definition");
        }
        if (verifiedJdkRuntimeRoute == RuntimeDefinitionRoute.JDK_DYNAMIC_PROXY
                && (hiddenClass || definitionFlags != 0 || definitionReceiptBacked || lookupHostReceiptBacked
                        || trustedRuntimeArtifact || sourceOrigin != null || !sourceModIds.isEmpty()
                        || trustedJdkRuntimeHost)) {
            throw new IllegalArgumentException("JDK proxy evidence must be a source-less named generation route");
        }
        if (trustedJdkRuntimeHost && (!hiddenClass || verifiedJdkRuntimeRoute == RuntimeDefinitionRoute.NONE
                || lookupHostReceiptBacked || sourceOrigin != null || !sourceModIds.isEmpty())) {
            throw new IllegalArgumentException("trusted JDK host evidence is only valid for authenticated source-less JDK code generation");
        }
    }

    static RuntimeDefinitionEvidence withoutSource(
            int definitionFlags, boolean hiddenClass, RuntimeDefinitionRoute verifiedJdkRuntimeRoute) {
        return new RuntimeDefinitionEvidence(definitionFlags, null, Set.of(), false, false,
                false, hiddenClass, verifiedJdkRuntimeRoute, false);
    }

    static RuntimeDefinitionEvidence trustedJdkHidden(int definitionFlags, RuntimeDefinitionRoute route) {
        return new RuntimeDefinitionEvidence(definitionFlags, null, Set.of(), false, false,
                false, true, route, true);
    }
}
