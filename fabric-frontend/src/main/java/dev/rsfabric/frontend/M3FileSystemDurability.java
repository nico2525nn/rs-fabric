package dev.rsfabric.frontend;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Forces an M3 persistence artifact and its parent directory before issuing a durable receipt. */
final class M3FileSystemDurability {
    enum Artifact {
        PARTICIPANT,
        REGION,
        LEVEL_DATA
    }

    enum Boundary {
        FILE,
        DIRECTORY
    }

    @FunctionalInterface
    interface BeforeForce {
        void run(Artifact artifact, Boundary boundary, Path target) throws IOException;
    }

    private M3FileSystemDurability() {}

    static void forceFileAndParent(Path file, Artifact artifact) throws IOException {
        forceFileAndParent(file, artifact, (ignoredArtifact, ignoredBoundary, ignoredTarget) -> {});
    }

    static void forceFileAndParent(Path file, Artifact artifact, BeforeForce beforeForce) throws IOException {
        if (file == null || artifact == null || beforeForce == null) {
            throw new IllegalArgumentException("M3 durability force requires a file, artifact, and observer");
        }
        Path target = file.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null
                || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 durability target is not a regular file in a real parent directory: " + target);
        }

        forceBoundary(
                target,
                artifact,
                Boundary.FILE,
                beforeForce,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        forceBoundary(
                parent,
                artifact,
                Boundary.DIRECTORY,
                beforeForce,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS);
    }

    /** Forces the containing directory when the exact region artifact is absent during recovery. */
    static void forceParentDirectory(Path file, Artifact artifact) throws IOException {
        forceParentDirectory(file, artifact, (ignoredArtifact, ignoredBoundary, ignoredTarget) -> {});
    }

    static void forceParentDirectory(Path file, Artifact artifact, BeforeForce beforeForce) throws IOException {
        if (file == null || artifact == null || beforeForce == null) {
            throw new IllegalArgumentException("M3 directory durability force requires a file path, artifact, and observer");
        }
        Path parent = file.toAbsolutePath().normalize().getParent();
        if (parent == null || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("M3 artifact parent is not a real directory: " + parent);
        }
        forceBoundary(
                parent,
                artifact,
                Boundary.DIRECTORY,
                beforeForce,
                StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS);
    }

    private static void forceBoundary(
            Path target,
            Artifact artifact,
            Boundary boundary,
            BeforeForce beforeForce,
            OpenOption... options)
            throws IOException {
        try {
            beforeForce.run(artifact, boundary, target);
            try (FileChannel channel = FileChannel.open(target, options)) {
                channel.force(true);
            }
        } catch (IOException error) {
            System.err.printf(
                    "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=%s boundary=%s error=%s%n",
                    artifact.name().toLowerCase(java.util.Locale.ROOT),
                    boundary.name().toLowerCase(java.util.Locale.ROOT),
                    error.getClass().getName());
            throw error;
        } catch (UnsupportedOperationException error) {
            System.err.printf(
                    "RS_FABRIC_M3_DURABILITY_FORCE_FAILED artifact=%s boundary=%s error=%s%n",
                    artifact.name().toLowerCase(java.util.Locale.ROOT),
                    boundary.name().toLowerCase(java.util.Locale.ROOT),
                    error.getClass().getName());
            throw new IOException("filesystem does not support the required M3 force boundary", error);
        }
    }
}
