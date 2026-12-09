package dev.rsfabric.frontend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Map;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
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

    @Test
    void anOffThreadWriteBeforeRegistrationIsAllowedWhenNoParticipantFileExists() {
        M3OffThreadTestServer server = allocate(false);
        assertEquals(
                M3WorldChunkCellWriteDecision.Verdict.ALLOW,
                decideOffThreadWrite(server));
    }

    @Test
    void anOffThreadWriteBeforeRegistrationIsRefusedWhenAParticipantFileExists() throws Exception {
        M3OffThreadTestServer server = allocate(false);
        writeParticipantFile();
        assertEquals(
                M3WorldChunkCellWriteDecision.Verdict.REFUSE_UNVERIFIABLE,
                decideOffThreadWrite(server));
    }

    @Test
    void aRegisteredStateAnswersOffThreadWritesInsteadOfTheFileRule() throws Exception {
        M3OffThreadTestServer server = allocate(false);
        writeParticipantFile();
        Map<MinecraftServer, M3WorldCommitPersistentState> active = activeStates();
        Constructor<M3WorldCommitPersistentState> constructor =
                M3WorldCommitPersistentState.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        active.put(server, constructor.newInstance());
        try {
            // Registered before worldgen: the empty checkpoint tracks no cell, so the write is judged, not refused.
            assertEquals(
                    M3WorldChunkCellWriteDecision.Verdict.ALLOW,
                    decideOffThreadWrite(server));
        } finally {
            active.remove(server);
        }
    }

    private M3OffThreadTestServer allocate(boolean stopped) {
        try {
            return M3OffThreadTestServer.allocate(directory, stopped);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private void writeParticipantFile() throws Exception {
        Path data = directory.resolve("data");
        Files.createDirectories(data);
        Files.write(data.resolve(M3WorldCommitPersistentState.DATA_ID + ".dat"), new byte[] {1});
    }

    private static M3WorldChunkCellWriteDecision.Verdict decideOffThreadWrite(MinecraftServer server) {
        BlockPos position = new BlockPos(1, 70, 1);
        return M3WorldChunkCellWriteDecision.decide(
                false,
                true,
                true,
                true,
                () -> M3WorldCommitPersistentState.isWorldAuthorityCellTrackedFromAnyThread(
                        server, M3WorldDimension.OVERWORLD, position));
    }

    @SuppressWarnings("unchecked")
    private static Map<MinecraftServer, M3WorldCommitPersistentState> activeStates() throws Exception {
        Field field = M3WorldCommitPersistentState.class.getDeclaredField("ACTIVE_STATES");
        field.setAccessible(true);
        return (Map<MinecraftServer, M3WorldCommitPersistentState>) field.get(null);
    }
}
