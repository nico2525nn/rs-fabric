package dev.rsfabric.nestedprobe;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Live child-Mod assertion that the exact Loader output artifact was snapshotted after remapping. */
public final class NestedModProbe implements PreLaunchEntrypoint {
    private static final String TEST_PROPERTY = "rsfabric.observer.runtimeOriginSnapshotProbe";
    private static final String MOD_ID = "rs_fabric_nested_probe_mod";
    private static final String WITNESS_ENTRY = "dev/rsfabric/nestedprobe/RemapWitness.class";
    private static final String ORIGINAL_INTERMEDIARY_DESCRIPTOR = "Lnet/minecraft/class_3176;";
    private static final String REMAPPED_NAMED_DESCRIPTOR =
            "Lnet/minecraft/server/dedicated/MinecraftDedicatedServer;";

    @Override
    public void onPreLaunch() {
        if (!Boolean.getBoolean(TEST_PROPERTY)) return;
        try {
            Class<?> agent = Class.forName(
                    "dev.rsfabric.frontend.observer.PostMixinObserverAgent", true,
                    ClassLoader.getSystemClassLoader());
            Object snapshot = agent.getMethod("runtimeClassOriginSnapshot").invoke(null);
            Object rawIds = snapshot.getClass().getMethod("modIds").invoke(snapshot);
            Object rawOrigins = snapshot.getClass().getMethod("originsForMod", String.class).invoke(snapshot, MOD_ID);
            Object rawTargetClassPath = snapshot.getClass().getMethod("targetClassPath").invoke(snapshot);
            Object rawDigest = null;
            if (rawOrigins instanceof Set<?> origins && origins.size() == 1
                    && origins.iterator().next() instanceof Path origin
                    && rawTargetClassPath instanceof List<?> targetClassPath
                    && targetClassPath.contains(origin)) {
                rawDigest = snapshot.getClass().getMethod("classDigest", Path.class, String.class)
                        .invoke(snapshot, origin, WITNESS_ENTRY.substring(0, WITNESS_ENTRY.length() - ".class".length()));
                verifyRemappedArtifact(origin, (Set<?>) rawIds, (byte[]) rawDigest);
            }
            if (rawDigest == null) {
                throw new IllegalStateException("nested Mod origin is absent from the target classpath snapshot");
            }
            System.out.println("RS_FABRIC_NESTED_ORIGIN_SNAPSHOT_LIVE_OK child=" + MOD_ID
                    + " runtime_remap=true exact_artifact=true");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("could not inspect the nested Mod runtime-origin snapshot", error);
        } catch (IOException | NoSuchAlgorithmException error) {
            throw new IllegalStateException("could not validate the Fabric-remapped nested Mod artifact", error);
        }
    }

    private static void verifyRemappedArtifact(Path origin, Set<?> rawIds, byte[] snapshotDigest)
            throws IOException, NoSuchAlgorithmException {
        if (rawIds == null || !rawIds.contains(MOD_ID) || snapshotDigest == null || snapshotDigest.length != 32
                || !origin.getFileName().toString().endsWith(".jar")) {
            throw new IllegalStateException("nested Mod snapshot has an invalid identity, digest, or runtime path");
        }
        byte[] expectedInputDigest;
        try (InputStream digestResource = NestedModProbe.class.getResourceAsStream(
                "/META-INF/rs-fabric-nested-probe-input-sha256.txt")) {
            if (digestResource == null) {
                throw new IllegalStateException("nested remap witness input digest resource is missing");
            }
            expectedInputDigest = HexFormat.of().parseHex(
                    new String(digestResource.readAllBytes(), StandardCharsets.US_ASCII).trim());
        }

        try (ZipFile runtimeJar = new ZipFile(origin.toFile())) {
            ZipEntry witness = runtimeJar.getEntry(WITNESS_ENTRY);
            if (witness == null || witness.isDirectory()) {
                throw new IllegalStateException("Fabric remap output omitted the nested remap witness class");
            }
            byte[] runtimeBytes;
            try (InputStream input = runtimeJar.getInputStream(witness)) {
                runtimeBytes = input.readAllBytes();
            }
            byte[] runtimeDigest = MessageDigest.getInstance("SHA-256").digest(runtimeBytes);
            String classFileConstants = new String(runtimeBytes, StandardCharsets.ISO_8859_1);
            if (!MessageDigest.isEqual(snapshotDigest, runtimeDigest)
                    || MessageDigest.isEqual(expectedInputDigest, runtimeDigest)
                    || classFileConstants.contains(ORIGINAL_INTERMEDIARY_DESCRIPTOR)
                    || !classFileConstants.contains(REMAPPED_NAMED_DESCRIPTOR)) {
                throw new IllegalStateException(
                        "Fabric did not remap and snapshot the exact nested witness class bytes");
            }
        }
    }
}
