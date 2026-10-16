package dev.rsfabric.frontend.observer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.HexFormat;
import java.security.CodeSource;
import java.security.CodeSigner;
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
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot());

        assertNotNull(receipt);
        assertEquals(fixture.origin(), receipt.origin());
        assertArrayEquals(sha256(fixture.rawBytes()), receipt.rawClassDigest());
        assertArrayEquals(sha256(fixture.transformedBytes()), receipt.definitionDigest());
        registry.finish(token, Fixture.class, fixture.snapshot());
        assertEquals(new RuntimeDefinitionSourceReceiptRegistry.Metrics(1, 1, 1), registry.metrics());
        assertNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()),
                "a source receipt cannot authorize two definitions");
    }

    @Test
    void resolvesPreSnapshotKnotObservationOnlyAfterTheFrozenSnapshotIsPublished() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = beginFixture(registry, fixture);

        registry.finish(token, Fixture.class, null);

        assertNull(registry.receiptForClass(Fixture.class),
                "pre-snapshot source bytes are pending evidence, not an authorization receipt");
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt receipt =
                registry.receiptForClass(Fixture.class, fixture.snapshot());
        assertNotNull(receipt, "a published snapshot must resolve the exact pending source and Class identity");
        assertEquals(fixture.origin(), receipt.origin());
        assertArrayEquals(sha256(fixture.rawBytes()), receipt.rawClassDigest());
        assertArrayEquals(sha256(fixture.transformedBytes()), receipt.definitionDigest());
        assertFalse(receipt.trustedRuntimeArtifact());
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
        registry.finish(token, Fixture.class, fixture.snapshot());
        assertEquals(new RuntimeDefinitionSourceReceiptRegistry.Metrics(1, 1, 1), registry.metrics());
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
    void successfulKnotObservationBindsClassIdentityBeforeAdmissionWithoutAuthorizingDefinitions() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = beginFixture(registry, fixture);

        registry.finish(token, Fixture.class, fixture.snapshot());

        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt receipt = registry.receiptForClass(Fixture.class);
        assertNotNull(receipt, "a completed exact Knot source observation must bind its returned Class identity");
        assertEquals(fixture.origin(), receipt.origin());
        assertArrayEquals(sha256(fixture.rawBytes()), receipt.rawClassDigest());
        assertArrayEquals(sha256(fixture.transformedBytes()), receipt.definitionDigest());
        assertEquals(Fixture.class.getProtectionDomain(), receipt.protectionDomain().get());
        assertTrue(!receipt.admissionTicketConsumed(),
                "a pre-arm source observation must not claim that the definition gate authorized it");
        assertNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()),
                "a completed pre-arm observation is not a reusable definition ticket");
    }

    @Test
    void parentRuntimeHiddenHostRequiresExactParentClassBytesFromThePinnedRuntimeArtifact() throws Exception {
        Fixture fixture = fixture();
        RuntimeClassOriginSnapshot snapshot = runtimeArtifactSnapshot(fixture);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        registry.captureParentClassDefinition(
                fixture.loader(), fixture.internalName(), Fixture.class.getProtectionDomain(), fixture.rawBytes(), snapshot);

        RuntimeDefinitionSourceReceiptRegistry.RuntimeArtifactClassReceipt receipt =
                registry.runtimeArtifactReceiptForClass(Fixture.class, snapshot);

        assertNotNull(receipt);
        assertEquals(fixture.origin(), receipt.origin());
        assertArrayEquals(sha256(fixture.rawBytes()), receipt.definitionDigest());
        assertEquals(Fixture.class.getProtectionDomain(), receipt.protectionDomain());

        RuntimeDefinitionSourceReceiptRegistry changedBytes = new RuntimeDefinitionSourceReceiptRegistry();
        byte[] altered = fixture.rawBytes().clone();
        altered[altered.length - 1] ^= 1;
        changedBytes.captureParentClassDefinition(
                fixture.loader(), fixture.internalName(), Fixture.class.getProtectionDomain(), altered, snapshot);
        assertNull(changedBytes.runtimeArtifactReceiptForClass(Fixture.class, snapshot),
                "the transformer input must match the exact class digest in the frozen runtime artifact");

        RuntimeDefinitionSourceReceiptRegistry changedProtectionDomain = new RuntimeDefinitionSourceReceiptRegistry();
        ProtectionDomain borrowedDomain = new ProtectionDomain(
                Fixture.class.getProtectionDomain().getCodeSource(), null, fixture.loader(), null);
        changedProtectionDomain.captureParentClassDefinition(
                fixture.loader(), fixture.internalName(), borrowedDomain, fixture.rawBytes(), snapshot);
        assertNull(changedProtectionDomain.runtimeArtifactReceiptForClass(Fixture.class, snapshot),
                "a source receipt cannot be borrowed across ProtectionDomain identities");
    }

    @Test
    void parentHiddenHostReceiptDoesNotTreatModArtifactsAsRuntimeLibraries() throws Exception {
        Fixture fixture = fixture();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        registry.captureParentClassDefinition(
                fixture.loader(), fixture.internalName(), Fixture.class.getProtectionDomain(), fixture.rawBytes(),
                fixture.snapshot());

        assertNull(registry.runtimeArtifactReceiptForClass(Fixture.class, fixture.snapshot()),
                "a class from a Mod origin cannot be reclassified as a parent runtime artifact");
    }

    @Test
    void consumesPinnedMixinGeneratedInnerClassReceiptWithoutANameMatchedResource() throws Exception {
        String mixinName = "example/ExampleMixin";
        String sourceName = mixinName + "$1";
        String targetName = "net/minecraft/example/Target";
        String generatedName = targetName + "$Anonymous$0123456789abcdef";
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("mixin-generated-mod"));
        byte[] mixinBytes = emptyClass(mixinName);
        byte[] sourceBytes = emptyClass(sourceName);
        Files.createDirectories(modOrigin.resolve(mixinName).getParent());
        Files.write(modOrigin.resolve(mixinName + ".class"), mixinBytes);
        Files.write(modOrigin.resolve(sourceName + ".class"), sourceBytes);
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mixin_generated_mod", modOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        byte[] definitionBytes = addSourceDebugExtension(emptyClass(generatedName));
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new java.security.CodeSource(null, (java.security.CodeSigner[]) null), null, loader, null);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object delegate = new Object();

        registry.captureMixinGeneratedSource(generatedName, sourceName, targetName, mixinName, snapshot);
        Object token = registry.begin(delegate, loader,
                generatedName.replace('/', '.'));
        registry.capturePreMixinBytes(delegate, generatedName.replace('/', '.'), null);
        registry.captureDefinitionBytes(delegate, generatedName.replace('/', '.'), definitionBytes);

        RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = registry.consume(
                loader, generatedName, definitionBytes, protectionDomain, snapshot);

        assertNotNull(receipt);
        assertEquals(modOrigin.toRealPath(), receipt.origin());
        assertEquals(sourceName, receipt.sourceInternalName());
        assertNotNull(receipt.mixinGeneratedSource());
        assertArrayEquals(sha256(sourceBytes), receipt.rawClassDigest());
        assertArrayEquals(sha256(definitionBytes), receipt.definitionDigest());
        Class<?> definedClass = loader.define(generatedName, definitionBytes, protectionDomain);
        registry.finish(token, definedClass, snapshot);

        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt classReceipt = registry.receiptForClass(definedClass);
        assertNotNull(classReceipt, "a consumed receipt must bind to the exact generated Class identity");
        assertEquals(generatedName, classReceipt.internalName());
        assertEquals(sourceName, classReceipt.mixinGeneratedSource().sourceInternalName());
        assertEquals(snapshot.modIdsForOrigin(modOrigin.toRealPath()), classReceipt.modIds());

        assertNull(registry.consume(loader, generatedName, definitionBytes, protectionDomain, snapshot),
                "the Mixin source receipt remains one-use");
    }

    @Test
    void consumesPinnedMixinExtrasGeneratorReceiptForItsExactFinalDefinitionBytes() throws Exception {
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("mixinextras-generator-mod"));
        writeClasspathClass(modOrigin, "com/llamalad7/mixinextras/utils/ClassGenUtils");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy");
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mixinextras_generator_mod", modOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        String generatedName = "com/llamalad7/mixinextras/sugar/impl/ref/generated/StringRefImpl";
        byte[] definitionBytes = addSourceDebugExtension(emptyClass(generatedName));
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(null, (java.security.CodeSigner[]) null), null, loader, null);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();

        registry.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);
        RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = registry.consume(
                loader, generatedName, definitionBytes, protectionDomain, snapshot);

        assertNotNull(receipt, "the exact MixinExtras generator sink must provide a one-use source receipt");
        assertEquals(modOrigin.toRealPath(), receipt.origin());
        assertEquals("com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator",
                receipt.sourceInternalName());
        assertArrayEquals(sha256(definitionBytes), receipt.definitionDigest());
        registry.consumeOrVerifyMixinExtrasGeneratedClassDefinition(
                loader, generatedName, definitionBytes, protectionDomain, snapshot);
        registry.completeMixinExtrasGeneratedClass(true);
        assertNull(registry.consume(loader, generatedName, definitionBytes, protectionDomain, snapshot),
                "the completed generator source receipt cannot be replayed");
    }

    @Test
    void definitionObserverConsumesPendingMixinExtrasReceiptWhenAdmissionIsInactive() throws Exception {
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("mixinextras-observer-consume-mod"));
        writeClasspathClass(modOrigin, "com/llamalad7/mixinextras/utils/ClassGenUtils");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy");
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mixinextras_observer_consume", modOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        String generatedName = "com/llamalad7/mixinextras/sugar/impl/ref/generated/BooleanRefImpl";
        byte[] definitionBytes = emptyClass(generatedName);
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(null, (CodeSigner[]) null), null, loader, null);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();

        registry.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);
        registry.consumeOrVerifyMixinExtrasGeneratedClassDefinition(
                loader, generatedName, definitionBytes, protectionDomain, snapshot);

        RuntimeDefinitionSourceReceiptRegistry.MixinExtrasGeneratedClassCompletion completion =
                registry.completeMixinExtrasGeneratedClass(false);
        assertTrue(completion.consumed());
        assertEquals(generatedName, completion.internalName());
        assertEquals(HexFormat.of().formatHex(sha256(definitionBytes)), completion.definitionSha256());
    }

    @Test
    void mixinExtrasGeneratorReceiptRejectsWrongNameBytesAndCodeSource() throws Exception {
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("mixinextras-generator-negative-mod"));
        writeClasspathClass(modOrigin, "com/llamalad7/mixinextras/utils/ClassGenUtils");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy");
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mixinextras_generator_negative_mod", modOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        String generatedName = "com/llamalad7/mixinextras/sugar/impl/ref/generated/BooleanRefImpl";
        byte[] definitionBytes = emptyClass(generatedName);
        ProtectionDomain nullLocation = new ProtectionDomain(
                new CodeSource(null, (java.security.CodeSigner[]) null), null, loader, null);
        RuntimeDefinitionSourceReceiptRegistry wrongName = new RuntimeDefinitionSourceReceiptRegistry();
        wrongName.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);
        assertNull(wrongName.consume(loader, "example/Dependency", definitionBytes, nullLocation, snapshot));
        assertEquals(RuntimeDefinitionSourceReceiptRegistry.CONSUME_REJECTION_IDENTITY_MISMATCH,
                wrongName.lastConsumeRejectionCode());
        assertNotNull(wrongName.consume(loader, generatedName, definitionBytes, nullLocation, snapshot),
                "an unrelated nested definition cannot consume the generated-class receipt");
        wrongName.completeMixinExtrasGeneratedClass(true);

        RuntimeDefinitionSourceReceiptRegistry wrongBytes = new RuntimeDefinitionSourceReceiptRegistry();
        wrongBytes.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);
        byte[] changedBytes = definitionBytes.clone();
        changedBytes[changedBytes.length - 1] ^= 1;
        assertNull(wrongBytes.consume(loader, generatedName, changedBytes, nullLocation, snapshot));
        assertEquals(RuntimeDefinitionSourceReceiptRegistry.CONSUME_REJECTION_DEFINITION_DIGEST,
                wrongBytes.lastConsumeRejectionCode());
        wrongBytes.abortMixinExtrasGeneratedClass();

        RuntimeDefinitionSourceReceiptRegistry wrongOrigin = new RuntimeDefinitionSourceReceiptRegistry();
        wrongOrigin.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);
        Path decoyOrigin = Files.createDirectory(temporaryDirectory.resolve("mixinextras-generator-decoy"));
        ProtectionDomain decoyDomain = new ProtectionDomain(
                new CodeSource(decoyOrigin.toUri().toURL(), (java.security.cert.Certificate[]) null),
                null, loader, null);
        assertNull(wrongOrigin.consume(loader, generatedName, definitionBytes, decoyDomain, snapshot));
        assertEquals(RuntimeDefinitionSourceReceiptRegistry.CONSUME_REJECTION_ORIGIN_OR_RAW_DIGEST,
                wrongOrigin.lastConsumeRejectionCode());
        wrongOrigin.abortMixinExtrasGeneratedClass();
    }

    @Test
    void snapshotOnlyMixinExtrasReceiptCanCompleteWithoutAdmissionConsumption() throws Exception {
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("mixinextras-snapshot-only-mod"));
        writeClasspathClass(modOrigin, "com/llamalad7/mixinextras/utils/ClassGenUtils");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy");
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mixinextras_snapshot_only", modOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        String generatedName = "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalRefImpl";
        byte[] definitionBytes = emptyClass(generatedName);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();

        registry.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);
        registry.completeMixinExtrasGeneratedClass(false);

        assertNull(registry.consume(loader, generatedName, definitionBytes,
                new ProtectionDomain(new CodeSource(null, (CodeSigner[]) null), null, loader, null), snapshot),
                "snapshot-only completion must discard rather than retain an unconsumed receipt");
        assertThrows(SecurityException.class, () -> registry.completeMixinExtrasGeneratedClass(false),
                "completion without a captured receipt is always invalid");
    }

    @Test
    void admissionEnabledMixinExtrasReceiptMustBeConsumedBeforeCompletion() throws Exception {
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("mixinextras-admission-required-mod"));
        writeClasspathClass(modOrigin, "com/llamalad7/mixinextras/utils/ClassGenUtils");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/LocalRefClassGenerator");
        writeClasspathClass(modOrigin,
                "com/llamalad7/mixinextras/sugar/impl/ref/generated/GeneratedImplDummy");
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("mixinextras_admission_required", modOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        String generatedName = "com/llamalad7/mixinextras/sugar/impl/ref/generated/LocalRefImpl";
        byte[] definitionBytes = emptyClass(generatedName);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();

        registry.captureMixinExtrasGeneratedClass(generatedName, definitionBytes, snapshot);

        assertThrows(SecurityException.class, () -> registry.verifyConsumedMixinExtrasGeneratedClass(
                loader, generatedName, definitionBytes,
                new ProtectionDomain(new CodeSource(null, (CodeSigner[]) null), null, loader, null), snapshot),
                "a definition observer cannot claim that admission consumed an open receipt");
        assertThrows(SecurityException.class, () -> registry.completeMixinExtrasGeneratedClass(true),
                "an armed admission path must still reject an unconsumed generated-class receipt");
        assertThrows(SecurityException.class, () -> registry.completeMixinExtrasGeneratedClass(false),
                "a failed completion must clear the thread-local receipt");
    }

    @Test
    void rejectsMixinGeneratedReceiptWhenItsMixinAndInnerSourcesDoNotShareOneModOrigin() throws Exception {
        String mixinName = "example/ExampleMixin";
        String sourceName = mixinName + "$1";
        String targetName = "net/minecraft/example/Target";
        String generatedName = targetName + "$Anonymous$0123456789abcdef";
        Path mixinOrigin = Files.createDirectory(temporaryDirectory.resolve("mixin-owner-origin"));
        Path innerOrigin = Files.createDirectory(temporaryDirectory.resolve("mixin-inner-origin"));
        Files.createDirectories(mixinOrigin.resolve(mixinName).getParent());
        Files.createDirectories(innerOrigin.resolve(sourceName).getParent());
        Files.write(mixinOrigin.resolve(mixinName + ".class"), emptyClass(mixinName));
        Files.write(innerOrigin.resolve(sourceName + ".class"), emptyClass(sourceName));
        DefiningLoader loader = new DefiningLoader(Fixture.class.getClassLoader());
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(
                        new RuntimeClassOriginSnapshot.ArtifactRoot("mixin_owner", mixinOrigin),
                        new RuntimeClassOriginSnapshot.ArtifactRoot("mixin_inner", innerOrigin)),
                loader,
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        byte[] definitionBytes = emptyClass(generatedName);
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object delegate = new Object();
        Object token = registry.begin(delegate, loader, generatedName.replace('/', '.'));
        registry.captureMixinGeneratedSource(generatedName, sourceName, targetName, mixinName, snapshot);
        registry.capturePreMixinBytes(delegate, generatedName.replace('/', '.'), null);
        registry.captureDefinitionBytes(delegate, generatedName.replace('/', '.'), definitionBytes);

        assertNull(registry.consume(loader, generatedName, definitionBytes,
                new ProtectionDomain(null, null, loader, null), snapshot));
        assertEquals(RuntimeDefinitionSourceReceiptRegistry.CONSUME_REJECTION_INCOMPLETE_EVIDENCE,
                registry.lastConsumeRejectionCode());
        registry.finish(token);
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
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());

        Object inner = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(inner, Fixture.class, fixture.snapshot());

        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(outer, Fixture.class, fixture.snapshot());
    }

    @Test
    void unrelatedNestedLoaderDefinitionDoesNotInvalidateTheOpenKnotReceipt() throws Exception {
        Fixture fixture = fixture();
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());

        ClassLoader unrelatedLoader = new ClassLoader(fixture.loader()) {};
        assertNull(registry.consume(
                unrelatedLoader, "example/Dependency", fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        assertNotNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));
        registry.finish(token, Fixture.class, fixture.snapshot());
    }

    @Test
    void consumesExactGameTransformerPreimageForEntrypointPatchedClassBytes() throws Exception {
        Fixture fixture = fixture();
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("game-transformer-test-mod"));
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("game-transformer-test-mod", modOrigin)),
                fixture.loader(),
                List.of(modOrigin, fixture.origin()),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                        "game-transformer-test",
                        fixture.origin())),
                RuntimeClassPathExpansionPlan.empty(),
                List.of(modOrigin),
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        byte[] preMixinBytes = addSourceDebugExtension(fixture.rawBytes());
        byte[] definitionBytes = addSourceDebugExtension(preMixinBytes);
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        registry.captureGameTransformerSource(fixture.origin(), Fixture.class.getName(), fixture.rawBytes());
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), preMixinBytes);
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), definitionBytes);

        RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = registry.consume(
                fixture.loader(), fixture.internalName(), definitionBytes,
                Fixture.class.getProtectionDomain(), snapshot);

        assertNotNull(receipt, "a pinned GameTransformer may supply a patched ClassNode without Knot raw lookup");
        assertEquals(fixture.origin(), receipt.origin());
        assertArrayEquals(sha256(fixture.rawBytes()), receipt.rawClassDigest());
        assertArrayEquals(sha256(definitionBytes), receipt.definitionDigest());
        registry.finish(token, Fixture.class, snapshot);
        assertNotNull(registry.receiptForClass(Fixture.class));

        RuntimeDefinitionSourceReceiptRegistry changedSource = new RuntimeDefinitionSourceReceiptRegistry();
        byte[] alteredSourceBytes = fixture.rawBytes().clone();
        alteredSourceBytes[alteredSourceBytes.length - 1] ^= 1;
        changedSource.captureGameTransformerSource(fixture.origin(), Fixture.class.getName(), alteredSourceBytes);
        Object changedToken = changedSource.begin(delegate, fixture.loader(), Fixture.class.getName());
        changedSource.capturePreMixinBytes(delegate, Fixture.class.getName(), preMixinBytes);
        changedSource.captureDefinitionBytes(delegate, Fixture.class.getName(), definitionBytes);
        assertNull(changedSource.consume(
                fixture.loader(), fixture.internalName(), definitionBytes,
                Fixture.class.getProtectionDomain(), snapshot),
                "the captured GameTransformer preimage must match the frozen classpath digest");
        changedSource.finish(changedToken);
    }

    @Test
    void authenticatesRuntimeSelectedMultiReleaseJarClassBytes() throws Exception {
        Fixture fixture = fixture();
        Path multiReleaseJar = temporaryDirectory.resolve("multi-release-runtime.jar");
        byte[] versionedBytes = addSourceDebugExtension(fixture.rawBytes());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().putValue("Multi-Release", "true");
        try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(multiReleaseJar), manifest)) {
            output.putNextEntry(new JarEntry(fixture.internalName() + ".class"));
            output.write(fixture.rawBytes());
            output.closeEntry();
            output.putNextEntry(new JarEntry("META-INF/versions/9/" + fixture.internalName() + ".class"));
            output.write(versionedBytes);
            output.closeEntry();
        }
        RuntimeClassOriginSnapshot snapshot = RuntimeClassOriginSnapshot.captureForTesting(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("multi-release-test", multiReleaseJar)),
                fixture.loader(), RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
        URL versionedResource = new URL("jar:" + multiReleaseJar.toUri().toURL().toExternalForm()
                + "!/META-INF/versions/9/" + fixture.internalName() + ".class");
        byte[] definitionBytes = addSourceDebugExtension(versionedBytes);
        ProtectionDomain protectionDomain = new ProtectionDomain(
                new CodeSource(multiReleaseJar.toUri().toURL(), (java.security.cert.Certificate[]) null),
                null, fixture.loader(), null);

        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object delegate = new Object();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", versionedResource, versionedBytes);
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), versionedBytes);
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), definitionBytes);
        RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = registry.consume(
                fixture.loader(), fixture.internalName(), definitionBytes, protectionDomain, snapshot);

        assertNotNull(receipt, "the frozen runtime view hashes the class selected from a multi-release JAR");
        assertEquals(multiReleaseJar.toRealPath(), receipt.origin());
        assertArrayEquals(sha256(versionedBytes), receipt.rawClassDigest());
        assertFalse(java.util.Arrays.equals(sha256(fixture.rawBytes()), receipt.rawClassDigest()));
        registry.abort(token);

        RuntimeDefinitionSourceReceiptRegistry changedBytes = new RuntimeDefinitionSourceReceiptRegistry();
        Object changedToken = changedBytes.begin(delegate, fixture.loader(), Fixture.class.getName());
        changedBytes.captureRaw(delegate, fixture.internalName() + ".class", versionedResource, fixture.rawBytes());
        changedBytes.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        changedBytes.captureDefinitionBytes(delegate, Fixture.class.getName(), definitionBytes);
        assertNull(changedBytes.consume(
                fixture.loader(), fixture.internalName(), definitionBytes, protectionDomain, snapshot),
                "the base entry cannot stand in for the JDK-selected versioned class bytes");
        changedBytes.finish(changedToken);
    }

    @Test
    void rejectsDuplicateSourceCaptureAndUnmatchedFrameClosure() throws Exception {
        Fixture fixture = fixture();
        Object delegate = new Object();
        RuntimeDefinitionSourceReceiptRegistry registry = new RuntimeDefinitionSourceReceiptRegistry();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
        registry.captureDefinitionBytes(delegate, Fixture.class.getName(), fixture.transformedBytes());
        assertNull(registry.consume(
                fixture.loader(), fixture.internalName(), fixture.transformedBytes(),
                Fixture.class.getProtectionDomain(), fixture.snapshot()));

        assertTrue(throwsSecurityException(() -> registry.finish(new Object())));
        registry.finish(token, Fixture.class, fixture.snapshot());
        assertNull(registry.receiptForClass(Fixture.class),
                "an invalid source frame cannot bind a successful Class identity");
    }

    private Object beginFixture(RuntimeDefinitionSourceReceiptRegistry registry, Fixture fixture) throws Exception {
        Object delegate = new Object();
        Object token = registry.begin(delegate, fixture.loader(), Fixture.class.getName());
        registry.captureRaw(delegate, fixture.internalName() + ".class", fixture.resource(), fixture.rawBytes());
        registry.capturePreMixinBytes(delegate, Fixture.class.getName(), fixture.rawBytes());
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

    private RuntimeClassOriginSnapshot runtimeArtifactSnapshot(Fixture fixture) throws Exception {
        Path modOrigin = Files.createDirectory(temporaryDirectory.resolve("runtime-receipt-test-mod"));
        ClassLoader targetLoader = new ClassLoader(fixture.loader()) {};
        return RuntimeClassOriginSnapshot.capture(
                List.of(new RuntimeClassOriginSnapshot.ArtifactRoot("unrelated-test-mod", modOrigin)),
                targetLoader,
                List.of(modOrigin, fixture.origin()),
                List.of(new RuntimeClassOriginSnapshot.RuntimeArtifactRoot(
                        RuntimeClassOriginSnapshot.RuntimeArtifactKind.MINECRAFT_RUNTIME_LIBRARY,
                        "test-runtime",
                        fixture.origin())),
                RuntimeClassPathExpansionPlan.empty(),
                List.of(fixture.origin()),
                RuntimeClassOriginSnapshot.DEFAULT_LIMITS);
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

    private static byte[] emptyClass(String internalName) {
        ClassWriter writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                internalName, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    private static void writeClasspathClass(Path origin, String internalName) throws Exception {
        Path target = origin.resolve(internalName + ".class");
        Files.createDirectories(target.getParent());
        try (var input = Fixture.class.getClassLoader().getResourceAsStream(internalName + ".class")) {
            assertNotNull(input, "pinned MixinExtras class is available: " + internalName);
            Files.write(target, input.readAllBytes());
        }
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

    private static final class DefiningLoader extends ClassLoader {
        DefiningLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> define(String internalName, byte[] bytes, ProtectionDomain protectionDomain) {
            return defineClass(internalName.replace('/', '.'), bytes, 0, bytes.length, protectionDomain);
        }
    }

}
