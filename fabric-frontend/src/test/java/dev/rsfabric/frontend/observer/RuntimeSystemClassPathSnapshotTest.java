package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import java.util.List;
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
        Path classesOrigin = snapshot.exactClassOrigin(internalName, protectionDomain(classesDirectory));
        assertFalse(snapshot.authorizesClassBytesAtOrigin(
                "A".repeat(65_536), originalBytes, protectionDomain(classesDirectory), classesOrigin));
        assertFalse(snapshot.authorizesClassBytesAtOrigin(
                internalName,
                new byte[64 * 1024 * 1024 + 1],
                protectionDomain(classesDirectory),
                classesOrigin));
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

    @Test
    void rejectsMalformedAndJvmForbiddenClassNamesAcrossSystemOriginLookups() throws Exception {
        Path classesArchive = temporaryDirectory.resolve("malformed-classes.jar");
        Path systemAgent = temporaryDirectory.resolve("observer-agent.jar");
        List<String> invalidEntries = List.of(
                ".class",
                " .class",
                "/Absolute.class",
                "sample//DoubleSeparator.class",
                "../ParentTraversal.class",
                "sample/Trailing/.class",
                "sample/Dotted.Name.class",
                "sample/Bad;Name.class",
                "sample/Bad[Name.class");
        try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(classesArchive))) {
            jar.putNextEntry(new JarEntry("sample/Valid.class"));
            jar.write(new byte[] {4, 5, 6});
            jar.closeEntry();
            jar.putNextEntry(new JarEntry("module-info.class"));
            jar.write(new byte[] {7, 8, 9});
            jar.closeEntry();
            for (String entry : invalidEntries) {
                jar.putNextEntry(new JarEntry(entry));
                jar.write(new byte[] {1, 2, 3});
                jar.closeEntry();
            }
        }
        try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(systemAgent))) {
            // An empty agent archive is enough to bind the loaded-agent origin.
        }

        String classPath = classesArchive.toString();
        RuntimeSystemClassPathSnapshot snapshot = RuntimeSystemClassPathSnapshot.capture(
                classPath,
                sha256Hex(classPath),
                systemAgent.toString(),
                protectionDomain(systemAgent));
        ProtectionDomain classesDomain = protectionDomain(classesArchive);
        assertEquals(2, snapshot.classEntryCount(), "malformed paths are excluded while module descriptors remain inventoried");
        assertTrue(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(), "sample/Valid", new byte[] {4, 5, 6}, classesDomain));
        assertFalse(snapshot.authorizes(
                ClassLoader.getSystemClassLoader(), "module-info", new byte[] {7, 8, 9}, classesDomain));
        assertFalse(snapshot.containsClass(ClassLoader.getSystemClassLoader(), "module-info", classesDomain));
        assertNull(snapshot.exactClassOrigin("module-info", classesDomain));
        assertNull(snapshot.exactClassDigest("module-info", classesDomain));
        for (String invalidEntry : invalidEntries) {
            String internalName = invalidEntry.substring(0, invalidEntry.length() - ".class".length());
            assertFalse(snapshot.authorizes(
                    ClassLoader.getSystemClassLoader(), internalName, new byte[] {1, 2, 3}, classesDomain),
                    invalidEntry);
            assertFalse(snapshot.containsClass(ClassLoader.getSystemClassLoader(), internalName, classesDomain),
                    invalidEntry);
            assertTrue(snapshot.exactClassOrigin(internalName, classesDomain) == null, invalidEntry);
            assertTrue(snapshot.exactClassDigest(internalName, classesDomain) == null, invalidEntry);
        }
    }

    @Test
    void enforcesAggregateClassNameAndEntryBudgetsBeforeRetainingSystemOrigins() throws Exception {
        Path systemAgent = temporaryDirectory.resolve("observer-agent.jar");
        try (JarOutputStream ignored = new JarOutputStream(Files.newOutputStream(systemAgent))) {
            // An empty archive is enough to bind the loaded-agent origin.
        }

        Path nameLimitedClasses = Files.createDirectories(temporaryDirectory.resolve("name-limited-classes"));
        Files.write(nameLimitedClasses.resolve("A.class"), new byte[] {1});
        String nameLimitedClassPath = nameLimitedClasses.toString();
        RuntimeClassOriginSnapshot.Limits nameLimits = new RuntimeClassOriginSnapshot.Limits(
                8, 16, 8, 32, 64, 64, 64, 6, 8, 8);
        IllegalStateException nameLimitFailure = assertThrows(
                IllegalStateException.class,
                () -> RuntimeSystemClassPathSnapshot.captureForTesting(
                        nameLimitedClassPath,
                        sha256Hex(nameLimitedClassPath),
                        systemAgent.toString(),
                        protectionDomain(systemAgent),
                        nameLimits));
        assertTrue(nameLimitFailure.getMessage().contains("total class-name budget"));

        Path entryLimitedClasses = Files.createDirectories(temporaryDirectory.resolve("entry-limited-classes"));
        Files.write(entryLimitedClasses.resolve("A.class"), new byte[] {1});
        Files.write(entryLimitedClasses.resolve("B.class"), new byte[] {2});
        String entryLimitedClassPath = entryLimitedClasses.toString();
        RuntimeClassOriginSnapshot.Limits entryLimits = new RuntimeClassOriginSnapshot.Limits(
                8, 16, 1, 32, 64, 64, 64, 64, 8, 8);
        IllegalStateException entryLimitFailure = assertThrows(
                IllegalStateException.class,
                () -> RuntimeSystemClassPathSnapshot.captureForTesting(
                        entryLimitedClassPath,
                        sha256Hex(entryLimitedClassPath),
                        systemAgent.toString(),
                        protectionDomain(systemAgent),
                        entryLimits));
        assertTrue(entryLimitFailure.getMessage().contains("class-entry budget"));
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
