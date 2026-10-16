package dev.rsfabric.frontend.observer;

import java.security.ProtectionDomain;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;

/** Requires a consumed Knot source receipt or a narrowly verified JDK-generated class route. */
final class RuntimeDefinitionSourceAdmissionAuthority implements RuntimeDefinitionAuthority {
    static final int REJECTION_NONE = 0;
    static final int REJECTION_ROUTE_ON_NAMED_CLASS = 1;
    static final int REJECTION_HIDDEN_FLAGS_OR_ROUTE = 2;
    static final int REJECTION_LOOKUP_HOST_FIELDS = 3;
    static final int REJECTION_LOOKUP_HOST_PACKAGE = 4;
    static final int REJECTION_LOOKUP_HOST_RECEIPT = 5;
    static final int REJECTION_LOOKUP_HOST_PROTECTION_DOMAIN = 6;
    static final int REJECTION_LOOKUP_HOST_ORIGIN = 7;
    static final int REJECTION_LOOKUP_HOST_CLASSIFICATION = 8;
    static final int REJECTION_JDK_RUNTIME_HOST = 9;
    static final int REJECTION_SOURCE_RECEIPT = 10;
    static final int REJECTION_DELEGATE = 11;
    static final int REJECTION_JDK_DYNAMIC_PROXY = 12;

    static final int JVM_HIDDEN_CLASS_FLAG = 0x2;
    private static final int JVM_HIDDEN_CLASS_PUBLIC_FLAGS = 0x7;
    private static final int JVM17_ACCESS_VM_ANNOTATIONS_FLAG = 0x8;
    private static final int JVM_HIDDEN_CLASS_KNOWN_FLAGS =
            JVM_HIDDEN_CLASS_PUBLIC_FLAGS | JVM17_ACCESS_VM_ANNOTATIONS_FLAG;

    private final RuntimeDefinitionPolicy delegate;
    private final RuntimeDefinitionSourceReceiptRegistry receipts;
    private final RuntimeClassOriginSnapshot snapshot;
    private final boolean diagnosticCaptureEnabled;
    private volatile int lastRejectionCode;
    private volatile int lastRejectedInternalNameHash;
    private volatile Class<?> lastRejectedLookupClass;
    private volatile ClassLoader lastRejectedDefiningLoader;
    private volatile int lastRejectedDefinitionFlags;
    private volatile int lastRejectedRouteCode;
    private volatile int lastRejectedSourceReceiptCode;
    private volatile int lastRejectedSourceReceiptEvidenceFlags;
    private volatile int lastRejectedLookupReceiptFailureReason;
    private volatile int lastRejectedLookupReceiptOutcome;
    private volatile int lastRejectedHiddenNameShapeCode;

    RuntimeDefinitionSourceAdmissionAuthority(
            RuntimeDefinitionPolicy delegate,
            RuntimeDefinitionSourceReceiptRegistry receipts,
            RuntimeClassOriginSnapshot snapshot) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.receipts = Objects.requireNonNull(receipts, "receipts");
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.diagnosticCaptureEnabled = Boolean.getBoolean("rsfabric.definitionAdmission.captureDiagnostic");
    }

    @Override
    public boolean authorize(
            long admissionIdentity,
            ClassLoader definingLoader,
            Class<?> lookupClass,
            int definitionFlags,
            int verifiedJdkRuntimeRouteCode,
            String internalName,
            byte[] exactClassBytes,
            ProtectionDomain protectionDomain) {
        boolean hiddenClass = (definitionFlags & JVM_HIDDEN_CLASS_FLAG) != 0;
        RuntimeDefinitionRoute verifiedJdkRuntimeRoute =
                RuntimeDefinitionRoute.fromNativeCode(verifiedJdkRuntimeRouteCode);
        if (verifiedJdkRuntimeRoute == RuntimeDefinitionRoute.JDK_DYNAMIC_PROXY) {
            if (hiddenClass || definitionFlags != 0 || !isJdkDynamicProxyClass(internalName, exactClassBytes)) {
                return reject(REJECTION_JDK_DYNAMIC_PROXY, internalName);
            }
        } else if (verifiedJdkRuntimeRoute != RuntimeDefinitionRoute.NONE && !hiddenClass) {
            return reject(REJECTION_ROUTE_ON_NAMED_CLASS, internalName);
        }
        boolean systemDomainLoader = isJdkSystemDomainLoader(definingLoader);
        boolean unexpectedHiddenFlags = (definitionFlags & ~JVM_HIDDEN_CLASS_KNOWN_FLAGS) != 0
                || ((definitionFlags & JVM17_ACCESS_VM_ANNOTATIONS_FLAG) != 0 && !systemDomainLoader);
        if (hiddenClass && (unexpectedHiddenFlags || !verifiedJdkRuntimeRoute.admitsHiddenClass())) {
            captureJdkRuntimeHostRejection(
                    lookupClass, definingLoader, definitionFlags, verifiedJdkRuntimeRouteCode);
            lastRejectedHiddenNameShapeCode = hiddenNameShapeCode(internalName);
            return reject(REJECTION_HIDDEN_FLAGS_OR_ROUTE, internalName);
        }

        RuntimeDefinitionEvidence evidence;
        if (verifiedJdkRuntimeRoute == RuntimeDefinitionRoute.JDK_DYNAMIC_PROXY) {
            evidence = RuntimeDefinitionEvidence.withoutSource(
                    definitionFlags, false, verifiedJdkRuntimeRoute);
        } else if (definingLoader == snapshot.targetClassLoader()) {
            if (hiddenClass) {
                RuntimeDefinitionSourceReceiptRegistry.ClassReceipt host = authenticatedLookupHost(
                        definingLoader, lookupClass, internalName, protectionDomain);
                if (host == null) return false;
                evidence = new RuntimeDefinitionEvidence(
                        definitionFlags,
                        host.origin(),
                        host.modIds(),
                        false,
                        true,
                        host.trustedRuntimeArtifact(),
                        true,
                        verifiedJdkRuntimeRoute,
                        false);
            } else {
                RuntimeDefinitionSourceReceiptRegistry.Receipt receipt = receipts.consume(
                        definingLoader, internalName, exactClassBytes, protectionDomain, snapshot);
                if (receipt == null) {
                    lastRejectedSourceReceiptCode = receipts.lastConsumeRejectionCode();
                    lastRejectedSourceReceiptEvidenceFlags = receipts.lastConsumeEvidenceFlags();
                    return reject(REJECTION_SOURCE_RECEIPT, internalName);
                }
                Set<String> modIds = snapshot.modIdsForOrigin(receipt.origin());
                boolean runtimeArtifact = snapshot.runtimeArtifactForOrigin(receipt.origin()) != null;
                evidence = new RuntimeDefinitionEvidence(
                        definitionFlags,
                        receipt.origin(),
                        modIds,
                        true,
                        false,
                        runtimeArtifact,
                        false,
                        RuntimeDefinitionRoute.NONE,
                        false);
            }
        } else if (hiddenClass) {
            if (isPinnedApplicationParentLoader(definingLoader)) {
                RuntimeDefinitionSourceReceiptRegistry.RuntimeArtifactClassReceipt host =
                        receipts.runtimeArtifactReceiptForClass(lookupClass, snapshot);
                if (host == null || host.protectionDomain() != protectionDomain
                        || !samePackage(host.internalName(), internalName)) {
                    captureJdkRuntimeHostRejection(lookupClass, definingLoader,
                            definitionFlags, verifiedJdkRuntimeRouteCode);
                    return reject(REJECTION_LOOKUP_HOST_RECEIPT, internalName);
                }
                evidence = new RuntimeDefinitionEvidence(
                        definitionFlags,
                        host.origin(),
                        Set.of(),
                        false,
                        true,
                        true,
                        true,
                        verifiedJdkRuntimeRoute,
                        false);
            } else {
                if (!trustedJdkRuntimeLookupHost(definingLoader, lookupClass, internalName,
                        protectionDomain, systemDomainLoader, verifiedJdkRuntimeRoute, definitionFlags)) {
                    captureJdkRuntimeHostRejection(lookupClass, definingLoader,
                            definitionFlags, verifiedJdkRuntimeRouteCode);
                    return reject(REJECTION_JDK_RUNTIME_HOST, internalName);
                }
                evidence = RuntimeDefinitionEvidence.trustedJdkHidden(definitionFlags, verifiedJdkRuntimeRoute);
            }
        } else {
            evidence = RuntimeDefinitionEvidence.withoutSource(definitionFlags, hiddenClass, verifiedJdkRuntimeRoute);
        }
        boolean allowed = delegate.authorize(
                admissionIdentity,
                definingLoader,
                lookupClass,
                internalName,
                exactClassBytes,
                protectionDomain,
                evidence);
        return allowed || reject(REJECTION_DELEGATE, internalName);
    }

    private RuntimeDefinitionSourceReceiptRegistry.ClassReceipt authenticatedLookupHost(
            ClassLoader definingLoader,
            Class<?> lookupClass,
            String internalName,
            ProtectionDomain protectionDomain) {
        if (lookupClass == null || lookupClass.getClassLoader() != definingLoader
                || protectionDomain == null || lookupClass.getProtectionDomain() != protectionDomain
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(
                        internalName, RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes())) {
            reject(REJECTION_LOOKUP_HOST_FIELDS, internalName);
            return null;
        }
        String lookupInternalName = lookupClass.getName().replace('.', '/');
        if (!samePackage(lookupInternalName, internalName)) {
            reject(REJECTION_LOOKUP_HOST_PACKAGE, internalName);
            return null;
        }
        RuntimeDefinitionSourceReceiptRegistry.ClassReceipt host = receipts.receiptForClass(lookupClass, snapshot);
        if (host == null || !host.internalName().equals(lookupInternalName)) {
            lastRejectedLookupReceiptFailureReason = receipts.lastReceiptLookupFailureReason();
            lastRejectedLookupReceiptOutcome = receipts.diagnosticKnotReceiptOutcome(lookupInternalName);
            captureJdkRuntimeHostRejection(lookupClass, definingLoader, 0, RuntimeDefinitionRoute.NONE.nativeCode());
            reject(REJECTION_LOOKUP_HOST_RECEIPT, internalName);
            return null;
        }
        ProtectionDomain receiptDomain = host.protectionDomain().get();
        if (receiptDomain == null || receiptDomain != protectionDomain) {
            reject(REJECTION_LOOKUP_HOST_PROTECTION_DOMAIN, internalName);
            return null;
        }

        Path uniqueOrigin = snapshot.uniqueClassOrigin(lookupInternalName);
        RuntimeDefinitionSourceReceiptRegistry.MixinGeneratedSource generatedSource =
                host.mixinGeneratedSource();
        boolean authenticOrigin;
        if (generatedSource == null) {
            authenticOrigin = uniqueOrigin != null && uniqueOrigin.equals(host.origin())
                    && snapshot.matchesClassDigest(host.origin(), lookupInternalName, host.rawClassDigest());
        } else {
            Path sourceOrigin = snapshot.uniqueClassOrigin(generatedSource.sourceInternalName());
            Path mixinOrigin = snapshot.uniqueClassOrigin(generatedSource.mixinInternalName());
            boolean exactCodeSource = exactGeneratedClassCodeSource(
                    lookupClass, generatedSource, snapshot);
            authenticOrigin = generatedSource.generatedInternalName().equals(lookupInternalName)
                    && generatedSource.origin().equals(host.origin())
                    && generatedSource.origin().equals(sourceOrigin)
                    && generatedSource.origin().equals(mixinOrigin)
                    && snapshot.matchesClassDigest(generatedSource.origin(), generatedSource.sourceInternalName(),
                            generatedSource.rawClassDigest())
                    && snapshot.matchesClassDigest(generatedSource.origin(), generatedSource.mixinInternalName(),
                            generatedSource.mixinClassDigest())
                    && exactCodeSource;
        }
        if (!authenticOrigin || !snapshot.modIdsForOrigin(host.origin()).equals(host.modIds())) {
            reject(REJECTION_LOOKUP_HOST_ORIGIN, internalName);
            return null;
        }
        boolean runtimeArtifact = snapshot.runtimeArtifactForOrigin(host.origin()) != null;
        if (runtimeArtifact != host.trustedRuntimeArtifact()
                || runtimeArtifact == !host.modIds().isEmpty()) {
            reject(REJECTION_LOOKUP_HOST_CLASSIFICATION, internalName);
            return null;
        }
        return host;
    }

    private boolean exactGeneratedClassCodeSource(
            Class<?> type,
            RuntimeDefinitionSourceReceiptRegistry.MixinGeneratedSource source,
            RuntimeClassOriginSnapshot snapshot) {
        java.security.CodeSource codeSource = type.getProtectionDomain().getCodeSource();
        if (codeSource == null || codeSource.getLocation() == null) return true;
        Path codeSourceOrigin = snapshot.originForLocation(codeSource.getLocation());
        Path uniqueGeneratedOrigin = snapshot.uniqueClassOrigin(source.generatedInternalName());
        if (uniqueGeneratedOrigin != null) return uniqueGeneratedOrigin.equals(codeSourceOrigin);
        Path targetOrigin = snapshot.uniqueClassOrigin(source.targetInternalName());
        return codeSourceOrigin != null
                && (codeSourceOrigin.equals(targetOrigin) || codeSourceOrigin.equals(source.origin()));
    }

    private boolean reject(int reason, String internalName) {
        lastRejectedInternalNameHash = internalName == null ? 0 : internalName.hashCode();
        lastRejectionCode = reason;
        return false;
    }

    int lastRejectionCode() {
        return lastRejectionCode;
    }

    int lastRejectedInternalNameHash() {
        return lastRejectedInternalNameHash;
    }

    Class<?> lastRejectedLookupClass() {
        return lastRejectedLookupClass;
    }

    ClassLoader lastRejectedDefiningLoader() {
        return lastRejectedDefiningLoader;
    }

    int lastRejectedDefinitionFlags() {
        return lastRejectedDefinitionFlags;
    }

    int lastRejectedRouteCode() {
        return lastRejectedRouteCode;
    }

    int lastRejectedSourceReceiptCode() {
        return lastRejectedSourceReceiptCode;
    }

    int lastRejectedSourceReceiptEvidenceFlags() {
        return lastRejectedSourceReceiptEvidenceFlags;
    }

    int lastUnboundClassReceiptInternalNameHash() {
        return receipts.lastUnboundClassReceiptInternalNameHash();
    }

    int lastUnboundClassReceiptReason() {
        return receipts.lastUnboundClassReceiptReason();
    }

    int lastRejectedLookupReceiptFailureReason() {
        return lastRejectedLookupReceiptFailureReason;
    }

    int lastRejectedLookupReceiptOutcome() {
        return lastRejectedLookupReceiptOutcome;
    }

    int lastRejectedHiddenNameShapeCode() {
        return lastRejectedHiddenNameShapeCode;
    }

    private void captureJdkRuntimeHostRejection(
            Class<?> lookupClass,
            ClassLoader definingLoader,
            int definitionFlags,
            int routeCode) {
        if (!diagnosticCaptureEnabled) return;
        lastRejectedLookupClass = lookupClass;
        lastRejectedDefiningLoader = definingLoader;
        lastRejectedDefinitionFlags = definitionFlags;
        lastRejectedRouteCode = routeCode;
    }

    private static int hiddenNameShapeCode(String internalName) {
        if (internalName == null) return 0;
        if (internalName.startsWith("java/lang/invoke/LambdaForm$")) return 1;
        if (internalName.startsWith("java/lang/invoke/")) return 2;
        if (internalName.startsWith("java/")) return 3;
        return 4;
    }

    private static boolean isJdkSystemDomainLoader(ClassLoader loader) {
        return loader == null || loader == ClassLoader.getPlatformClassLoader();
    }

    private boolean isPinnedApplicationParentLoader(ClassLoader loader) {
        return loader != null && loader == snapshot.parentClassLoader();
    }

    private static boolean trustedJdkRuntimeLookupHost(
            ClassLoader definingLoader,
            Class<?> lookupClass,
            String internalName,
            ProtectionDomain protectionDomain,
            boolean systemDomainLoader,
            RuntimeDefinitionRoute route,
            int definitionFlags) {
        if (!systemDomainLoader || lookupClass == null || lookupClass.getClassLoader() != definingLoader
                || !RuntimeClassOriginSnapshot.isValidInternalClassName(
                        internalName, RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes())
                || !samePackage(lookupClass.getName().replace('.', '/'), internalName)) {
            return false;
        }
        Module module = lookupClass.getModule();
        if (!module.isNamed() || module.getLayer() != ModuleLayer.boot()
                || module.getClassLoader() != definingLoader) {
            return false;
        }
        if (route.isLambdaFormCodegen()) {
            if (!lookupClass.getName().equals("java.lang.invoke.LambdaForm")
                    || !internalName.startsWith("java/lang/invoke/LambdaForm$")
                    || definitionFlags != (JVM_HIDDEN_CLASS_FLAG | JVM17_ACCESS_VM_ANNOTATIONS_FLAG)) {
                return false;
            }
        }
        return definingLoader == null
                ? protectionDomain == null
                : lookupClass.getProtectionDomain() == protectionDomain;
    }

    private static boolean samePackage(String leftInternalName, String rightInternalName) {
        int leftSeparator = leftInternalName.lastIndexOf('/');
        int rightSeparator = rightInternalName.lastIndexOf('/');
        return leftSeparator == rightSeparator
                && (leftSeparator < 0 || leftInternalName.regionMatches(0, rightInternalName, 0, leftSeparator));
    }

    private static boolean isJdkDynamicProxyClass(String internalName, byte[] exactClassBytes) {
        if (!RuntimeClassOriginSnapshot.isValidInternalClassName(
                        internalName, RuntimeClassOriginSnapshot.DEFAULT_LIMITS.maximumClassNameBytes())
                || !hasGeneratedProxyName(internalName)) {
            return false;
        }
        Module proxyModule = java.lang.reflect.Proxy.class.getModule();
        if (java.lang.reflect.Proxy.class.getClassLoader() != null
                || !proxyModule.isNamed()
                || !"java.base".equals(proxyModule.getName())
                || proxyModule.getLayer() != ModuleLayer.boot()) {
            return false;
        }
        try {
            ClassReader classReader = new ClassReader(exactClassBytes);
            return internalName.equals(classReader.getClassName())
                    && "java/lang/reflect/Proxy".equals(classReader.getSuperName())
                    && classReader.getInterfaces().length > 0
                    && (classReader.getAccess() & Opcodes.ACC_FINAL) != 0;
        } catch (RuntimeException malformedClassFile) {
            return false;
        }
    }

    private static boolean hasGeneratedProxyName(String internalName) {
        int slash = internalName.lastIndexOf('/');
        String simpleName = internalName.substring(slash + 1);
        String prefix = "$Proxy";
        if (!simpleName.startsWith(prefix) || simpleName.length() == prefix.length()) return false;
        for (int index = prefix.length(); index < simpleName.length(); index++) {
            char character = simpleName.charAt(index);
            if (character < '0' || character > '9') return false;
        }
        return true;
    }
}
