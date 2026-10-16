package dev.rsfabric.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Properties;
import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.charset.MalformedInputException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class Phase4NativeEventBridgeTest {
    @Test
    void serverDoneBridgeRejectsUntrustedCallers() {
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.reportMinecraftServerDone(null));
    }

    @Test
    void duplicateCallbackOwnerClassesFromForeignLoadersAreRejected() throws Exception {
        for (String binaryName : new String[] {
            "dev.rsfabric.bridge.Phase4NativeEventBridge",
            "dev.rsfabric.frontend.observer.WorldAuthoritySessionTransformer",
            "net.minecraft.world.level.storage.LevelStorage"
        }) {
            Class<?> duplicate = defineDuplicateClass(binaryName);
            assertFalse(Phase4NativeEventBridge.isTrustedWorldAuthorityNativeOwner(duplicate), binaryName);
            assertFalse(duplicate.getClassLoader() == ClassLoader.getSystemClassLoader(), binaryName);
        }
    }

    @Test
    void loadedServerPropertiesDigestIsCanonicalAndCoversEveryEntry() {
        Properties first = new Properties();
        first.setProperty("level-name", "phase8 custom-world-雪");
        first.setProperty("enable-command-block", "false");
        Properties reordered = new Properties();
        reordered.setProperty("enable-command-block", "false");
        reordered.setProperty("level-name", "phase8 custom-world-雪");
        Properties changed = new Properties();
        changed.putAll(reordered);
        changed.setProperty("enable-command-block", "true");

        assertEquals(
                Phase4NativeEventBridge.canonicalServerPropertiesDigest(first),
                Phase4NativeEventBridge.canonicalServerPropertiesDigest(reordered));
        assertFalse(
                Phase4NativeEventBridge.canonicalServerPropertiesDigest(first)
                        .equals(Phase4NativeEventBridge.canonicalServerPropertiesDigest(changed)));
    }

    @Test
    void serverPropertiesReaderMatchesMinecraftUtf8AndLatin1Fallback(@TempDir Path directory) throws IOException {
        Path path = directory.resolve("server.properties");
        Files.writeString(
                path,
                "level-name=phase8 custom-world-雪\nlevel-type=minecraft\\:normal\n",
                StandardCharsets.UTF_8);
        Properties utf8 = Phase4NativeEventBridge.loadServerProperties(path);
        assertEquals("phase8 custom-world-雪", utf8.getProperty("level-name"));
        assertEquals("minecraft:normal", utf8.getProperty("level-type"));

        Files.write(path, new byte[] {'m', 'o', 't', 'd', '=', (byte) 0xe9, '\n'});
        Properties latin1 = Phase4NativeEventBridge.loadServerProperties(path);
        assertEquals("é", latin1.getProperty("motd"));

        byte[] latin1Bytes = {'m', 'o', 't', 'd', '=', (byte) 0xe9, '\n'};
        try (var strictUtf8 = Phase4NativeEventBridge.promotionServerPropertiesReader(
                        new ByteArrayInputStream(latin1Bytes), StandardCharsets.UTF_8)) {
            assertThrows(MalformedInputException.class, strictUtf8::readLine);
        }
        try (var fallback = Phase4NativeEventBridge.promotionServerPropertiesReader(
                        new ByteArrayInputStream(latin1Bytes), StandardCharsets.ISO_8859_1)) {
            assertEquals("motd=é", fallback.readLine());
        }
    }

    @Test
    void promotionStartupRequiresTheExactHybridPinnedServerPropertiesBytes() {
        String expected = "a".repeat(64);
        Phase4NativeEventBridge.requirePromotionServerPropertiesRawSha256(expected, expected);
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requirePromotionServerPropertiesRawSha256(
                        expected, "b".repeat(64)));
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requirePromotionServerPropertiesRawSha256(null, expected));
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requirePromotionServerPropertiesRawSha256(
                        "A".repeat(64), expected));
    }

    @Test
    void postReadInputCheckRejectsCommentOnlyChanges(@TempDir Path directory) throws IOException {
        Path path = directory.resolve("server.properties");
        Files.writeString(path, "level-name=world\n", StandardCharsets.UTF_8);
        String pinned = Phase4NativeEventBridge.rawServerPropertiesSha256(path);

        Phase4NativeEventBridge.requirePromotionServerPropertiesInputUnchanged(pinned, path);
        Files.writeString(path, "level-name=world\n# comment-only replacement\n", StandardCharsets.UTF_8);
        assertThrows(
                SecurityException.class,
                () -> Phase4NativeEventBridge.requirePromotionServerPropertiesInputUnchanged(pinned, path));
    }

    @Test
    void missingEmptyAndOversizedRuntimeRequirementInputClosesAdmission() throws Exception {
        assertInvalidRequirement(null, "subject");
        assertInvalidRequirement("", "subject");
        assertInvalidRequirement("unplanned-class-definition", null);
        assertInvalidRequirement("unplanned-class-definition", "");
        assertInvalidRequirement("k".repeat(65), "subject");
        assertInvalidRequirement("unplanned-class-definition", "s".repeat(1025));
    }

    @Test
    void validRuntimeRequirementPublishesOriginalBoundedReason() throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicReference<String> publishedKind = new AtomicReference<>();
        AtomicReference<String> publishedSubject = new AtomicReference<>();

        Phase4NativeEventBridge.reportRuntimeRequirement(
                admission,
                "unplanned-class-definition",
                "example/GeneratedClass",
                (kind, subject) -> {
                    publishedKind.set(kind);
                    publishedSubject.set(subject);
                });

        assertEquals("unplanned-class-definition", publishedKind.get());
        assertEquals("example/GeneratedClass", publishedSubject.get());
        assertFalse(admission.submitIfOpen(() -> {}));
    }

    @Test
    void phase8GeneratedClassReceiptScopeIsBoundToFixtureThreadAndSequence() throws Exception {
        Phase8GeneratedClassRequirementScope scope = new Phase8GeneratedClassRequirementScope();
        Object capability = scope.open(41);
        assertEquals(41, scope.requireCurrent(41));
        assertThrows(SecurityException.class, () -> scope.requireCurrent(40));

        AtomicReference<Throwable> offThreadResult = new AtomicReference<>();
        Thread otherThread = new Thread(() -> {
            try {
                scope.requireCurrent(41);
            } catch (Throwable failure) {
                offThreadResult.set(failure);
            }
        });
        otherThread.start();
        otherThread.join();
        assertTrue(offThreadResult.get() instanceof SecurityException);

        scope.close(capability);
        assertThrows(SecurityException.class, () -> scope.requireCurrent(41));
        assertThrows(SecurityException.class, () -> scope.close(capability));
        assertThrows(SecurityException.class, () -> scope.open(42));
    }

    private static void assertInvalidRequirement(String kind, String subject) throws Exception {
        RuntimeDispatchAdmission admission = new RuntimeDispatchAdmission();
        AtomicReference<String> publishedKind = new AtomicReference<>();
        AtomicReference<String> publishedSubject = new AtomicReference<>();

        Phase4NativeEventBridge.reportRuntimeRequirement(
                admission,
                kind,
                subject,
                (reportedKind, reportedSubject) -> {
                    publishedKind.set(reportedKind);
                    publishedSubject.set(reportedSubject);
                });

        assertEquals("observer-failure", publishedKind.get());
        assertEquals("invalid runtime requirement report input", publishedSubject.get());
        assertFalse(admission.submitIfOpen(() -> {}));
        assertFalse(admission.runIfOpen(() -> {}));
    }

    private static Class<?> defineDuplicateClass(String binaryName) throws ClassNotFoundException {
        String internalName = binaryName.replace('.', '/');
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, internalName, null, "java/lang/Object", null);
        writer.visitEnd();
        byte[] definition = writer.toByteArray();
        ClassLoader duplicateLoader = new ClassLoader(ClassLoader.getSystemClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!binaryName.equals(name)) {
                    return super.loadClass(name, resolve);
                }
                Class<?> defined = findLoadedClass(name);
                if (defined == null) {
                    defined = defineClass(name, definition, 0, definition.length);
                }
                if (resolve) {
                    resolveClass(defined);
                }
                return defined;
            }
        };
        return duplicateLoader.loadClass(binaryName);
    }
}
