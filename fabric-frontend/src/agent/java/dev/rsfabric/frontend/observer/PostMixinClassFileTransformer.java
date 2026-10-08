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
    private final List<String> includePrefixes;
    private final String probeClass;
    private final byte[] probeMarker;
    private final int maximumClasses;
    private final ConcurrentLinkedQueue<ClassObservation> observations = new ConcurrentLinkedQueue<>();
    private final AtomicInteger capturedClassCount = new AtomicInteger();
    private final AtomicLong droppedClassCount = new AtomicLong();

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

        observations.add(ClassObservation.capture(
                className,
                loader,
                classfileBuffer,
                probeClass,
                probeMarker));
        return null;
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
