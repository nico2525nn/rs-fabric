package dev.rsfabric.frontend;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Publishes, forces, and decodes the exact M3 participant artifact away from the server thread. */
public final class M3ParticipantDurabilityIo {
    static final long SERVER_THREAD_HANDOFF_DEADLINE_MILLIS = 30_000;
    private static final long MAX_PARTICIPANT_IO_DELAY_MILLIS = 120_000;
    private static final int MAX_PARTICIPANT_FILE_BYTES = 64 * 1024;
    private static final String FORCE_DELAY_ENV = "RS_FABRIC_M3_TEST_PARTICIPANT_DURABILITY_DELAY_MS";
    private static final String FORCE_FAILURE_ENV = "RS_FABRIC_M3_TEST_INJECT_PARTICIPANT_DURABILITY_FORCE_FAILURE";
    private static final AtomicBoolean FORCE_DELAY_CONSUMED = new AtomicBoolean();
    private static final AtomicBoolean FORCE_FAILURE_CONSUMED = new AtomicBoolean();
    private static final Pattern CANONICAL_POSITIVE_DECIMAL = Pattern.compile("[1-9][0-9]{0,8}");
    private static final ThreadPoolExecutor EXECUTOR = new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(),
            runnable -> {
                Thread thread = new Thread(runnable, "rsfabric-m3-participant-durability");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy());

    @FunctionalInterface
    interface IoOperation<T> {
        T run() throws Exception;
    }

    private M3ParticipantDurabilityIo() {}

    public static CompletableFuture<M3WorldCommitPersistentState.ParticipantReadback> publishCandidateAndReadBack(
            Path participantFile,
            byte[] candidateNbt,
            M3WorldCommitPersistentState.ParticipantReadback expectedReadback) {
        if (participantFile == null || candidateNbt == null || expectedReadback == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException(
                    "M3 participant durability I/O requires an exact path, candidate, and expected readback"));
        }
        String injectedFailure = System.getenv(FORCE_FAILURE_ENV);
        if (injectedFailure != null && !FORCE_FAILURE_CONSUMED.compareAndSet(false, true)) {
            return CompletableFuture.failedFuture(
                    new IOException("M3 participant force failure injection was already consumed"));
        }
        Path target = participantFile.toAbsolutePath().normalize();
        byte[] immutableCandidate = candidateNbt.clone();
        CompletableFuture<M3WorldCommitPersistentState.ParticipantReadback> operation = submit(
                () -> publishCandidateAndReadBackNow(target, immutableCandidate, expectedReadback, injectedFailure));
        return operation.orTimeout(SERVER_THREAD_HANDOFF_DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
    }

    static <T> CompletableFuture<T> submit(IoOperation<T> operation) {
        if (operation == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("M3 participant I/O operation is required"));
        }
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return operation.run();
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            }, EXECUTOR);
        } catch (RejectedExecutionException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    static void forceCanonicalAndVerify(
            Path participantFile, M3WorldCommitPersistentState.ParticipantReadback expected) throws IOException {
        M3FileSystemDurability.forceFileAndParent(participantFile, M3FileSystemDurability.Artifact.PARTICIPANT);
        requireExactCandidateReadback(participantFile, expected, "canonical");
    }

    static M3WorldCommitPersistentState.ParticipantReadback publishCandidateAndReadBackNow(
            Path participantFile,
            byte[] candidateNbt,
            M3WorldCommitPersistentState.ParticipantReadback expectedReadback,
            String injectedFailure) throws IOException {
        Path target = participantFile == null ? null : participantFile.toAbsolutePath().normalize();
        if (target == null
                || candidateNbt == null
                || candidateNbt.length == 0
                || candidateNbt.length > MAX_PARTICIPANT_FILE_BYTES
                || expectedReadback == null
                || target.getParent() == null
                || !Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(target)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 participant durability target is not an exact regular participant file");
        }
        applyTestDelay(target);
        Path staging = target.resolveSibling(target.getFileName() + ".pending-" + UUID.randomUUID() + ".tmp");
        boolean stagingOwned = false;
        Throwable operationFailure = null;
        try {
            try (FileChannel channel = FileChannel.open(
                    staging,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                stagingOwned = true;
                ByteBuffer contents = ByteBuffer.wrap(candidateNbt);
                while (contents.hasRemaining()) {
                    channel.write(contents);
                }
            }
            forceParticipantArtifact(staging, injectedFailure);
            requireExactCandidateReadback(staging, expectedReadback, "staged");
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                stagingOwned = false;
            } catch (java.nio.file.AtomicMoveNotSupportedException error) {
                throw new IOException("filesystem does not support atomic M3 participant publication", error);
            }
            // The staged file and its name were already forced. Force the canonical replacement
            // separately so a positive receipt cannot precede its durable directory entry.
            try {
                forcePublishedParticipantDirectory(target, injectedFailure);
            } catch (IOException error) {
                System.err.printf(
                        "RS_FABRIC_M3_PARTICIPANT_DURABILITY_PUBLISH_FAILED "
                                + "stage=canonical-directory-force candidate_published=true "
                                + "canonical_directory_force=false canonical_path_readback_pending=true%n");
                throw error;
            }
            return requireExactCandidateReadback(target, expectedReadback, "canonical");
        } catch (IOException | RuntimeException error) {
            operationFailure = error;
            throw error;
        } finally {
            if (stagingOwned) {
                try {
                    Files.deleteIfExists(staging);
                } catch (IOException cleanupError) {
                    if (operationFailure != null) {
                        operationFailure.addSuppressed(cleanupError);
                    } else {
                        throw cleanupError;
                    }
                }
            }
        }
    }

    private static M3WorldCommitPersistentState.ParticipantReadback requireExactCandidateReadback(
            Path target,
            M3WorldCommitPersistentState.ParticipantReadback expected,
            String stage) throws IOException {
        M3WorldCommitPersistentState.ParticipantReadback actual;
        try {
            actual = M3WorldCommitPersistentState.readParticipantForReceipt(target);
        } catch (RuntimeException error) {
            throw new IOException("M3 " + stage + " participant candidate could not be decoded", error);
        }
        if (!expected.matchesPersistedState(actual)) {
            throw new IOException("M3 " + stage + " participant candidate differs from its exact persisted state");
        }
        return actual;
    }

    private static void forceParticipantArtifact(Path target, String injectedFailure) throws IOException {
        if (injectedFailure != null
                && !"participant-file".equals(injectedFailure)
                && !"participant-directory".equals(injectedFailure)
                && !"participant-published-directory".equals(injectedFailure)) {
            throw new IOException("M3 participant force failure injection is unsupported");
        }
        M3FileSystemDurability.forceFileAndParent(
                target,
                M3FileSystemDurability.Artifact.PARTICIPANT,
                (artifact, boundary, path) -> {
                    String point = "participant-" + boundary.name().toLowerCase(java.util.Locale.ROOT);
                    if (point.equals(injectedFailure)) {
                        System.err.printf(
                                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED artifact=participant boundary=%s%n",
                                boundary.name().toLowerCase(java.util.Locale.ROOT));
                        throw new IOException("injected M3 durability force failure at " + point);
                    }
                });
    }

    private static void forcePublishedParticipantDirectory(Path target, String injectedFailure) throws IOException {
        M3FileSystemDurability.forceParentDirectory(
                target,
                M3FileSystemDurability.Artifact.PARTICIPANT,
                (artifact, boundary, path) -> {
                    if ("participant-published-directory".equals(injectedFailure)) {
                        System.err.printf(
                                "RS_FABRIC_M3_DURABILITY_FORCE_FAILURE_INJECTED "
                                        + "artifact=participant boundary=published-directory "
                                        + "stage=canonical-directory-after-atomic-replace candidate_published=true%n");
                        throw new IOException(
                                "injected M3 durability force failure at participant-published-directory");
                    }
                });
    }

    private static void applyTestDelay(Path participantFile) throws IOException {
        String configured = System.getenv(FORCE_DELAY_ENV);
        if (configured == null) {
            return;
        }
        if (!CANONICAL_POSITIVE_DECIMAL.matcher(configured).matches()) {
            throw new IOException("M3 participant durability delay is not canonical positive decimal");
        }
        long delayMillis;
        try {
            delayMillis = Long.parseLong(configured);
        } catch (NumberFormatException error) {
            throw new IOException("M3 participant durability delay is invalid", error);
        }
        if (delayMillis > MAX_PARTICIPANT_IO_DELAY_MILLIS) {
            throw new IOException("M3 participant durability delay exceeds its bound");
        }
        if (!FORCE_DELAY_CONSUMED.compareAndSet(false, true)) {
            throw new IOException("M3 participant durability delay was already consumed");
        }
        long started = System.nanoTime();
        System.out.printf(
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_STARTED source=test-delay delay_ms=%d "
                        + "participant_file=%s thread=%s monotonic_ns=%d%n",
                delayMillis,
                participantFile.getFileName(),
                Thread.currentThread().getName(),
                started);
        try {
            TimeUnit.MILLISECONDS.sleep(delayMillis);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("M3 participant durability delay was interrupted", error);
        }
        long completed = System.nanoTime();
        System.out.printf(
                "RS_FABRIC_M3_PARTICIPANT_DURABILITY_DELAY_COMPLETED source=test-delay delay_ms=%d "
                        + "participant_file=%s thread=%s monotonic_ns=%d elapsed_ns=%d%n",
                delayMillis,
                participantFile.getFileName(),
                Thread.currentThread().getName(),
                completed,
                completed - started);
    }
}
