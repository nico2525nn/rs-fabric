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
import java.nio.file.Files;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;
import java.util.zip.GZIPInputStream;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtTagSizeTracker;

/** Exact readback of one bounded Rust-authorized player inventory transition from vanilla playerdata. */
final class M3PlayerDataFileReadback {
    static final int MAX_PLAYERDATA_BYTES = 16 * 1024 * 1024;
    private static final long MAX_PLAYERDATA_NBT_BYTES = 64L * 1024 * 1024;
    private static final int MAX_INTERRUPTED_REPLACEMENT_TEMPORARIES = 64;
    private static final int MAX_VANILLA_PLAYERDATA_GLOB_ENTRIES = 64;
    private static final String EXPECTED_ITEM = "minecraft:diamond";
    private static final String FORCE_FAILURE_INJECTION_ENV =
            "RS_FABRIC_M3_TEST_INJECT_DURABILITY_FORCE_FAILURE";
    private static final String PLAYERDATA_FORCE_DELAY_ENV =
            "RS_FABRIC_M3_TEST_PLAYERDATA_FORCE_DELAY_MS";
    private static final long MAX_PLAYERDATA_FORCE_DELAY_MILLIS = 120_000;
    private static final AtomicBoolean PLAYERDATA_FORCE_DELAY_CONSUMED = new AtomicBoolean();

    @FunctionalInterface
    interface ForceFailureInjector {
        void beforeForce(String boundary) throws IOException;
    }

    record Result(long byteLength, String sha256, int inventoryEntries) {
        Result {
            if (byteLength <= 0 || byteLength > MAX_PLAYERDATA_BYTES
                    || sha256 == null || !sha256.matches("[0-9a-f]{64}")
                    || inventoryEntries < 0
                    || inventoryEntries > 1) {
                throw new IllegalArgumentException("M3 playerdata readback result is invalid");
            }
        }
    }

    private record RecoveryCandidate(Path path, NbtCompound playerData) {}

    private static final class EmptyPlayerDataFileException extends IOException {
        private EmptyPlayerDataFileException() {
            super("M3 playerdata readback file is empty");
        }
    }

    private static final class PlayerDataLimitException extends IOException {
        private PlayerDataLimitException(String message) {
            super(message);
        }

        private PlayerDataLimitException(String message, Throwable cause) {
            super(message, cause);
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

    static Result forceAndVerifyTransition(
            Path playerDataDirectory,
            M3WorldCommitPersistentState.PlayerInventoryTransition transition) throws IOException {
        return forceAndVerifyTransition(
                playerDataDirectory, transition, M3PlayerDataFileReadback::injectActionForceBehavior);
    }

    static Result forceAndVerifyTransition(
            Path playerDataDirectory,
            M3WorldCommitPersistentState.PlayerInventoryTransition transition,
            ForceFailureInjector failureInjector) throws IOException {
        if (transition == null) {
            throw new IllegalArgumentException("M3 playerdata readback requires its exact WAL transition");
        }
        Path file = requirePlayerDataFile(playerDataDirectory, transition.playerUuid());
        forceFileAndDirectory(file, file.getParent(), failureInjector);
        byte[] encoded = readBoundedFile(file);
        NbtCompound playerData = readBoundedCompressed(encoded, MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        requirePlayerUuid(playerData, transition.playerUuid());
        if (!inventoryMatches(playerData, true, transition)) {
            throw new IOException("M3 playerdata file does not match the exact forced WAL inventory transition");
        }
        return new Result(
                encoded.length,
                sha256(encoded),
                playerData.getList("Inventory", NbtElement.COMPOUND_TYPE).size());
    }

    /** Forces the vanilla-written playerdata file and its directory before issuing a Rust receipt. */
    static Result forceAndVerifySingleDiamondCallback(Path playerDataDirectory, UUID expectedPlayerUuid)
            throws IOException {
        return forceAndVerifySingleDiamondCallback(
                playerDataDirectory, expectedPlayerUuid, M3PlayerDataFileReadback::injectActionForceBehavior);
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
        Path canonicalFile = requireRecoveryCandidateIfPresent(directory, file);
        Path source = canonicalFile;
        if (source == null) {
            source = requireRecoveryCandidateIfPresent(
                    directory, directory.resolve(transition.playerUuid() + ".dat_old"));
            if (source == null) {
                // No player file at all: the player had never been saved. That prior state is the absent
                // inventory, which is exactly the before state when the recorded before count is zero.
                // The after state cannot be durable without a file, so the only resolution is discard,
                // and the absent file stays absent. Anything else is refused.
                if (commitAfterState
                        || hasAnyEntryForPlayer(directory, transition.playerUuid())
                        || !inventoryMatches(new NbtCompound(), false, transition)) {
                    throw new IOException("M3 playerdata WAL recovery found no canonical or vanilla backup file");
                }
                System.out.printf(
                        "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE uuid=%s source=absent-prior file=%s%n",
                        transition.playerUuid(),
                        file);
                return;
            }
        }
        NbtCompound playerData = readRecoveryCandidate(directory, source, transition.playerUuid()).playerData();
        boolean isBefore = inventoryMatches(playerData, false, transition);
        boolean isAfter = inventoryMatches(playerData, true, transition);
        if (!isBefore && !isAfter) {
            throw new IOException("M3 playerdata WAL recovery found inventory outside both exact transition states");
        }
        if ((commitAfterState && isAfter) || (!commitAfterState && isBefore)) {
            if (source.equals(file)) {
                forceFileAndDirectory(file, directory);
                logRecoverySource(transition.playerUuid(), source, file);
                return;
            }
        }

        NbtList inventory = new NbtList();
        String desiredItemId = commitAfterState ? transition.afterItemId() : transition.beforeItemId();
        int desiredCount = commitAfterState ? transition.afterCount() : transition.beforeCount();
        if (desiredCount > 0) {
            NbtCompound item = new NbtCompound();
            item.putString("id", desiredItemId);
            item.putByte("Count", (byte) desiredCount);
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
        logRecoverySource(transition.playerUuid(), source, file);
    }

    private static List<Path> findVanillaPlayerDataTemporaryFiles(Path directory, UUID playerUuid)
            throws IOException {
        // This scan only identifies the live save's input for the opt-in crash probe. Recovery
        // never promotes or deletes a file based on its UUID prefix or numeric suffix alone.
        // Count every matching entry before filtering names so arbitrary sidecars cannot make
        // the diagnostic scan unbounded.
        String prefix = playerUuid + "-";
        String pattern = java.util.regex.Pattern.quote(prefix) + "[0-9]{1,20}\\.dat";
        List<Path> candidates = new ArrayList<>();
        int scannedEntries = 0;
        try (java.nio.file.DirectoryStream<Path> entries =
                java.nio.file.Files.newDirectoryStream(directory, playerUuid + "-*.dat")) {
            for (Path candidate : entries) {
                if (++scannedEntries > MAX_VANILLA_PLAYERDATA_GLOB_ENTRIES) {
                    throw new IOException("M3 playerdata probe found too many UUID-prefixed directory entries");
                }
                if (!candidate.getParent().equals(directory)) {
                    throw new IOException("M3 playerdata recovery candidate escaped the exact playerdata directory");
                }
                if (!candidate.getFileName().toString().matches(pattern)) {
                    // Unverified UUID-prefixed sidecars are preserved and never treated as saves.
                    continue;
                }
                Path regularCandidate = requireRecoveryCandidateIfPresent(directory, candidate);
                if (regularCandidate != null) {
                    candidates.add(regularCandidate);
                }
            }
        }
        return List.copyOf(candidates);
    }

    /** Any surviving entry for the player (an unverified temporary included) keeps recovery fail-closed. */
    private static boolean hasAnyEntryForPlayer(Path directory, UUID playerUuid) throws IOException {
        try (var entries = Files.list(directory)) {
            return entries.anyMatch(entry -> entry.getFileName().toString().contains(playerUuid.toString()));
        }
    }

    private static void logRecoverySource(UUID playerUuid, Path source, Path canonicalFile) {
        String sourceKind = source.equals(canonicalFile) ? "canonical" : "vanilla-backup";
        System.out.printf(
                "RS_FABRIC_M3_PLAYERDATA_RECOVERY_SOURCE uuid=%s source=%s file=%s%n",
                playerUuid,
                sourceKind,
                source.getFileName());
    }

    private static RecoveryCandidate readRecoveryCandidate(Path directory, Path candidate, UUID playerUuid)
            throws IOException {
        Path regularCandidate = requireRecoveryCandidateIfPresent(directory, candidate);
        if (regularCandidate == null) {
            throw new IOException("M3 playerdata recovery candidate disappeared before it could be read");
        }
        NbtCompound playerData = readBoundedCompressed(
                readBoundedFile(regularCandidate), MAX_PLAYERDATA_NBT_BYTES, MAX_PLAYERDATA_NBT_BYTES);
        requirePlayerUuid(playerData, playerUuid);
        return new RecoveryCandidate(regularCandidate, playerData);
    }

    static Path findSingleVanillaDiamondTemporaryFile(Path playerDataDirectory, UUID playerUuid) throws IOException {
        Path directory = requirePlayerDataDirectory(playerDataDirectory);
        List<Path> candidates = findVanillaPlayerDataTemporaryFiles(directory, playerUuid);
        if (candidates.size() != 1) {
            return null;
        }
        RecoveryCandidate candidate = readRecoveryCandidate(directory, candidates.get(0), playerUuid);
        return inventoryMatches(candidate.playerData(), true, null) ? candidate.path() : null;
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
            if (transition == null) {
                return !after;
            }
            return after ? transition.afterCount() == 0 : transition.beforeCount() == 0;
        }
        if (!(rawInventory instanceof NbtList inventory)
                || (!inventory.isEmpty() && inventory.getHeldType() != NbtElement.COMPOUND_TYPE)) {
            return false;
        }
        if (!after) {
            if (transition == null) {
                return inventory.isEmpty();
            }
            String itemId = transition.beforeItemId();
            int slot = transition.slot();
            int count = transition.beforeCount();
            if (count == 0) {
                return inventory.isEmpty();
            }
            return inventory.size() == 1
                    && inventory.getCompound(0).getByte("Slot") == slot
                    && itemId.equals(inventory.getCompound(0).getString("id"))
                    && inventory.getCompound(0).getByte("Count") == count;
        }
        String itemId = transition == null ? EXPECTED_ITEM : transition.afterItemId();
        int slot = transition == null ? M3PlayerInventoryCallbackReceipt.SLOT : transition.slot();
        int count = transition == null ? 1 : transition.afterCount();
        if (count == 0) {
            return inventory.isEmpty();
        }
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
        List<Path> interruptedFiles = new ArrayList<>();
        try (java.nio.file.DirectoryStream<Path> candidates = java.nio.file.Files.newDirectoryStream(directory, pattern)) {
            for (Path candidate : candidates) {
                String name = candidate.getFileName().toString();
                if (!candidate.getParent().equals(directory)
                        || !name.matches(exactNamePattern)
                        || java.nio.file.Files.isSymbolicLink(candidate)
                        || !java.nio.file.Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("M3 playerdata recovery found an unexpected temporary replacement entry");
                }
                interruptedFiles.add(candidate);
                if (interruptedFiles.size() > MAX_INTERRUPTED_REPLACEMENT_TEMPORARIES) {
                    throw new IOException("M3 playerdata recovery found too many interrupted replacement files");
                }
            }
        }
        for (Path interrupted : interruptedFiles) {
            java.nio.file.Files.deleteIfExists(interrupted);
        }
        if (!interruptedFiles.isEmpty()) {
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

    static long parsePlayerDataForceDelayMillis(String value) {
        if (value == null) {
            return 0;
        }
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0
                    || parsed > MAX_PLAYERDATA_FORCE_DELAY_MILLIS
                    || !Long.toString(parsed).equals(value)) {
                throw new NumberFormatException("delay is outside its canonical positive bound");
            }
            return parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("M3 playerdata force delay is invalid", error);
        }
    }

    private static void injectActionForceBehavior(String point) throws IOException {
        long delayMillis = parsePlayerDataForceDelayMillis(System.getenv(PLAYERDATA_FORCE_DELAY_ENV));
        if (point.equals("playerdata-file")
                && delayMillis > 0
                && PLAYERDATA_FORCE_DELAY_CONSUMED.compareAndSet(false, true)) {
            long started = System.nanoTime();
            System.err.printf(
                    "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_STARTED boundary=%s delay_ms=%d thread=%s%n",
                    point,
                    delayMillis,
                    Thread.currentThread().getName());
            try {
                Thread.sleep(delayMillis);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("M3 playerdata force delay was interrupted", error);
            }
            System.err.printf(
                    "RS_FABRIC_M3_PLAYERDATA_FORCE_DELAY_COMPLETED boundary=%s elapsed_ms=%d thread=%s%n",
                    point,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    Thread.currentThread().getName());
        }
        injectForceFailure(point);
    }

    private static byte[] readBoundedFile(Path file) throws IOException {
        OpenOption[] options = {StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS};
        try (FileChannel channel = FileChannel.open(file, options)) {
            long size = channel.size();
            if (size <= 0) {
                throw new EmptyPlayerDataFileException();
            }
            if (size > MAX_PLAYERDATA_BYTES) {
                throw new PlayerDataLimitException("M3 playerdata readback exceeds the bounded probe size");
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
                throw new PlayerDataLimitException("M3 playerdata NBT exceeds its tracked allocation limit", error);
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
                throw new PlayerDataLimitException("M3 playerdata NBT exceeds its expanded byte limit");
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
