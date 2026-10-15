package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

final class RuntimeDefinitionSourceReceiptRegistryTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void bindsRawOriginToExactPostMixinDefinitionBytesAndConsumesOnce() throws Exception {
        Fixture fixture = fixture();
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());

        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot());

        assertNotNull(receipt);
        assertEquals(fixture.origin(), receipt.origin());
        assertArrayEquals(sha256(fixture.rawBytes()), receipt.rawClassDigest());
        assertArrayEquals(sha256(fixture.transformedBytes()), receipt.definitionDigest());
        registry.finish(token);
        assertEquals(new RuntimeDefinitionSourceReceiptRegistry.Metrics(1, 1, 1), registry.metrics());
        assertNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()),
                "a source receipt cannot authorize two definitions");
    }

    @Test
    void rejectsReplayWhileTheDefinitionSourceFrameIsStillOpen() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = beginFixture(registry, fixture);
        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        assertNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(token);
        assertEquals(new RuntimeDefinitionSourceReceiptRegistry.Metrics(1, 1, 0), registry.metrics());
    }

    @Test
    void sourcePairMetricDoesNotClaimThatTheVmDefinedTheClass() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = beginFixture(registry, fixture);

        registry.finish(token);

        assertEquals(new RuntimeDefinitionSourceReceiptRegistry.Metrics(1, 1, 1), registry.metrics(),
                "source_pairs describes the two captured byte stages, not a definition sink event");
    }

    @Test
    void rejectsWrongDefinitionBytesLoaderAndProtectionDomainOrigin() throws Exception {
        Fixture fixture = fixture();

        RuntimeDefinitionSourceReceiptRegistry wrongBytes = new RuntimeDefinitionSourceReceiptRegistry();
        Object wrongBytesToken = beginFixture(wrongBytes, fixture);
        byte[] changedBytes = fixture.transformedBytes().clone();
        changedBytes[changedBytes.length - 1] ^= 1;
        assertNull(wrongBytes.consume(
                fixture.loader(), fixture.internalName(), changedBytes,
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        wrongBytes.finish(wrongBytesToken);

        RuntimeDefinitionSourceReceiptRegistry wrongLoader = new RuntimeDefinitionSourceReceiptRegistry();
        Object wrongLoaderToken = beginFixture(wrongLoader, fixture);
        ClassLoader otherLoader = new ClassLoader(fixture.loader()) {};
        assertNull(wrongLoader.consume(
                otherLoader, fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        wrongLoader.finish(wrongLoaderToken);

        RuntimeDefinitionSourceReceiptRegistry wrongOrigin = new RuntimeDefinitionSourceReceiptRegistry();
        Object wrongOriginToken = beginFixture(wrongOrigin, fixture);
        Path decoyRoot = Files.createDirectory(temporaryDirectory.resolve("decoy-origin"));
        ProtectionDomain decoyDomain = new ProtectionDomain(
                new CodeSource(decoyRoot.toUri().toURL(), (java.security.cert.Certificate[]) null),
                null, fixture.loader(), null);
        assertNull(wrongOrigin.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                decoyDomain, fixture.snapshot()));
        wrongOrigin.finish(wrongOriginToken);
    }

    @Test
    void nestedLoadsConsumeOnlyTheirOwnThreadLocalReceipt() throws Exception {
        Fixture fixture = fixture();
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object outer = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());

        Object inner = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(inner);

        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(outer);
    }

    @Test
    void unrelatedNestedLoaderDefinitionDoesNotInvalidateTheOpenKnotReceipt() throws Exception {
        Fixture fixture = fixture();
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());

        ClassLoader unrelatedLoader = new ClassLoader(fixture.loader()) {};
        assertNull(registry.consume(
                unrelatedLoader, "example/Dependency", fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(token);
    }

    @Test
    void rejectsDuplicateSourceCaptureAndUnmatchedFrameClosure() throws Exception {
        Fixture fixture = fixture();
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        assertNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));

        assertTrue(throwsSecurityException(() -> registry.finish(new Object())));
        registry.finish(token);
    }

    private Object beginFixture(RuntimeDefinitionSourceReceiptRegistry registry, Fixture fixture) throws Exception {
        Object delegate = new Object();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        return token;
    }

    private Fixture fixture() throws Exception {
        URL resource = Fixture.class.getResource("/" + Fixture.class.getName().replace('.', '/') + ".class");
        assertNotNull(resource);
        byte[] rawBytes;
        try (var input = resource.openStream()) {
            rawBytes = input.readAllBytes();
        }
        byte[] transformedBytes = addSourceDebugExtension(rawBytes);
        URL codeSource = Fixture.class.getProtectionDomain().getCodeSource().getLocation();
        Path origin = Path.of(codeSource.toURI()).toRealPath();
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("receipt-test", origin)),
                Fixture.class.getClassLoader(), RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        assertTrue(snapshot.matchesClassDigest(origin, Fixture.class.getName().replace('.', '/'), sha256(rawBytes)));
        return new Fixture(
                resource,
                rawBytes,
                transformedBytes,
                Fixture.class.getClassLoader(),
                Fixture.class.getName().replace('.', '/'),
                origin,
                snapshot);
    }

    private static byte[] addSourceDebugExtension(byte[] classBytes) {
        ClassReader reader = new ClassReader(classBytes);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public void visitSource(String source, String debug) {
                super.visitSource(source, "runtime-definition-receipt-test");
            }
        }, 0);
        return writer.toByteArray();
    }

    private static byte[] sha256(byte[] bytes) throws Exception {
        return java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private static boolean throwsSecurityException(Runnable action) {
        try {
            action.run();
            return false;
        } catch (SecurityException expected) {
            return true;
        }
    }

    private record Fixture(
            URL resource,
            byte[] rawBytes,
            byte[] transformedBytes,
            ClassLoader loader,
            String internalName,
            Path origin,
            RuntimeClassOriginSnapshot snapshot) {}

}
