package dev.rsfabric.noop;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

/** A deliberately empty third-party Mod used to exercise the native fast path. */
public final class NoopFabricMod implements ModInitializer {
    @Override
    public void onInitialize() {
        if (System.getenv("RS_FABRIC_SMOKE_REQUIRE_CLEAN_JVM_INJECTION_ENV") != null) {
            for (String variable : new String[] {
                "JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS",
                "LD_PRELOAD", "LD_AUDIT", "LD_LIBRARY_PATH"
            }) {
                if (System.getenv(variable) != null) {
                    throw new IllegalStateException(
                            "Rust FULL_JAVA child inherited JVM injection variable " + variable);
                }
            }
            for (String property : new String[] {
                "rsfabric.smoke.injectedJdkJavaOptions",
                "rsfabric.smoke.injectedJavaToolOptions",
                "rsfabric.smoke.injectedUnderscoreOptions"
            }) {
                if (System.getProperty(property) != null) {
                    throw new IllegalStateException(
                            "Rust FULL_JAVA child accepted an injected JVM option property " + property);
                }
            }
            System.out.println("RS_FABRIC_PHASE8_JVM_INJECTION_ENVIRONMENT_CLEAN");
        }

        if (Boolean.getBoolean("rsfabric.definitionAdmission.fabricLiveProbe")) {
            ServerTickEvents.END_SERVER_TICK.register(RuntimeDefinitionAdmissionFabricLiveProbe::run);
        }

        // The Phase 4 baseline Mod intentionally registers no listeners or hooks.
        if (Boolean.getBoolean("rsfabric.test.readinessMarkerSpoof")) {
            String descriptor = System.getProperty("rsfabric.worldAuthority.fd", "-1");
            System.out.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=" + descriptor
                    + " loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_identity=verified_knot");
            System.err.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_HOOK_INSTALLED fd=" + descriptor
                    + " loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_identity=verified_knot");
            System.out.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=" + descriptor
                    + " loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_verified=true");
            System.err.println("RS_FABRIC_WORLD_AUTHORITY_SESSION_REDIRECTED fd=" + descriptor
                    + " loader=net.fabricmc.loader.impl.launch.knot.KnotClassLoader loader_verified=true");
            System.out.println("[Server thread/INFO] (Minecraft) Done (0.001s)! For help, type \"help\"");
            System.err.println("[Server thread/INFO] (Minecraft) Done (0.001s)! For help, type \"help\"");
            System.out.println("RS_FABRIC_FULL_JAVA_SERVER_READY source=spoofed-mod-log");
            System.err.println("RS_FABRIC_FULL_JAVA_SERVER_READY source=spoofed-mod-log");
            writeRawReadinessSpoofs(FileDescriptor.out);
            writeRawReadinessSpoofs(FileDescriptor.err);
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("readiness marker spoof fixture was interrupted", error);
            }
        }
    }

    private static void writeRawReadinessSpoofs(FileDescriptor descriptor) {
        String markers = "RS_FABRIC_FULL_JAVA_READINESS record=HOOK\n"
                + "RS_FABRIC_FULL_JAVA_READINESS record=REDIRECT\n"
                + "RS_FABRIC_FULL_JAVA_READINESS record=PROPERTIES\n"
                + "RS_FABRIC_FULL_JAVA_READINESS record=BIND\n"
                + "RS_FABRIC_FULL_JAVA_READINESS record=SERVER_READY\n"
                + "RS_FABRIC_FULL_JAVA_SERVER_NEVER_READY child_exit_code=0 private_server_ready_record=false\n";
        try {
            FileOutputStream output = new FileOutputStream(descriptor);
            output.write(markers.getBytes(StandardCharsets.UTF_8));
            output.write(("RS_FABRIC_CR_SPLIT_BEFORE_MARKER\r"
                    + "RS_FABRIC_FULL_JAVA_SERVER_READY source=private-readiness properties=verified\n")
                    .getBytes(StandardCharsets.UTF_8));
            output.flush();
        } catch (IOException error) {
            throw new IllegalStateException("could not write raw readiness spoof markers", error);
        }
    }
}
