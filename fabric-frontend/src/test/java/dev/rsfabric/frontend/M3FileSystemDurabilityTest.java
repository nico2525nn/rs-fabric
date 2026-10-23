package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3FileSystemDurabilityTest {
    @Test
    void forcesTheExactRegularFileBeforeItsParentDirectory(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("participant.dat");
        Files.writeString(file, "bounded persistence payload");
        List<String> boundaries = new ArrayList<>();

        M3FileSystemDurability.forceFileAndParent(
                file,
                M3FileSystemDurability.Artifact.PARTICIPANT,
                (artifact, boundary, target) -> boundaries.add(artifact + ":" + boundary + ":" + target));

        assertEquals(
                List.of(
                        "PARTICIPANT:FILE:" + file.toAbsolutePath().normalize(),
                        "PARTICIPANT:DIRECTORY:" + directory.toAbsolutePath().normalize()),
                boundaries);
        assertEquals("bounded persistence payload", Files.readString(file));
    }

    @Test
    void aMissingRegionForcesOnlyItsParentDirectory(@TempDir Path directory) throws Exception {
        Path missingRegion = directory.resolve("r.-1.2.mca");
        List<String> boundaries = new ArrayList<>();

        M3FileSystemDurability.forceParentDirectory(
                missingRegion,
                M3FileSystemDurability.Artifact.REGION,
                (artifact, boundary, target) -> boundaries.add(artifact + ":" + boundary + ":" + target));

        assertEquals(
                List.of("REGION:DIRECTORY:" + directory.toAbsolutePath().normalize()),
                boundaries);
        assertFalse(Files.exists(missingRegion));
        assertThrows(IOException.class, () -> M3FileSystemDurability.forceFileAndParent(
                missingRegion, M3FileSystemDurability.Artifact.REGION));
    }

    @Test
    void aFailedAbsentRegionDirectoryForceDoesNotReportRecoveryAsComplete(@TempDir Path directory) {
        Path missingRegion = directory.resolve("r.-1.2.mca");
        List<M3FileSystemDurability.Boundary> boundaries = new ArrayList<>();

        assertThrows(IOException.class, () -> M3FileSystemDurability.forceParentDirectory(
                missingRegion,
                M3FileSystemDurability.Artifact.REGION,
                (artifact, boundary, target) -> {
                    boundaries.add(boundary);
                    throw new IOException("injected absent-region directory force failure");
                }));

        assertEquals(List.of(M3FileSystemDurability.Boundary.DIRECTORY), boundaries);
        assertFalse(Files.exists(missingRegion));
    }

    @Test
    void aFailedFileForcePreventsDirectoryForce(@TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve("region.mca"), "region");
        List<M3FileSystemDurability.Boundary> boundaries = new ArrayList<>();

        assertThrows(IOException.class, () -> M3FileSystemDurability.forceFileAndParent(
                file,
                M3FileSystemDurability.Artifact.REGION,
                (artifact, boundary, target) -> {
                    boundaries.add(boundary);
                    if (boundary == M3FileSystemDurability.Boundary.FILE) {
                        throw new IOException("injected file force failure");
                    }
                }));

        assertEquals(List.of(M3FileSystemDurability.Boundary.FILE), boundaries);
    }

    @Test
    void aFailedDirectoryForceDoesNotReportTheWholeOperationAsComplete(@TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve("participant.dat"), "journal");
        List<M3FileSystemDurability.Boundary> boundaries = new ArrayList<>();

        assertThrows(IOException.class, () -> M3FileSystemDurability.forceFileAndParent(
                file,
                M3FileSystemDurability.Artifact.PARTICIPANT,
                (artifact, boundary, target) -> {
                    boundaries.add(boundary);
                    if (boundary == M3FileSystemDurability.Boundary.DIRECTORY) {
                        throw new IOException("injected directory force failure");
                    }
                }));

        assertEquals(
                List.of(M3FileSystemDurability.Boundary.FILE, M3FileSystemDurability.Boundary.DIRECTORY),
                boundaries);
    }

    @Test
    void refusesSymbolicLinkFilesAndParentDirectories(@TempDir Path directory) throws Exception {
        Path realDirectory = Files.createDirectory(directory.resolve("real-directory"));
        Path target = Files.writeString(realDirectory.resolve("target.dat"), "journal");
        Path fileLink = directory.resolve("file-link.dat");
        Path linkedDirectory = directory.resolve("directory-link");
        try {
            Files.createSymbolicLink(fileLink, realDirectory.resolve(target.getFileName()));
            Files.createSymbolicLink(linkedDirectory, realDirectory.getFileName());
        } catch (UnsupportedOperationException | SecurityException error) {
            Assumptions.assumeTrue(false, "symbolic links unavailable: " + error.getClass().getName());
        } catch (IOException error) {
            Assumptions.assumeTrue(false, "symbolic links unavailable: " + error.getClass().getName());
        }

        assertThrows(IOException.class, () -> M3FileSystemDurability.forceFileAndParent(
                fileLink, M3FileSystemDurability.Artifact.PARTICIPANT));
        assertThrows(IOException.class, () -> M3FileSystemDurability.forceFileAndParent(
                linkedDirectory.resolve(target.getFileName()), M3FileSystemDurability.Artifact.REGION));
        assertFalse(Files.isRegularFile(fileLink, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }
}
