package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.HexFormat;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeSystemClassPathSnapshotTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void admitsOnlyExactSystemLoaderBytesFromFrozenClasspathOrigins() throws Exception {
        String internalName = ClassPathFixture.class.getName().replace('.', '/');
        byte[] originalBytes = classBytes(internalName);
        Path classesDirectory = temporaryDirectory.resolve("classes");
        Path classFile = classesDirectory.resolve(internalName + ".class");
        Files.createDirectories(classFile.getParent());
        Files.write(classFile, originalBytes);

        Path systemAgent = temporaryDirectory.resolve("observer-agent.jar");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(systemAgent))) {
            jar.putNextEntry(new JarEntry(internalName + ".class"));
            jar.write(originalBytes);
            jar.closeEntry();
        }

        String classPath = classesDirectory.toString();
        RuntimeSystemClassPathSnapshot snapshot = RuntimeSystemClassPathSnapshot.capture(
                classPath,
                sha256Hex(classPath),
                systemAgent.toString(),
                protectionDomain(systemAgent));
        assertTrue(snapshot.artifactCount() == 2, "the classpath and its attested system agent must be snapshotted");
        assertTrue(snapshot.classEntryCount() == 2, "both exact class entries must be inventoried");

        assertTrue(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(),
                internalName,
                originalBytes,
                protectionDomain(classesDirectory)));
        assertTrue(snapshot.containsClass(
                ClassLoader.getSystemClassLoader(), internalName, protectionDomain(classesDirectory)));
        assertTrue(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(),
                internalName,
                originalBytes,
                protectionDomain(systemAgent)));
        assertFalse(snapshot.authorizes(
                new ClassLoader() {}, internalName, originalBytes, protectionDomain(classesDirectory)));
        assertFalse(snapshot.containsClass(
                new ClassLoader() {}, internalName, protectionDomain(classesDirectory)));
        assertFalse(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(),
                internalName + "Unknown",
                originalBytes,
                protectionDomain(classesDirectory)));
        assertFalse(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(),
                internalName,
                originalBytes,
                protectionDomain(temporaryDirectory)));
        assertFalse(snapshot.containsClass(
                ClassLoader.getSystemClassLoader(), internalName + "Unknown", protectionDomain(classesDirectory)));

        byte[] changedBytes = originalBytes.clone();
        changedBytes[changedBytes.length - 1] ^= 1;
        Files.write(classFile, changedBytes);
        assertTrue(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(),
                internalName,
                originalBytes,
                protectionDomain(classesDirectory)),
                "the published snapshot must remain immutable after its source changes");
        assertFalse(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(),
                internalName,
                changedBytes,
                protectionDomain(classesDirectory)));
    }

    @Test
    void rejectsClasspathThatDiffersFromTheRustLaunchProfileDigest() throws Exception {
        Path classesDirectory = temporaryDirectory.resolve("classes");
        Files.createDirectories(classesDirectory);
        Path systemAgent = temporaryDirectory.resolve("observer-agent.jar");
        try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(systemAgent))) {
            // An empty agent archive is enough to exercise launch-profile binding.
        }
        String classPath = classesDirectory.toString();
        String wrongDigest = sha256Hex("different classpath");
        assertThrows(
                IllegalStateException.class,
                () -> RuntimeSystemClassPathSnapshot.capture(
                        classPath, wrongDigest, systemAgent.toString(), protectionDomain(systemAgent)));
    }

    private static byte[] classBytes(String internalName) throws Exception {
        try (InputStream input = ClassPathFixture.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            if (input == null) {
                throw new AssertionError("compiled classpath fixture is missing");
            }
            return input.readAllBytes();
        }
    }

    private static ProtectionDomain protectionDomain(Path origin) throws Exception {
        CodeSource source = new CodeSource(origin.toUri().toURL(), (java.security.cert.Certificate[]) null);
        return new ProtectionDomain(source, null, ClassLoader.getSystemClassLoader(), null);
    }

    private static String sha256Hex(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class ClassPathFixture {}
}
