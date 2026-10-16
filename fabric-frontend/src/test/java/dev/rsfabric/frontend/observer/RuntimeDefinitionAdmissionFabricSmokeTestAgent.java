package dev.rsfabric.frontend.observer;

import java.lang.instrument.Instrumentation;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.ProtectionDomain;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Test-only Java agent used by the pinned Fabric runtime receipt-to-sink live proof. */
public final class RuntimeDefinitionAdmissionFabricSmokeTestAgent {
    private static final int DIAGNOSTIC_MAGIC = 0x52534441;
    private static volatile Instrumentation instrumentation;
    private static volatile LiveTestAuthority liveAuthority;
    private static volatile Path diagnosticFile;

    private RuntimeDefinitionAdmissionFabricSmokeTestAgent() {}

    public static void premain(String ignoredArguments, Instrumentation value) {
        if (value == null) throw new IllegalArgumentException("Fabric live test agent requires Instrumentation");
        RuntimeClassDefinitionGate.prepareFinalDefinitionTransformer(value);
        instrumentation = value;
        String diagnosticPath = System.getProperty("rsfabric.definitionAdmission.diagnosticFile");
        if (diagnosticPath != null && !diagnosticPath.isBlank()) {
            diagnosticFile = Path.of(diagnosticPath);
            Runtime.getRuntime().addShutdownHook(new Thread(
                    RuntimeDefinitionAdmissionFabricSmokeTestAgent::writeDiagnostic,
                    "rs-fabric-definition-admission-diagnostic"));
        }
    }

    public static void arm(ClassLoader targetLoader, String admittedBinaryName, String receiptlessBinaryName) {
        if (targetLoader == null || admittedBinaryName == null || receiptlessBinaryName == null) {
            throw new IllegalArgumentException("Fabric live admission probe requires exact class-loader and names");
        }
        Instrumentation current = instrumentation;
        if (current == null) throw new IllegalStateException("Fabric definition admission test agent did not run");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!RuntimeClassDefinitionGate.available()) {
            if (System.nanoTime() >= deadline) {
                throw new IllegalStateException("native definition gate did not become available within 30 seconds");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("waiting for the native definition gate was interrupted", interrupted);
            }
        }
        RuntimeClassOriginSnapshot originSnapshot = PostMixinObserverAgent.runtimeClassOriginSnapshot();
        ClassLoader parentRuntimeLoader = originSnapshot.parentClassLoader();
        LiveTestAuthority testPolicy = new LiveTestAuthority(
                targetLoader,
                parentRuntimeLoader,
                admittedBinaryName.replace('.', '/'),
                receiptlessBinaryName.replace('.', '/'));
        liveAuthority = testPolicy;
        if (!RuntimeClassDefinitionGate.arm(testPolicy)) {
            throw new IllegalStateException("pinned Fabric runtime definition gate did not arm");
        }
        if (!RuntimeClassDefinitionGate.isTransformerRegistrationClosed()) {
            throw new IllegalStateException("definition gate armed without closing transformer registration");
        }
    }

    public static boolean wasDefined(ClassLoader loader, String binaryName) {
        Instrumentation current = instrumentation;
        if (current == null) throw new IllegalStateException("Fabric definition admission test agent did not run");
        for (Class<?> loaded : current.getAllLoadedClasses()) {
            if (loaded.getClassLoader() == loader && loaded.getName().equals(binaryName)) return true;
        }
        return false;
    }

    public static boolean isArmed() {
        return RuntimeClassDefinitionGate.isArmed();
    }

    public static String verifyModSourceReceipt(Class<?> type, String modId) {
        if (type == null || modId == null || modId.isBlank()) {
            throw new IllegalArgumentException("source receipt proof requires an exact Class and Mod id");
        }
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt receipt =
                PostMixinObserverAgent.runtimeDefinitionSourceReceipt(type);
        if (receipt == null
                || !receipt.internalName().equals(type.getName().replace('.', '/'))
                || type.getClassLoader() == null
                || type.getProtectionDomain() != receipt.protectionDomain().get()
                || !receipt.modIds().contains(modId)
                || receipt.trustedRuntimeArtifact()
                || receipt.origin() == null) {
            throw new IllegalStateException("the exact Mod host Class has no authenticated source receipt");
        }
        return receipt.origin().toString();
    }

    public static String verifyAdmittedDelegateAudit(ClassLoader loader, String binaryName) {
        LiveTestAuthority audit = liveAuthority;
        if (audit == null) throw new IllegalStateException("Fabric definition gate has no live test authority");
        LiveTestAuthority.Audit value = audit.admittedAudit;
        if (audit.admittedCalls.get() != 1 || value == null
                || value.loader() != loader
                || !value.internalName().equals(binaryName.replace('.', '/'))
                || !value.protectionDomain()
                || value.codeSource() == null
                || value.digest().length() != 64) {
            throw new IllegalStateException("receipt-backed class did not reach the exact delegate audit once");
        }
        if (audit.receiptlessCalls.get() != 0) {
            throw new IllegalStateException("receiptless target definition reached the delegate policy");
        }
        return value.digest();
    }

    public static String verifyModLambdaAudit(ClassLoader loader, String hostBinaryName) {
        LiveTestAuthority audit = liveAuthority;
        if (audit == null) throw new IllegalStateException("Fabric definition gate has no live test authority");
        LiveTestAuthority.HiddenAudit value = audit.modLambdaAudit;
        if (value == null || value.loader() != loader || value.lookupHost() == null
                || !value.lookupHost().getName().equals(hostBinaryName)
                || !value.evidence().hiddenClass()
                || value.evidence().verifiedJdkRuntimeRoute() != RuntimeDefinitionRoute.LAMBDA_METAFAC
                || !value.evidence().lookupHostReceiptBacked()
                || value.evidence().definitionReceiptBacked()
                || !value.evidence().sourceModIds().contains("rs_fabric_noop_mod")
                || value.evidence().trustedRuntimeArtifact()
                || value.evidence().sourceOrigin() == null) {
            throw new IllegalStateException("Mod lambda definition lost its exact host receipt provenance");
        }
        return value.lookupHost().getName();
    }

    public static String verifyParentRuntimeLambdaAudit(ClassLoader targetLoader) {
        LiveTestAuthority audit = liveAuthority;
        if (audit == null) throw new IllegalStateException("Fabric definition gate has no live test authority");
        LiveTestAuthority.HiddenAudit value = audit.parentRuntimeLambdaAudit;
        ClassLoader authenticatedParentLoader = PostMixinObserverAgent.runtimeClassOriginSnapshot().parentClassLoader();
        if (audit.parentRuntimeHiddenCalls.get() == 0 || value == null || value.lookupHost() == null
                || targetLoader == null || value.loader() != authenticatedParentLoader
                || !value.evidence().hiddenClass()
                || value.evidence().verifiedJdkRuntimeRoute() != RuntimeDefinitionRoute.LAMBDA_METAFAC
                || !value.evidence().lookupHostReceiptBacked()
                || value.evidence().definitionReceiptBacked()
                || !value.evidence().trustedRuntimeArtifact()
                || value.evidence().trustedJdkRuntimeHost()
                || value.evidence().sourceOrigin() == null
                || !value.evidence().sourceModIds().isEmpty()) {
            throw new IllegalStateException("parent runtime lambda did not retain its exact runtime-artifact receipt"
                    + " hidden_calls=" + audit.parentRuntimeHiddenCalls.get()
                    + " parent_loader=" + loaderIdentity(authenticatedParentLoader)
                    + " target_loader=" + loaderIdentity(targetLoader)
                    + " audit_loader=" + (value == null ? "null" : loaderIdentity(value.loader()))
                    + " audit_host=" + (value == null || value.lookupHost() == null
                            ? "null" : value.lookupHost().getName())
                    + " audit_evidence=" + (value == null ? "null" : value.evidence()));
        }
        return value.lookupHost().getName();
    }

    private static String loaderIdentity(ClassLoader loader) {
        return loader == null ? "bootstrap"
                : loader.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(loader));
    }

    public static int hiddenDefinitionPolicyCallCount() {
        LiveTestAuthority audit = liveAuthority;
        return audit == null ? 0 : audit.hiddenDefinitionPolicyCalls.get();
    }

    private static void writeDiagnostic() {
        Path output = diagnosticFile;
        if (output == null) return;
        Class<?> lookupClass = RuntimeClassDefinitionGate.lastRejectedLookupClass();
        ClassLoader definingLoader = RuntimeClassDefinitionGate.lastRejectedDefiningLoader();
        ClassLoader lookupLoader = lookupClass == null ? null : lookupClass.getClassLoader();
        if (lookupClass != null) {
            java.security.CodeSource source = lookupClass.getProtectionDomain().getCodeSource();
            System.err.println("RS_FABRIC_DEFINITION_ADMISSION_DIAGNOSTIC"
                    + " rejection=" + RuntimeClassDefinitionGate.lastRejectionCode()
                    + " lookup=" + lookupClass.getName()
                    + " lookup_loader=" + lookupLoader
                    + " lookup_origin=" + (source == null ? "null" : source.getLocation())
                    + " defining_loader=" + definingLoader
                    + " route=" + RuntimeClassDefinitionGate.lastRejectedRouteCode()
                    + " lookup_receipt_failure=" + RuntimeClassDefinitionGate.lastRejectedLookupReceiptFailureReason());
        }
        try {
            ByteBuffer data = ByteBuffer.allocate(Integer.BYTES * 15);
            data.putInt(DIAGNOSTIC_MAGIC);
            data.putInt(RuntimeClassDefinitionGate.lastRejectionCode());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedInternalNameHash());
            data.putInt(lookupClass == null ? 0 : lookupClass.getName().hashCode());
            data.putInt(lookupLoader == null ? 0 : lookupLoader.getClass().getName().hashCode());
            data.putInt(definingLoader == null ? 0 : definingLoader.getClass().getName().hashCode());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedDefinitionFlags());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedRouteCode());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedSourceReceiptCode());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedSourceReceiptEvidenceFlags());
            data.putInt(RuntimeClassDefinitionGate.lastUnboundClassReceiptInternalNameHash());
            data.putInt(RuntimeClassDefinitionGate.lastUnboundClassReceiptReason());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedLookupReceiptFailureReason());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedLookupReceiptOutcome());
            data.putInt(RuntimeClassDefinitionGate.lastRejectedHiddenNameShapeCode());
            Path parent = output.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.write(output, data.array(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // Test diagnostics must not obscure the JVM's original startup or shutdown result.
        }
    }

    private static final class LiveTestAuthority implements RuntimeDefinitionPolicy {
        private record Audit(
                ClassLoader loader,
                String internalName,
                boolean protectionDomain,
                URL codeSource,
                String digest) {}

        private record HiddenAudit(ClassLoader loader, Class<?> lookupHost, RuntimeDefinitionEvidence evidence) {}

        private final ClassLoader expectedLoader;
        private final ClassLoader expectedParentRuntimeLoader;
        private final String admittedInternalName;
        private final String receiptlessInternalName;
        private final AtomicInteger admittedCalls = new AtomicInteger();
        private final AtomicInteger receiptlessCalls = new AtomicInteger();
        private final AtomicInteger hiddenDefinitionPolicyCalls = new AtomicInteger();
        private final AtomicInteger parentRuntimeHiddenCalls = new AtomicInteger();
        private volatile HiddenAudit modLambdaAudit;
        private volatile HiddenAudit parentRuntimeLambdaAudit;
        private volatile Audit admittedAudit;

        LiveTestAuthority(
                ClassLoader expectedLoader,
                ClassLoader expectedParentRuntimeLoader,
                String admittedInternalName,
                String receiptlessInternalName) {
            this.expectedLoader = expectedLoader;
            this.expectedParentRuntimeLoader = expectedParentRuntimeLoader;
            this.admittedInternalName = admittedInternalName;
            this.receiptlessInternalName = receiptlessInternalName;
        }

        @Override
        public boolean authorize(
                long admissionIdentity,
                ClassLoader definingLoader,
                Class<?> lookupClass,
                String internalName,
                byte[] exactClassBytes,
                ProtectionDomain protectionDomain,
                RuntimeDefinitionEvidence evidence) {
            if (evidence == null) throw new IllegalStateException("definition evidence is required");
            if (evidence.hiddenClass()) {
                if (evidence.verifiedJdkRuntimeRoute() == RuntimeDefinitionRoute.NONE
                        || evidence.definitionReceiptBacked()) {
                    throw new IllegalStateException("hidden definition did not carry JDK lambda evidence");
                }
                boolean trustedParentRuntimeHost = definingLoader == expectedParentRuntimeLoader
                        && evidence.lookupHostReceiptBacked()
                        && evidence.trustedRuntimeArtifact()
                        && evidence.sourceOrigin() != null
                        && evidence.sourceModIds().isEmpty()
                        && !evidence.trustedJdkRuntimeHost();
                if (definingLoader != expectedLoader && !evidence.trustedJdkRuntimeHost()
                        && !trustedParentRuntimeHost) {
                    throw new IllegalStateException("non-Mod hidden definition lacks exact runtime host provenance");
                }
                hiddenDefinitionPolicyCalls.incrementAndGet();
                if (trustedParentRuntimeHost
                        && evidence.verifiedJdkRuntimeRoute() == RuntimeDefinitionRoute.LAMBDA_METAFAC) {
                    parentRuntimeHiddenCalls.incrementAndGet();
                    parentRuntimeLambdaAudit = new HiddenAudit(definingLoader, lookupClass, evidence);
                }
                if (definingLoader == expectedLoader && lookupClass != null
                        && evidence.lookupHostReceiptBacked()
                        && evidence.sourceModIds().contains("rs_fabric_noop_mod")) {
                    modLambdaAudit = new HiddenAudit(definingLoader, lookupClass, evidence);
                }
            }
            if (definingLoader == expectedLoader && admittedInternalName.equals(internalName)) {
                if (evidence == null || !evidence.definitionReceiptBacked()
                        || evidence.hiddenClass() || evidence.sourceOrigin() == null) {
                    throw new IllegalStateException("live receipt-backed definition lost its source provenance");
                }
                int count = admittedCalls.incrementAndGet();
                URL codeSource = protectionDomain == null || protectionDomain.getCodeSource() == null
                        ? null
                        : protectionDomain.getCodeSource().getLocation();
                admittedAudit = new Audit(
                        definingLoader,
                        internalName,
                        protectionDomain != null,
                        codeSource,
                        sha256(exactClassBytes));
                if (count != 1) {
                    throw new IllegalStateException("receipt-backed delegate policy was called more than once");
                }
            } else if (definingLoader == expectedLoader && receiptlessInternalName.equals(internalName)) {
                receiptlessCalls.incrementAndGet();
            }
            return true;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK has no SHA-256 implementation", impossible);
        }
    }
}
