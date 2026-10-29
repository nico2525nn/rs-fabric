package dev.rsfabric.frontend;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import java.util.zip.GZIPInputStream;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtTagSizeTracker;

/** Exact readback of the bounded inventory callback from the vanilla playerdata file. */
final class M3PlayerDataFileReadback {
    static final int MAX_PLAYERDATA_BYTES = 16 * 1024 * 1024;
    private static final long MAX_PLAYERDATA_NBT_BYTES = 64L * 1024 * 1024;
    private static final String EXPECTED_ITEM = "minecraft:diamond";
    private static final String FORCE_FAILURE_INJECTION_ENV =
            "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE";

    @FunctionalInterface
    interface ForceFailureInjector {
        void beforeForce(String boundary) throws IOException;
    }

    record Result(long byteLength, String sha256, int inventoryEntries) {
        Result {
            if (byteLength <= 0 || byteLength > MAX_PLAYERDATA_BYTES
                    || sha256 == null || !sha256.matches("[0-9a-f]{64}")
                    || inventoryEntries != 1) {
                throw new IllegalArgumentException("M3 playerdata readback result is invalid");
            }
        }
    }

    private M3PlayerDataFileReadback() {}

    static Result verifySingleDiamondCallback(Path playerDataDirectory, UUID expectedPlayerUuid) throws IOException {
        Path file = requirePlayerDataFile(playerDataDirectory, expectedPlayerUuid);
        byte[] encoded = readBoundedFile(file);
        NbtCompound playerData = readBoundedCompressed(encoded, MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        requirePlayerUuid(playerData, expectedPlayerUuid);
        requireInventoryState(playerData, true, "M3 callback playerdata does not contain the exact slot-zero Diamond transition");
        return new Result(
                encoded.length,
                sha256(encoded),
                playerData.getList("Inventory", NbtElement.COMPOUND_TYPE).size());
    }

    /** Forces the vanilla-written playerdata file and its directory before issuing a Rust receipt. */
    static Result forceAndVerifySingleDiamondCallback(Path playerDataDirectory, UUID expectedPlayerUuid)
            throws IOException {
        return forceAndVerifySingleDiamondCallback(
                playerDataDirectory, expectedPlayerUuid, M3PlayerDataFileReadback::injectForceFailure);
    }

    static Result forceAndVerifySingleDiamondCallback(
            Path playerDataDirectory, UUID expectedPlayerUuid, ForceFailureInjector failureInjector)
            throws IOException {
        Path file = requirePlayerDataFile(playerDataDirectory, expectedPlayerUuid);
        forceFileAndDirectory(file, file.getParent(), failureInjector);
        return verifySingleDiamondCallback(playerDataDirectory, expectedPlayerUuid);
    }

    /**
     * Reconciles the narrowly admitted callback slot from a persisted world-action WAL. Atomic rename
     * ensures a crash leaves either the exact prior vanilla file or the complete replacement file.
     */
    static void reconcileCallbackTransition(
            Path playerDataDirectory,
            M3WorldCommitPersistentState.PlayerInventoryTransition transition,
            boolean commitAfterState) throws IOException {
        if (transition == null) {
            throw new IllegalArgumentException("M3 playerdata recovery requires its WAL transition");
        }
        Path directory = requirePlayerDataDirectory(playerDataDirectory);
        removeInterruptedTemporaryFiles(directory, transition.playerUuid());
        Path file = directory.resolve(transition.playerUuid() + ".dat");
        Path source = findVanillaPlayerDataRecoverySource(directory, transition.playerUuid(), file);
        byte[] encoded = readBoundedFile(source);
        NbtCompound playerData = readBoundedCompressed(encoded, MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        requirePlayerUuid(playerData, transition.playerUuid());
        boolean isBefore = inventoryMatches(playerData, false, transition);
        boolean isAfter = inventoryMatches(playerData, true, transition);
        if (!isBefore && !isAfter) {
            throw new IOException("M3 playerdata WAL recovery found inventory outside both exact transition states");
        }
        if ((commitAfterState && isAfter) || (!commitAfterState && isBefore)) {
            if (source.equals(file)) {
                forceFileAndDirectory(file, directory);
                removeVanillaPlayerDataTemporaryFiles(directory, transition.playerUuid());
                return;
            }
        }

        NbtList inventory = new NbtList();
        if (commitAfterState) {
            NbtCompound item = new NbtCompound();
            item.putString("id", transition.afterItemId());
            item.putByte("Count", (byte) transition.afterCount());
            item.putByte("Slot", (byte) transition.slot());
            inventory.add(item);
        }
        playerData.put("Inventory", inventory);
        byte[] replacement = encodeCompressed(playerData);
        if (replacement.length <= 0 || replacement.length > MAX_PLAYERDATA_BYTES) {
            throw new IOException("M3 playerdata recovery replacement exceeds the bounded vanilla file size");
        }
        replaceAtomically(directory, source, file, transition, commitAfterState, replacement);
        byte[] readback = readBoundedFile(file);
        NbtCompound restored = readBoundedCompressed(readback, MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        requirePlayerUuid(restored, transition.playerUuid());
        if (!inventoryMatches(restored, commitAfterState, transition)) {
            throw new IOException("M3 playerdata recovery replacement did not read back its exact inventory state");
        }
        forceFileAndDirectory(file, directory);
        removeVanillaPlayerDataTemporaryFiles(directory, transition.playerUuid());
    }

    private static Path findVanillaPlayerDataRecoverySource(Path directory, UUID playerUuid, Path playerFile)
            throws IOException {
        List<Path> temporaryFiles = findVanillaPlayerDataTemporaryFiles(directory, playerUuid);
        Path regularPlayerFile = requireRecoveryCandidateIfPresent(directory, playerFile);
        if (regularPlayerFile != null) {
            // Vanilla writes a UUID-prefixed temporary before moving the existing .dat. Until
            // that rename, the canonical file is the only committed save and remains recoverable
            // even if the incoming temporary is empty or truncated by a process halt.
            return regularPlayerFile;
        }
        if (temporaryFiles.size() > 1) {
            throw new IOException("M3 playerdata recovery found multiple vanilla temporary files for the player");
        }
        if (!temporaryFiles.isEmpty()) {
            return temporaryFiles.get(0);
        }
        Path backupFile = directory.resolve(playerUuid + ".dat_old");
        Path regularBackupFile = requireRecoveryCandidateIfPresent(directory, backupFile);
        if (regularBackupFile != null) {
            return regularBackupFile;
        }
        throw new IOException("M3 playerdata WAL recovery found no UUID-matched vanilla save candidate");
    }

    private static List<Path> findVanillaPlayerDataTemporaryFiles(Path directory, UUID playerUuid)
            throws IOException {
        String prefix = playerUuid + "-";
        String pattern = java.util.regex.Pattern.quote(prefix) + "[A-Za-z0-9_-]{3,}\\.dat";
        List<Path> candidates = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> entries =
                java.nio.file.Files.newDirectoryStream(directory, playerUuid + "-*.dat")) {
            for (Path candidate : entries) {
                if (!candidate.getParent().equals(directory)
                        || !candidate.getFileName().toString().matches(pattern)) {
                    throw new IOException("M3 playerdata recovery found an unexpected vanilla temporary entry");
                }
                Path regularCandidate = requireRecoveryCandidateIfPresent(directory, candidate);
                if (regularCandidate != null) {
                    candidates.add(regularCandidate);
                }
            }
        }
        return List.copyOf(candidates);
    }

    private static void removeVanillaPlayerDataTemporaryFiles(Path directory, UUID playerUuid) throws IOException {
        boolean removedAny = false;
        for (Path temporary : findVanillaPlayerDataTemporaryFiles(directory, playerUuid)) {
            if (java.nio.file.Files.deleteIfExists(temporary)) {
                removedAny = true;
            }
        }
        if (removedAny) {
            forceDirectory(directory);
        }
    }

    static boolean hasSingleVanillaDiamondTemporaryFile(Path playerDataDirectory, UUID playerUuid)
            throws IOException {
        Path directory = requirePlayerDataDirectory(playerDataDirectory);
        List<Path> candidates = findVanillaPlayerDataTemporaryFiles(directory, playerUuid);
        if (candidates.size() != 1) {
            return false;
        }
        NbtCompound playerData = readBoundedCompressed(
                readBoundedFile(candidates.get(0)), MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        requirePlayerUuid(playerData, playerUuid);
        return inventoryMatches(playerData, true, null);
    }

    private static Path requireRecoveryCandidateIfPresent(Path directory, Path candidate) throws IOException {
        if (!candidate.getParent().equals(directory)) {
            throw new IOException("M3 playerdata recovery candidate escaped the exact playerdata directory");
        }
        if (!java.nio.file.Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        if (java.nio.file.Files.isSymbolicLink(candidate)
                || !java.nio.file.Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 playerdata recovery candidate is not an exact regular file");
        }
        return candidate;
    }

    private static Path requirePlayerDataFile(Path playerDataDirectory, UUID expectedPlayerUuid) throws IOException {
        if (expectedPlayerUuid == null) {
            throw new IllegalArgumentException("M3 playerdata readback requires a player UUID");
        }
        Path directory = requirePlayerDataDirectory(playerDataDirectory);
        Path file = directory.resolve(expectedPlayerUuid + ".dat");
        if (!file.getParent().equals(directory)
                || java.nio.file.Files.isSymbolicLink(file)
                || !java.nio.file.Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 playerdata readback is not the exact UUID-named regular file");
        }
        return file;
    }

    private static Path requirePlayerDataDirectory(Path playerDataDirectory) throws IOException {
        if (playerDataDirectory == null) {
            throw new IllegalArgumentException("M3 playerdata readback requires a directory");
        }
        Path directory = playerDataDirectory.toAbsolutePath().normalize();
        Path directoryName = directory.getFileName();
        if (directoryName == null
                || !"playerdata".equals(directoryName.toString())
                || !java.nio.file.Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || java.nio.file.Files.isSymbolicLink(directory)) {
            throw new IOException("M3 playerdata directory is not the exact real playerdata directory");
        }
        return directory;
    }

    private static void requirePlayerUuid(NbtCompound playerData, UUID expectedPlayerUuid) throws IOException {
        if (!playerData.containsUuid("UUID") || !expectedPlayerUuid.equals(playerData.getUuid("UUID"))) {
            throw new IOException("M3 playerdata UUID differs from the admitted player session");
        }
    }

    private static void requireInventoryState(NbtCompound playerData, boolean after, String reason) throws IOException {
        if (!inventoryMatches(playerData, after, null)) {
            throw new IOException(reason);
        }
    }

    private static boolean inventoryMatches(
            NbtCompound playerData,
            boolean after,
            M3WorldCommitPersistentState.PlayerInventoryTransition transition) {
        NbtElement rawInventory = playerData.get("Inventory");
        if (rawInventory == null) {
            return !after;
        }
        if (!(rawInventory instanceof NbtList inventory)
                || (!inventory.isEmpty() && inventory.getHeldType() != NbtElement.COMPOUND_TYPE)) {
            return false;
        }
        if (!after) {
            return inventory.isEmpty();
        }
        String itemId = transition == null ? EXPECTED_ITEM : transition.afterItemId();
        int slot = transition == null ? M3PlayerInventoryCallbackReceipt.SLOT : transition.slot();
        int count = transition == null ? 1 : transition.afterCount();
        return inventory.size() == 1
                && inventory.getCompound(0).getByte("Slot") == slot
                && itemId.equals(inventory.getCompound(0).getString("id"))
                && inventory.getCompound(0).getByte("Count") == count;
    }

    private static byte[] encodeCompressed(NbtCompound playerData) throws IOException {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                GZIPOutputStream gzip = new GZIPOutputStream(bytes);
                DataOutputStream output = new DataOutputStream(gzip)) {
            NbtIo.write(playerData, output);
            output.flush();
            gzip.finish();
            return bytes.toByteArray();
        }
    }

    private static void replaceAtomically(
            Path directory,
            Path source,
            Path file,
            M3WorldCommitPersistentState.PlayerInventoryTransition transition,
            boolean commitAfterState,
            byte[] replacement)
            throws IOException {
        UUID playerUuid = transition.playerUuid();
        Path temporary = directory.resolve("." + playerUuid + ".rsfabric-m3-" + UUID.randomUUID() + ".tmp");
        Set<java.nio.file.attribute.PosixFilePermission> permissions = null;
        try {
            try {
                permissions = java.nio.file.Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS);
            } catch (UnsupportedOperationException ignored) {
                // The M3 durability profile is Linux-only; other providers fail closed at directory force.
            }
            OpenOption[] options = {
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS
            };
            try (FileChannel channel = FileChannel.open(temporary, options)) {
                ByteBuffer buffer = ByteBuffer.wrap(replacement);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                if (permissions != null) {
                    java.nio.file.Files.setPosixFilePermissions(temporary, permissions);
                }
                channel.force(true);
            }
            byte[] temporaryBytes = readBoundedFile(temporary);
            NbtCompound temporaryNbt = readBoundedCompressed(
                    temporaryBytes, MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
            requirePlayerUuid(temporaryNbt, playerUuid);
            if (!inventoryMatches(temporaryNbt, commitAfterState, transition)) {
                throw new IOException("M3 playerdata temporary replacement failed its exact inventory readback");
            }
            try {
                java.nio.file.Files.move(
                        temporary,
                        file,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("M3 playerdata recovery requires same-directory atomic rename", unsupported);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temporary);
        }
    }

    private static void removeInterruptedTemporaryFiles(Path directory, UUID playerUuid) throws IOException {
        String prefix = "." + playerUuid + ".rsfabric-m3-";
        String pattern = prefix + "*.tmp";
        String exactNamePattern = java.util.regex.Pattern.quote(prefix)
                + "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.tmp";
        boolean removedAny = false;
        try (java.nio.file.DirectoryStream<Path> candidates = java.nio.file.Files.newDirectoryStream(directory, pattern)) {
            for (Path candidate : candidates) {
                String name = candidate.getFileName().toString();
                if (!candidate.getParent().equals(directory)
                        || !name.matches(exactNamePattern)
                        || java.nio.file.Files.isSymbolicLink(candidate)
                        || !java.nio.file.Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("M3 playerdata recovery found an unexpected temporary replacement entry");
                }
                if (java.nio.file.Files.deleteIfExists(candidate)) {
                    removedAny = true;
                }
            }
        }
        if (removedAny) {
            forceDirectory(directory);
        }
    }

    private static void forceDirectory(Path directory) throws IOException {
        injectForceFailure("playerdata-directory");
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void forceFileAndDirectory(Path file, Path directory) throws IOException {
        forceFileAndDirectory(file, directory, M3PlayerDataFileReadback::injectForceFailure);
    }

    private static void forceFileAndDirectory(
            Path file, Path directory, ForceFailureInjector failureInjector) throws IOException {
        if (failureInjector == null) {
            throw new IllegalArgumentException("M3 playerdata durability force requires a failure injector");
        }
        OpenOption[] options = {StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS};
        failureInjector.beforeForce("playerdata-file");
        try (FileChannel channel = FileChannel.open(file, options)) {
            channel.force(true);
        }
        failureInjector.beforeForce("playerdata-directory");
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static void injectForceFailure(String point) throws IOException {
        if (point.equals(System.getenv(FORCE_FAILURE_INJECTION_ENV))) {
            System.err.printf("RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=%s%n", point);
            throw new IOException("injected M3 durability force failure at " + point);
        }
    }

    private static byte[] readBoundedFile(Path file) throws IOException {
        OpenOption[] options = {StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS};
        try (FileChannel channel = FileChannel.open(file, options)) {
            long size = channel.size();
            if (size <= 0 || size > MAX_PLAYERDATA_BYTES) {
                throw new IOException("M3 playerdata readback file is empty or exceeds the bounded probe size");
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) size);
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new IOException("M3 playerdata readback ended before its reported size");
                }
            }
            if (channel.size() != size) {
                throw new IOException("M3 playerdata file size changed during readback");
            }
            return buffer.array();
        }
    }

    static NbtCompound readBoundedCompressed(byte[] encoded, long maxExpandedBytes, long maxTrackedBytes)
            throws IOException {
        if (encoded == null || maxExpandedBytes <= 0 || maxTrackedBytes <= 0) {
            throw new IllegalArgumentException("M3 playerdata NBT readback requires positive byte limits");
        }
        try (DataInputStream input = new DataInputStream(new BoundedInputStream(
                new GZIPInputStream(new ByteArrayInputStream(encoded)), maxExpandedBytes))) {
            NbtCompound playerData;
            try {
                playerData = NbtIo.read(input, new NbtTagSizeTracker(maxTrackedBytes));
            } catch (RuntimeException error) {
                throw new IOException("M3 playerdata NBT exceeds its tracked allocation limit", error);
            }
            if (input.read() != -1) {
                throw new IOException("M3 playerdata NBT contains trailing expanded data");
            }
            return playerData;
        }
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private long remaining;

        private BoundedInputStream(InputStream input, long maxBytes) {
            super(input);
            remaining = maxBytes;
        }

        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                if (super.read() == -1) {
                    return -1;
                }
                throw new IOException("M3 playerdata NBT exceeds its expanded byte limit");
            }
            int value = super.read();
            if (value != -1) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (remaining == 0) {
                read();
                return -1;
            }
            int allowed = (int) Math.min((long) length, remaining);
            int read = super.read(buffer, offset, allowed);
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }

        @Override
        public long skip(long count) throws IOException {
            if (count <= 0) {
                return 0;
            }
            if (remaining == 0) {
                read();
                return 0;
            }
            long skipped = super.skip(Math.min(count, remaining));
            remaining -= skipped;
            return skipped;
        }
    }

    private static String sha256(byte[] encoded) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encoded));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }
}
