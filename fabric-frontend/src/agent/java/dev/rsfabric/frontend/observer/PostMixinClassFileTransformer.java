package dev.rsfabric.frontend.observer;

import java.lang.instrument.ClassFileTransformer;
import java.nio.charset.StandardCharsets;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class PostMixinClassFileTransformer implements ClassFileTransformer {
    private static final int MAXIMUM_MIXIN_METHODS_PER_CLASS = 4096;
    private static final long MAXIMUM_OBSERVED_MIXIN_METHODS = 65536;

    private final List<String> includePrefixes;
    private final String probeClass;
    private final byte[] probeMarker;
    private final int maximumClasses;
    private final ConcurrentLinkedQueue<ClassObservation> observations = new ConcurrentLinkedQueue<>();
    private final AtomicInteger capturedClassCount = new AtomicInteger();
    private final AtomicLong droppedClassCount = new AtomicLong();
    private final AtomicLong observedMixinMethodCount = new AtomicLong();
    private final AtomicLong droppedMixinMethodCount = new AtomicLong();
    private final AtomicLong mixinMethodParseFailureCount = new AtomicLong();

    PostMixinClassFileTransformer(
            List<String> includePrefixes,
            String probeClass,
            String probeMarker,
            int maximumClasses) {
        this.includePrefixes = List.copyOf(includePrefixes);
        this.probeClass = probeClass;
        this.probeMarker = ClassObservation.utf8(probeMarker);
        this.maximumClasses = maximumClasses;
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

        int slot = capturedClassCount.getAndIncrement();
        if (slot >= maximumClasses) {
            capturedClassCount.decrementAndGet();
            droppedClassCount.incrementAndGet();
            return null;
        }

        List<MixinMergedMethodReader.ObservedMethod> observedMixinMethods = List.of();
        try {
            MixinMergedMethodReader.Result result = MixinMergedMethodReader.read(
                    classfileBuffer, MAXIMUM_MIXIN_METHODS_PER_CLASS);
            int allowedMethods = reserveMixinMethods(result.methods().size());
            observedMixinMethods = result.methods().subList(0, allowedMethods);
            droppedMixinMethodCount.addAndGet(result.omittedMethodCount()
                    + result.methods().size() - allowedMethods);
        } catch (RuntimeException | LinkageError malformedMixinMetadata) {
            mixinMethodParseFailureCount.incrementAndGet();
        }

        observations.add(ClassObservation.capture(
                className,
                loader,
                classfileBuffer,
                probeClass,
                probeMarker,
                observedMixinMethods));
        return null;
    }

    private int reserveMixinMethods(int requestedCount) {
        long current;
        long updated;
        do {
            current = observedMixinMethodCount.get();
            long available = MAXIMUM_OBSERVED_MIXIN_METHODS - current;
            int granted = (int) Math.min(requestedCount, Math.max(available, 0));
            if (granted == 0) {
                return 0;
            }
            updated = current + granted;
            if (observedMixinMethodCount.compareAndSet(current, updated)) {
                return granted;
            }
        } while (true);
    }

    String reportJson() {
        List<ClassObservation> sorted = new ArrayList<>(observations);
        sorted.sort(Comparator
                .comparing(ClassObservation::internalName)
                .thenComparing(ClassObservation::loaderClass)
                .thenComparing(ClassObservation::loaderId));

        boolean probeMarkerObserved = sorted.stream().anyMatch(observation ->
                observation.internalName().equals(probeClass) && observation.probeMarkerPresent());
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
                .append("\"droppedClassCount\":").append(droppedClassCount.get()).append(',')
                .append("\"observedMixinMethodCount\":").append(observedMixinMethodCount.get()).append(',')
                .append("\"droppedObservedMixinMethodCount\":").append(droppedMixinMethodCount.get()).append(',')
                .append("\"mixinMethodParseFailureCount\":").append(mixinMethodParseFailureCount.get()).append(',')
                .append("\"mixinMethodObservationsComplete\":")
                .append(droppedClassCount.get() == 0
                        && droppedMixinMethodCount.get() == 0
                        && mixinMethodParseFailureCount.get() == 0).append(',')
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
