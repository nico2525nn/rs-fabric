package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class M3UnregisteredWorldCellLookupTest {
    @TempDir
    Path directory;

    @Test
    void aMissingParticipantFileProvesNoCellIsTracked() {
        assertFalse(M3WorldCommitPersistentState.participantFileMayExist(directory.resolve("data/participant.dat")));
    }

    @Test
    void aPresentParticipantFileKeepsTheLookupFailClosed() throws Exception {
        Path participant = directory.resolve("participant.dat");
        Files.write(participant, new byte[] {1});
        assertTrue(M3WorldCommitPersistentState.participantFileMayExist(participant));
    }

    @Test
    void anUnreadableParentDirectoryCountsAsPresent() throws Exception {
        Path data = directory.resolve("data");
        Path participant = data.resolve("participant.dat");
        Files.createDirectories(data);
        Files.write(participant, new byte[] {1});
        Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("---------"));
        try {
            // A process that bypasses file permissions (root) cannot exercise this case.
            Assumptions.assumeFalse(Files.isReadable(participant));
            assertTrue(M3WorldCommitPersistentState.participantFileMayExist(participant));
        } finally {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @Test
    void aDanglingSymbolicLinkCountsAsPresent() throws Exception {
        Path link = directory.resolve("participant.dat");
        try {
            Files.createSymbolicLink(link, directory.resolve("missing-target"));
        } catch (UnsupportedOperationException | java.io.IOException error) {
            return;
        }
        assertTrue(M3WorldCommitPersistentState.participantFileMayExist(link));
    }
}
