package dev.rsfabric.frontend;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
        Path incomingTemporary;
        try {
            incomingTemporary = findIncomingTemporary(directory, playerUuid);
            if (incomingTemporary == null) {
                haltFailure("exact-callback-vanilla-temporary-file-not-found");
                return;
            }
            Path malformedTemporary = directory.resolve(playerUuid + "-99999999999999999999.dat");
            Path unverifiedSidecar = directory.resolve(playerUuid + "-backup.dat");
            Files.copy(incomingTemporary, unverifiedSidecar);
            try (FileChannel channel = FileChannel.open(unverifiedSidecar, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            try (FileChannel channel = FileChannel.open(
                    malformedTemporary,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer incompleteHeader = ByteBuffer.wrap(new byte[] {0x1f, (byte) 0x8b, 0x08});
                while (incompleteHeader.hasRemaining()) {
                    channel.write(incompleteHeader);
                }
                channel.force(true);
            }
            try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
                channel.force(true);
            }
        } catch (IOException invalidPlayerData) {
            haltFailure("callback-vanilla-temporary-file-injection-failed");
            return;
        }
        System.out.printf(
                "RS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_HALT exit=87 uuid=%s incoming_temp=%s "
                        + "dat_exists=false dat_old_exists=true incoming_callback_temp=true "
                        + "incomplete_temp_injected=true unverified_sidecar_injected=true wal_pending=true%n",
                playerUuid, incomingTemporary.getFileName());
        System.out.flush();
        System.err.flush();
        Runtime.getRuntime().halt(87);
    }

    private static void haltFailure(String reason) {
        System.err.printf("RS_FABRIC_M3_VANILLA_PLAYERDATA_BACKUP_CRASH_PROBE_FAILED reason=%s%n", reason);
        System.err.flush();
        Runtime.getRuntime().halt(88);
    }

    static Path findIncomingTemporary(Path directory, UUID playerUuid) throws IOException {
        Path incomingTemporary =
                M3PlayerDataFileReadback.findSingleVanillaDiamondTemporaryFile(directory, playerUuid);
        if (incomingTemporary != null) {
            System.err.printf(
                    "RS_FABRIC_M3_VANILLA_PLAYERDATA_TEMP_DISCOVERED name=%s size=%d%n",
                    incomingTemporary.getFileName(), Files.size(incomingTemporary));
            System.err.flush();
        }
        return incomingTemporary;
    }
}
