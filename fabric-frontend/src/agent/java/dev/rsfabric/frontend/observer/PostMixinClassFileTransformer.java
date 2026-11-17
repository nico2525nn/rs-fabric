package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class PostMixinClassFileTransformer implements ClassFileTransformer {
    private static final int MAXIMUM_MIXIN_METHODS_PER_CLASS = 4096;
    private static final int MAXIMUM_CAPTURED_CLASSES = 65536;
    private static final int MAXIMUM_CLASS_FILE_BYTES = 8 * 1024 * 1024;
    private static final long MAXIMUM_CLASS_FILE_BYTES_PROCESSED = 128L * 1024 * 1024;
    private static final long MAXIMUM_CLASS_OBSERVATION_JSON_UTF8_BYTES = 8L * 1024 * 1024;
    private static final long MAXIMUM_REPORT_JSON_UTF8_BYTES =
            MAXIMUM_CLASS_OBSERVATION_JSON_UTF8_BYTES + 16L * 1024;
    private static final long MAXIMUM_OBSERVED_MIXIN_METHODS = 65536;
    private static final int MAXIMUM_REPORT_CONFIGURATION_FIELD_LENGTH = 1024;
    private static final Comparator<ClassObservation> OBSERVATION_ORDER = new Comparator<>() {
        @Override
        public int compare(ClassObservation left, ClassObservation right) {
            int internalNameOrder = left.internalName().compareTo(right.internalName());
            if (internalNameOrder != 0) return internalNameOrder;
            int loaderClassOrder = left.loaderClass().compareTo(right.loaderClass());
            if (loaderClassOrder != 0) return loaderClassOrder;
            return left.loaderId().compareTo(right.loaderId());
        }
    };

    private final List<String> includePrefixes;
    private final String probeClass;
    private final byte[] probeMarker;
    private final int maximumClasses;
    private final Object observationLock = new Object();
    private final List<ClassObservation> observations = new ArrayList<>();
    private final Runnable afterMixinMethodReservation;
    private int reservedClassCount;
    private int inFlightClassObservationCount;
    private long reservedClassFileBytesProcessed;
    private long reservedClassObservationJsonUtf8Bytes;
    private long reservedMixinMethodCount;
    private long droppedClassCount;
    private long droppedMixinMethodCount;
    private long mixinMethodParseFailureCount;
    private long invalidMixinMethodOwnerCount;
    private long oversizedClassFileCount;
    private long classFileProcessingBudgetExceededCount;

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses) {
        this(includePrefixes, probeClass, probeMarker, maximumClasses, () -> {});
    }

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses,
            Runnable afterMixinMethodReservation) {
        this.includePrefixes = List.copyOf(includePrefixes);
        this.probeClass = requireBoundedConfigurationField("probeClass", probeClass);
        String boundedProbeMarker = requireBoundedConfigurationField("probeMarker", probeMarker);
        this.probeMarker = ClassObservation.utf8(boundedProbeMarker);
        this.maximumClasses = Math.min(maximumClasses, MAXIMUM_CAPTURED_CLASSES);
        this.afterMixinMethodReservation = afterMixinMethodReservation;
    }

    @Override
    public byte[] transform(
            Module module,
            ClassLoader loader,
            String className,
            Class<?> classBeingRedefined,
            ProtectionDomain protectionDomain,
            byte[] classfileBuffer) {
        if (className == null || classfileBuffer == null || !isIncluded(className)) {
            return null;
        }

        if (!reserveClassObservation()) {
            return null;
        }

        boolean completed = false;
        boolean reservationsMade = false;
        boolean parseFailed = false;
        int reservedMethods = 0;
        long reservedJsonBytes = 0;
        MixinMergedMethodReader.Result result = null;
        try {
            if (classfileBuffer.length > MAXIMUM_CLASS_FILE_BYTES) {
                synchronized (observationLock) {
                    droppedClassCount++;
                    oversizedClassFileCount++;
                    inFlightClassObservationCount--;
                    completed = true;
                }
                return null;
            }
            if (!reserveClassFileBytes(classfileBuffer.length)) {
                synchronized (observationLock) {
                    droppedClassCount++;
                    classFileProcessingBudgetExceededCount++;
                    inFlightClassObservationCount--;
                    completed = true;
                }
                return null;
            }

            try {
                result = MixinMergedMethodReader.read(
                        classfileBuffer, MAXIMUM_MIXIN_METHODS_PER_CLASS);
            } catch (RuntimeException | LinkageError | StackOverflowError malformedMixinMetadata) {
                // Annotation element values are recursively decoded by ASM. A deeply nested
                // classfile annotation must fail closed as an incomplete observation instead
                // of escaping the transformer without updating its parse-failure counters.
                parseFailed = true;
            }

            ClassObservation baseObservation = ClassObservation.capture(
                    className,
                    loader,
                    classfileBuffer,
                    probeClass,
                    probeMarker,
                    List.of());
            long[] methodJsonBytes = methodJsonByteLengths(result);
            long baseJsonBytes = baseObservation.serializedJsonUtf8ByteLength();

            synchronized (observationLock) {
                long availableJsonBytes = MAXIMUM_CLASS_OBSERVATION_JSON_UTF8_BYTES
                        - reservedClassObservationJsonUtf8Bytes;
                // One spare byte per row accounts for a class-array comma, including the last row.
                long baseReservationBytes = baseJsonBytes + 1;
                if (baseReservationBytes > availableJsonBytes) {
                    droppedClassCount++;
                    recordMetadataCounters(result, parseFailed, 0);
                    inFlightClassObservationCount--;
                    completed = true;
                    return null;
                }

                long remainingMethodJsonBytes = availableJsonBytes - baseReservationBytes;
                int maximumByGlobalMethodCount = (int) Math.min(
                        result == null ? 0 : result.methods().size(),
                        Math.max(0, MAXIMUM_OBSERVED_MIXIN_METHODS - reservedMixinMethodCount));
                long methodReservationBytes = 0;
                for (int index = 0; index < maximumByGlobalMethodCount; index++) {
                    long methodWithSeparatorBytes = methodJsonBytes[index] + 1;
                    if (methodWithSeparatorBytes > remainingMethodJsonBytes - methodReservationBytes) {
                        break;
                    }
                    methodReservationBytes += methodWithSeparatorBytes;
                    reservedMethods++;
                }
                reservedJsonBytes = baseReservationBytes + methodReservationBytes;
                reservedClassObservationJsonUtf8Bytes += reservedJsonBytes;
                reservedMixinMethodCount += reservedMethods;
                reservationsMade = true;
            }

            afterMixinMethodReservation.run();
            List<MixinMergedMethodReader.ObservedMethod> observedMixinMethods = result == null
                    ? List.of()
                    : result.methods().subList(0, reservedMethods);
            ClassObservation observation = new ClassObservation(
                    baseObservation.internalName(),
                    baseObservation.loaderClass(),
                    baseObservation.loaderId(),
                    baseObservation.byteLength(),
                    baseObservation.classFileMajorVersion(),
                    baseObservation.sha256(),
                    baseObservation.probeMarkerPresent(),
                    List.copyOf(observedMixinMethods));

            synchronized (observationLock) {
                observations.add(observation);
                recordMetadataCounters(result, parseFailed, reservedMethods);
                inFlightClassObservationCount--;
                completed = true;
            }
            M3RustTimeTransformAdmission.recordObservation(
                    observation, classBeingRedefined == null, result, parseFailed, reservedMethods);
        } catch (RuntimeException | LinkageError observerFailure) {
            recordDroppedObservation(
                    result, parseFailed, reservationsMade, reservedJsonBytes, reservedMethods);
        } catch (Error fatalObserverFailure) {
            recordDroppedObservation(
                    result, parseFailed, reservationsMade, reservedJsonBytes, reservedMethods);
            throw fatalObserverFailure;
        } finally {
            if (!completed) {
                synchronized (observationLock) {
                    inFlightClassObservationCount--;
                }
            }
        }
        return null;
    }

    private void recordDroppedObservation(
            MixinMergedMethodReader.Result result,
            boolean parseFailed,
            boolean reservationsMade,
            long reservedJsonBytes,
            int reservedMethods) {
        synchronized (observationLock) {
            if (reservationsMade) {
                reservedClassObservationJsonUtf8Bytes -= reservedJsonBytes;
                reservedMixinMethodCount -= reservedMethods;
            }
            droppedClassCount++;
            recordMetadataCounters(result, parseFailed, 0);
        }
    }

    private static String requireBoundedConfigurationField(String field, String value) {
        if (value == null || value.length() > MAXIMUM_REPORT_CONFIGURATION_FIELD_LENGTH) {
            throw new IllegalArgumentException(field + " must be present and at most "
                    + MAXIMUM_REPORT_CONFIGURATION_FIELD_LENGTH + " characters");
        }
        return value;
    }

    private static long[] methodJsonByteLengths(MixinMergedMethodReader.Result result) {
        if (result == null || result.methods().isEmpty()) {
            return new long[0];
        }
        long[] lengths = new long[result.methods().size()];
        for (int index = 0; index < lengths.length; index++) {
            lengths[index] = ClassObservation.mixinMethodJsonUtf8ByteLength(result.methods().get(index));
        }
        return lengths;
    }

    private boolean reserveClassObservation() {
        synchronized (observationLock) {
            if (reservedClassCount >= maximumClasses) {
                droppedClassCount++;
                return false;
            }
            reservedClassCount++;
            inFlightClassObservationCount++;
            return true;
        }
    }

    private boolean reserveClassFileBytes(int classFileBytes) {
        synchronized (observationLock) {
            if (classFileBytes > MAXIMUM_CLASS_FILE_BYTES_PROCESSED - reservedClassFileBytesProcessed) {
                return false;
            }
            reservedClassFileBytesProcessed += classFileBytes;
            return true;
        }
    }

    /** Must be called while holding {@link #observationLock}. */
    private void recordMetadataCounters(
            MixinMergedMethodReader.Result result,
            boolean parseFailed,
            int retainedMethods) {
        if (parseFailed) {
            mixinMethodParseFailureCount++;
        }
        if (result != null) {
            invalidMixinMethodOwnerCount += result.invalidOwnerCount();
            droppedMixinMethodCount += result.omittedMethodCount()
                    + result.methods().size() - retainedMethods;
        }
    }

    String reportJson() {
        List<ClassObservation> sorted;
        int inFlightCount;
        long droppedClasses;
        long droppedMixinMethods;
        long parseFailures;
        long invalidOwners;
        long processedClassFileBytes;
        long reservedJsonBytes;
        long oversizedClasses;
        long processingBudgetExceeded;
        synchronized (observationLock) {
            sorted = new ArrayList<>(observations);
            inFlightCount = inFlightClassObservationCount;
            droppedClasses = droppedClassCount;
            droppedMixinMethods = droppedMixinMethodCount;
            parseFailures = mixinMethodParseFailureCount;
            invalidOwners = invalidMixinMethodOwnerCount;
            processedClassFileBytes = reservedClassFileBytesProcessed;
            reservedJsonBytes = reservedClassObservationJsonUtf8Bytes;
            oversizedClasses = oversizedClassFileCount;
            processingBudgetExceeded = classFileProcessingBudgetExceededCount;
        }
        sorted.sort(OBSERVATION_ORDER);

        boolean probeMarkerObserved = false;
        long observedMixinMethods = 0;
        for (ClassObservation observation : sorted) {
            if (observation.internalName().equals(probeClass) && observation.probeMarkerPresent()) {
                probeMarkerObserved = true;
            }
            observedMixinMethods += observation.observedMixinMethods().size();
        }
        boolean mixinMethodObservationsComplete = inFlightCount == 0
                && droppedClasses == 0
                && droppedMixinMethods == 0
                && invalidOwners == 0
                && parseFailures == 0
                && oversizedClasses == 0
                && processingBudgetExceeded == 0;

        StringBuilder report = new StringBuilder(512)
                .append('{')
                .append("\"schemaVersion\":1,")
                .append("\"observer\":\"java.lang.instrument.ClassFileTransformer\",")
                .append("\"capturePoint\":\"class-definition-input\",")
                .append("\"observationCompletenessScope\":\"snapshot-at-report-lock-acquisition\",")
                .append("\"loaderIdSemantics\":\"identity-hash-diagnostic-only\",")
                .append("\"maximumObservedClassFileBytes\":").append(MAXIMUM_CLASS_FILE_BYTES).append(',')
                .append("\"maximumObservedClassFileBytesTotal\":").append(MAXIMUM_CLASS_FILE_BYTES_PROCESSED).append(',')
                .append("\"observedClassFileBytesTotal\":").append(processedClassFileBytes).append(',')
                .append("\"maximumClassObservationJsonUtf8Bytes\":")
                .append(MAXIMUM_CLASS_OBSERVATION_JSON_UTF8_BYTES).append(',')
                .append("\"maximumReportJsonUtf8Bytes\":").append(MAXIMUM_REPORT_JSON_UTF8_BYTES).append(',')
                .append("\"reservedClassObservationJsonUtf8Bytes\":").append(reservedJsonBytes).append(',')
                .append("\"probeClass\":").append(ClassObservation.jsonString(probeClass)).append(',')
                .append("\"probeMarker\":").append(ClassObservation.jsonString(new String(probeMarker, StandardCharsets.UTF_8)))
                .append(',')
                .append("\"probeMarkerObserved\":").append(probeMarkerObserved).append(',')
                .append("\"capturedClassCount\":").append(sorted.size()).append(',')
                .append("\"inFlightClassObservationCount\":").append(inFlightCount).append(',')
                .append("\"droppedClassCount\":").append(droppedClasses).append(',')
                .append("\"oversizedClassFileCount\":").append(oversizedClasses).append(',')
                .append("\"classFileProcessingBudgetExceededCount\":").append(processingBudgetExceeded).append(',')
                .append("\"observedMixinMethodCount\":").append(observedMixinMethods).append(',')
                .append("\"droppedObservedMixinMethodCount\":").append(droppedMixinMethods).append(',')
                .append("\"mixinMethodParseFailureCount\":").append(parseFailures).append(',')
                .append("\"invalidObservedMixinOwnerCount\":").append(invalidOwners).append(',')
                .append("\"mixinMethodObservationsComplete\":")
                .append(mixinMethodObservationsComplete).append(',')
                .append("\"classes\":[");

        for (int index = 0; index < sorted.size(); index++) {
            if (index > 0) {
                report.append(',');
            }
            report.append(sorted.get(index).toJson());
        }
        return report.append("]}\n").toString();
    }

    private boolean isIncluded(String className) {
        for (String prefix : includePrefixes) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
