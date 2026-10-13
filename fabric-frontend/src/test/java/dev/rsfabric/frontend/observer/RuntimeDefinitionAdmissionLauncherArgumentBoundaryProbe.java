package dev.rsfabric.frontend.observer;

/** Minimal application entrypoint for native-agent launcher-boundary regressions. */
public final class RuntimeDefinitionAdmissionLauncherArgumentBoundaryProbe {
    private RuntimeDefinitionAdmissionLauncherArgumentBoundaryProbe() {}

    public static void main(String[] arguments) {
        if (arguments.length == 1 && "--verify-safe-option-properties".equals(arguments[0])) {
            requireProperty("contact", "user@example.com");
            requireProperty("feature", "prefix DisableAttachMechanism suffix");
            requireProperty("probe", "contains-agentpath-but-is-not-one");
            requireProperty("doubleQuoted", "double quote -agentpath text");
            System.out.println("RS_FABRIC_SAFE_OPTION_ENVIRONMENT_VALUES_OK");
        }
        // For the boundary regression, a successful launch means the native gate
        // trusted application arguments as VM options.
    }

    private static void requireProperty(String name, String expected) {
        String actual = System.getProperty(name);
        if (!expected.equals(actual)) {
            throw new AssertionError("unexpected " + name + " property: " + actual);
        }
    }
}
