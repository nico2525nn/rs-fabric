package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RuntimeDefinitionSourceAdmissionAuthorityTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void targetLoaderNeedsOneMatchingReceiptBeforePolicyRuns() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry receipts = new RuntimeDefinitionSourceReceiptRegistry();
        AtomicInteger policyCalls = new AtomicInteger();
        RuntimeDefinitionSourceAdmissionAuthority authority = new RuntimeDefinitionSourceAdmissionAuthority(
                (identity, loader, lookup, name, bytes, domain) -> {
                    policyCalls.incrementAndGet();
                    return true;
                },
                receipts,
                fixture.snapshot());

        assertFalse(authority.authorize(
                1, fixture.loader(), null, fixture.internalName(), fixture.classBytes(), fixture.protectionDomain()),
                "a target-loader definition without an active source frame must be rejected");
        assertEquals(0, policyCalls.get(), "the policy must not see a definition without source evidence");

        Object delegate = new Object();
        Object token = receipts.begin(delegate, fixture.loader(), fixture.binaryName());
        try {
            receipts.captureRaw(delegate, fixture.resourceName(), fixture.resource(), fixture.classBytes());
            receipts.captureDefinitionBytes(delegate, fixture.binaryName(), fixture.classBytes());
            assertTrue(authority.authorize(
                    2, fixture.loader(), null, fixture.internalName(),
                    fixture.classBytes(), fixture.protectionDomain()));
            assertFalse(authority.authorize(
                    3, fixture.loader(), null, fixture.internalName(),
                    fixture.classBytes(), fixture.protectionDomain()),
                    "a source receipt cannot authorize a second definition");
            assertEquals(1, policyCalls.get(), "the policy must run exactly once for the consumed receipt");
        } finally {
            receipts.finish(token);
        }
    }

    @Test
    void nonTargetLoaderRemainsUnderTheDelegateAuthorityPolicy() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry receipts = new RuntimeDefinitionSourceReceiptRegistry();
        AtomicInteger policyCalls = new AtomicInteger();
        RuntimeDefinitionSourceAdmissionAuthority allow = new RuntimeDefinitionSourceAdmissionAuthority(
                (identity, loader, lookup, name, bytes, domain) -> {
                    policyCalls.incrementAndGet();
                    return true;
                }, receipts, fixture.snapshot());
        ClassLoader otherLoader = new ClassLoader(fixture.loader()) {};

        assertTrue(allow.authorize(
                1, otherLoader, null, fixture.internalName(), fixture.classBytes(), fixture.protectionDomain()));
        assertEquals(1, policyCalls.get());

        RuntimeDefinitionSourceAdmissionAuthority deny = new RuntimeDefinitionSourceAdmissionAuthority(
                (identity, loader, lookup, name, bytes, domain) -> false, receipts, fixture.snapshot());
        assertFalse(deny.authorize(
                2, otherLoader, null, fixture.internalName(), fixture.classBytes(), fixture.protectionDomain()),
                "the source wrapper must preserve a delegate denial");
    }

    private Fixture fixture() throws Exception {
        byte[] classBytes;
        String binaryName = FixtureClass.class.getName();
        String internalName = binaryName.replace('.', '/');
        String resourceName = internalName + ".class";
        try (var input = FixtureClass.class.getResourceAsStream("/" + resourceName)) {
            if (input == null) throw new AssertionError("source-admission test fixture is missing");
            classBytes = input.readAllBytes();
        }

        Path artifact = temporaryDirectory.resolve("runtime-source-fixture.jar");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(artifact))) {
            output.putNextEntry(new JarEntry(resourceName));
            output.write(classBytes);
            output.closeEntry();
        }
        ClassLoader loader = new ClassLoader(getClass().getClassLoader()) {};
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("source-fixture", artifact)),
                loader, RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        URL resource = new URL("jar:" + artifact.toUri().toURL().toExternalForm() + "!/" + resourceName);
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(artifact.toUri().toURL(), (java.security.cert.Certificate[]) null),
                null, loader, null);
        return new Fixture(binaryName, internalName, resourceName, classBytes, loader,
                resource, protectionDomain, snapshot);
    }

    private record Fixture(
            String binaryName,
            String internalName,
            String resourceName,
            byte[] classBytes,
            ClassLoader loader,
            URL resource,
            ProtectionDomain protectionDomain,
            RuntimeClassOriginSnapshot snapshot) {}

    static final class FixtureClass {}
}
