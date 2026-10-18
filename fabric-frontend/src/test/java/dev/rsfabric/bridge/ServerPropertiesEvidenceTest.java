package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ServerPropertiesEvidenceTest {
    @TempDir Path tempDirectory;

    @Test
    void capturesTheExactBoundedFileBytesAndRawSha256() throws Exception {
        byte[] authorized = "level-name=authorized\nserver-port=25565\n".getBytes(StandardCharsets.UTF_8);
        Path file = tempDirectory.resolve("server.properties");
        Files.write(file, authorized);

        Object snapshot = invokePrivate("captureServerPropertiesFile", new Class<?>[] {Path.class}, file);
        byte[] capturedBytes = (byte[]) invokeRecordAccessor(snapshot, "bytes");
        String capturedDigest = (String) invokeRecordAccessor(snapshot, "sha256");

        assertArrayEquals(authorized, capturedBytes);
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(authorized)), capturedDigest);
    }

    @Test
    void refusesOversizedFilesAndSymlinkInputs() throws Exception {
        Path oversized = tempDirectory.resolve("oversized.properties");
        Files.write(oversized, new byte[1024 * 1024 + 1]);
        assertThrows(IOException.class,
                () -> invokePrivate("captureServerPropertiesFile", new Class<?>[] {Path.class}, oversized));

        Path target = tempDirectory.resolve("target.properties");
        Files.writeString(target, "level-name=outside\n", StandardCharsets.UTF_8);
        Path link = tempDirectory.resolve("linked.properties");
        Files.createSymbolicLink(link, target.getFileName());
        assertThrows(IOException.class,
                () -> invokePrivate("captureServerPropertiesFile", new Class<?>[] {Path.class}, link));
    }

    @Test
    void storedPropertiesParserMatchesJavaPropertiesEscapesAndDuplicateRules() throws Exception {
        byte[] bytes = "level\\u002dname=first\nlevel\\u002dname=雪\nserver-port=25565\n"
                .getBytes(StandardCharsets.UTF_8);

        Properties properties = (Properties) invokePrivate(
                "parseStoredServerProperties", new Class<?>[] {byte[].class}, bytes);

        assertEquals("雪", properties.getProperty("level-name"));
        assertEquals("25565", properties.getProperty("server-port"));
    }

    private static Object invokePrivate(String name, Class<?>[] parameterTypes, Object... arguments)
            throws IOException {
        try {
            Method method = ServerPropertiesEvidence.class.getDeclaredMethod(name, parameterTypes);
            method.setAccessible(true);
            return method.invoke(null, arguments);
        } catch (InvocationTargetException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof RuntimeException runtimeException) throw runtimeException;
            if (cause instanceof Error error) throw error;
            if (cause instanceof IOException ioException) throw ioException;
            throw new AssertionError(cause);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static Object invokeRecordAccessor(Object record, String accessor) {
        try {
            Method method = record.getClass().getDeclaredMethod(accessor);
            method.setAccessible(true);
            return method.invoke(record);
        } catch (InvocationTargetException wrapped) {
            throw new AssertionError(wrapped.getCause());
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

}
