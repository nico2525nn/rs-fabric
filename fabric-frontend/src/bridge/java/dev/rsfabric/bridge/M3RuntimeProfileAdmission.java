package dev.rsfabric.bridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

/** Runtime-only M3 capability checks shared by the observer agent and frontend. */
public final class M3RuntimeProfileAdmission {
    public static final String RUST_WORLD_TIME_PROPERTY = "rsfabric.m3.rustWorldTime";
    public static final String REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY =
            "rsfabric.m3.rustWorldTime.requireTransformEvidence";
    public static final String TIME_TRANSFORM_EVIDENCE_PROPERTY =
            "rsfabric.m3.rustWorldTime.transformEvidence";
    public static final String TIME_TRANSFORM_EVIDENCE_SHA256 = expectedTimeTransformEvidenceSha256();
    private static final AtomicReference<Boolean> PERSISTENT_PROFILE_ADMISSION = new AtomicReference<>();

    private M3RuntimeProfileAdmission() {}

    /**
     * Rust time remains opt-in. The persistent installed-server profile also requires a
     * same-process post-Mixin observation before any Java or Rust tick path treats it as active.
     */
    public static boolean isRustWorldTimeEnabled() {
        if (!isRustWorldTimeRequested()) {
            return false;
        }
        if (!Boolean.getBoolean(REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY)) {
            return true;
        }
        Boolean admitted = PERSISTENT_PROFILE_ADMISSION.get();
        if (admitted != null) {
            return admitted;
        }
        boolean currentEvidenceVerified = TIME_TRANSFORM_EVIDENCE_SHA256.equals(
                System.getProperty(TIME_TRANSFORM_EVIDENCE_PROPERTY, ""));
        PERSISTENT_PROFILE_ADMISSION.compareAndSet(null, currentEvidenceVerified);
        return Boolean.TRUE.equals(PERSISTENT_PROFILE_ADMISSION.get());
    }

    /** True when Rust time was requested, including a fail-closed runtime fallback. */
    public static boolean isRustWorldTimeRequested() {
        return Boolean.getBoolean(RUST_WORLD_TIME_PROPERTY);
    }

    /** Returns only evidence admitted for the persistent installed-server profile. */
    public static String currentTimeTransformEvidence() {
        if (!isRustWorldTimeRequested()
                || !Boolean.getBoolean(REQUIRE_TIME_TRANSFORM_EVIDENCE_PROPERTY)
                || !isRustWorldTimeEnabled()) {
            return "";
        }
        String evidence = System.getProperty(TIME_TRANSFORM_EVIDENCE_PROPERTY, "");
        return TIME_TRANSFORM_EVIDENCE_SHA256.equals(evidence) ? evidence : "";
    }

    /** Clears process-local admission before a new JVM begins loading Minecraft classes. */
    public static void resetForNewProcess() {
        PERSISTENT_PROFILE_ADMISSION.set(null);
        System.clearProperty(TIME_TRANSFORM_EVIDENCE_PROPERTY);
    }

    private static String expectedTimeTransformEvidenceSha256() {
        String canonical = String.join(
                "\0",
                "rs-fabric-m3-rust-time-transform-v1",
                "net/minecraft/class_3218",
                "net.fabricmc.loader.impl.launch.knot.KnotClassLoader",
                "dev.rsfabric.frontend.mixin.ServerWorldTimeAuthorityMixin",
                "$rsfabric$applyRustOwnedWorldTime",
                "(Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;)V");
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }
}
