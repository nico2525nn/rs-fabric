package dev.rsfabric.frontend;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Test-only process halt at vanilla's playerdata backup rename during the admitted callback save. */
public final class M3VanillaPlayerDataBackupCrashProbe {
    private static final String PROPERTY = "rsfabric.m3.crashAfterVanillaPlayerDataBackup";

    private M3VanillaPlayerDataBackupCrashProbe() {}

    public static void haltAfterBackupRename(Path source, Path target) {
        if (!Boolean.getBoolean(PROPERTY) || source == null || target == null) {
            return;
        }
        Path directory = source.getParent();
        String sourceName = source.getFileName() == null ? "" : source.getFileName().toString();
        String targetName = target.getFileName() == null ? "" : target.getFileName().toString();
        if (directory == null
                || target.getParent() == null
                || !directory.equals(target.getParent())
                || directory.getFileName() == null
                || !"playerdata".equals(directory.getFileName().toString())
                || !sourceName.endsWith(".dat")
                || !sourceName.substring(0, sourceName.length() - ".dat".length())
                        .concat(".dat_old")
                        .equals(targetName)) {
            return;
        }
        String uuidPart = sourceName.substring(0, sourceName.length() - ".dat".length());
        UUID playerUuid;
        try {
            playerUuid = UUID.fromString(uuidPart);
        } catch (IllegalArgumentException invalidName) {
            return;
        }
        if (!playerUuid.toString().equals(uuidPart)
                || !M3PlayerSessionBridge.hasPendingInventoryCallbackPlayerDataSave(playerUuid)) {
            return;
        }
        try {
            if (!M3PlayerDataFileReadback.hasSingleVanillaDiamondTemporaryFile(directory, playerUuid)) {
                haltFailure("exact-callback-vanilla-temporary-file-not-found");
                return;
            }
        } catch (IOException invalidPlayerData) {
            haltFailure("callback-vanilla-temporary-file-invalid");
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_HALT exit=87 uuid=%s "
                        + "dat_exists=false dat_old_exists=true incoming_callback_temp=true wal_pending=true%n",
                playerUuid);
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(87);
    }

    private static void haltFailure(String reason) {
        System.err.printf("RS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_PROBE_FAILED reason=%s%n", reason);
        System.err.flush();
        Runtime.getRuntime().halt(88);
    }
}
