package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class PostMixinClassFileTransformer implements ClassFileTransformer {
    private static final int MAXIMUM_MIXIN_METHODS_PER_CLASS = 4096;
    private static final long MAXIMUM_OBSERVED_MIXIN_METHODS = 65536;

    private final List<String> includePrefixes;
    private final String probeClass;
    private final byte[] probeMarker;
    private final int maximumClasses;
    private final Object observationLock = new Object();
    private final List<ClassObservation> observations = new ArrayList<>();
    private final Runnable afterMixinMethodReservation;
    private int reservedClassCount;
    private int inFlightClassObservationCount;
    private long reservedMixinMethodCount;
    private long droppedClassCount;
    private long droppedMixinMethodCount;
    private long mixinMethodParseFailureCount;
    private long invalidMixinMethodOwnerCount;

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
        this.probeClass = probeClass;
        this.probeMarker = ClassObservation.utf8(probeMarker);
        this.maximumClasses = maximumClasses;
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

        boolean committed = false;
        boolean methodCountReserved = false;
        int reservedMethods = 0;
        try {
            MixinMergedMethodReader.Result result = null;
            boolean parseFailed = false;
            try {
                result = MixinMergedMethodReader.read(
                        classfileBuffer, MAXIMUM_MIXIN_METHODS_PER_CLASS);
            } catch (RuntimeException | LinkageError malformedMixinMetadata) {
                parseFailed = true;
            }

            List<MixinMergedMethodReader.ObservedMethod> observedMixinMethods = List.of();
            if (result != null) {
                synchronized (observationLock) {
                    reservedMethods = reserveMixinMethods(result.methods().size());
                    reservedMixinMethodCount += reservedMethods;
                    methodCountReserved = true;
                }
                observedMixinMethods = result.methods().subList(0, reservedMethods);
                afterMixinMethodReservation.run();
            }

            ClassObservation observation = ClassObservation.capture(
                    className,
                    loader,
                    classfileBuffer,
                    probeClass,
                    probeMarker,
                    observedMixinMethods);

            synchronized (observationLock) {
                observations.add(observation);
                if (parseFailed) {
                    mixinMethodParseFailureCount++;
                }
                if (result != null) {
                    invalidMixinMethodOwnerCount += result.invalidOwnerCount();
                    droppedMixinMethodCount += result.omittedMethodCount()
                            + result.methods().size() - reservedMethods;
                }
                inFlightClassObservationCount--;
                committed = true;
            }
        } catch (RuntimeException | LinkageError observerFailure) {
            synchronized (observationLock) {
                if (methodCountReserved) {
                    reservedMixinMethodCount -= reservedMethods;
                }
                droppedClassCount++;
            }
        } finally {
            if (!committed) {
                synchronized (observationLock) {
                    inFlightClassObservationCount--;
                }
            }
        }
        return null;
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

    /** Must be called while holding {@link #observationLock}. */
    private int reserveMixinMethods(int requestedCount) {
        long available = MAXIMUM_OBSERVED_MIXIN_METHODS - reservedMixinMethodCount;
        return (int) Math.min(requestedCount, Math.max(available, 0));
    }

    String reportJson() {
        List<ClassObservation> sorted;
        int inFlightCount;
        long droppedClasses;
        long droppedMixinMethods;
        long parseFailures;
        long invalidOwners;
        synchronized (observationLock) {
            sorted = new ArrayList<>(observations);
            inFlightCount = inFlightClassObservationCount;
            droppedClasses = droppedClassCount;
            droppedMixinMethods = droppedMixinMethodCount;
            parseFailures = mixinMethodParseFailureCount;
            invalidOwners = invalidMixinMethodOwnerCount;
        }
        sorted.sort(Comparator
                .comparing(ClassObservation::internalName)
                .thenComparing(ClassObservation::loaderClass)
                .thenComparing(ClassObservation::loaderId));

        boolean probeMarkerObserved = sorted.stream().anyMatch(observation ->
                observation.internalName().equals(probeClass) && observation.probeMarkerPresent());
        long observedMixinMethods = sorted.stream()
                .mapToLong(observation -> observation.observedMixinMethods().size())
                .sum();
        boolean mixinMethodObservationsComplete = inFlightCount == 0
                && droppedClasses == 0
                && droppedMixinMethods == 0
                && invalidOwners == 0
                && parseFailures == 0;

        StringBuilder report = new StringBuilder(512)
                .append('{')
                .append("\"schemaVersion\":1,")
                .append("\"observer\":\"java.lang.instrument.ClassFileTransformer\",")
                .append("\"capturePoint\":\"class-definition-input\",")
                .append("\"probeClass\":").append(ClassObservation.jsonString(probeClass)).append(',')
                .append("\"probeMarker\":").append(ClassObservation.jsonString(new String(probeMarker, StandardCharsets.UTF_8)))
                .append(',')
                .append("\"probeMarkerObserved\":").append(probeMarkerObserved).append(',')
                .append("\"capturedClassCount\":").append(sorted.size()).append(',')
                .append("\"inFlightClassObservationCount\":").append(inFlightCount).append(',')
                .append("\"droppedClassCount\":").append(droppedClasses).append(',')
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
