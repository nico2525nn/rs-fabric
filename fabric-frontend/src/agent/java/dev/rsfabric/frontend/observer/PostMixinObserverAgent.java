package dev.rsfabric.frontend.observer;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;

/** Captures metadata for class-definition bytes without modifying them. */
public final class PostMixinObserverAgent {
    private static final String OUTPUT_PROPERTY = "rsfabric.observer.output";
    private static final String PREFIXES_PROPERTY = "rsfabric.observer.includePrefixes";
    private static final String PROBE_CLASS_PROPERTY = "rsfabric.observer.probeClass";
    private static final String MARKER_PROPERTY = "rsfabric.observer.marker";
    private static final String MAXIMUM_PROPERTY = "rsfabric.observer.maxClasses";

    private PostMixinObserverAgent() {}

    public static void premain(String ignoredArguments, Instrumentation instrumentation) {
        String outputSetting = System.getProperty(OUTPUT_PROPERTY);
        if (outputSetting == null || outputSetting.isBlank()) {
            System.err.println("RS Fabric class observation disabled: " + OUTPUT_PROPERTY + " is unset");
            return;
        }

        List<String> includePrefixes = parsePrefixes(System.getProperty(
                PREFIXES_PROPERTY,
                "net/minecraft/"));
        String probeClass = System.getProperty(
                PROBE_CLASS_PROPERTY,
                "net/minecraft/server/MinecraftServer");
        String marker = System.getProperty(
                MARKER_PROPERTY,
                "rs-fabric-phase2-post-mixin-v1");
        int maximumClasses = parseMaximumClasses(System.getProperty(MAXIMUM_PROPERTY, "65536"));
        Path output = Path.of(outputSetting).toAbsolutePath().normalize();
        PostMixinClassFileTransformer transformer = new PostMixinClassFileTransformer(
                includePrefixes,
                probeClass,
                marker,
                maximumClasses);

        instrumentation.addTransformer(transformer, false);
        Runtime.getRuntime().addShutdownHook(new Thread(
                () -> writeReport(output, transformer.reportJson()),
                "rs-fabric-post-mixin-report"));
        System.err.printf("RS Fabric class observer active prefixes=%s probe=%s max=%d%n",
                includePrefixes, probeClass, maximumClasses);
    }

    private static List<String> parsePrefixes(String value) {
        List<String> prefixes = Arrays.stream(value.split("[,;]"))
                .map(String::trim)
                .filter(prefix -> !prefix.isEmpty())
                .toList();
        if (prefixes.isEmpty()) {
            throw new IllegalArgumentException(PREFIXES_PROPERTY + " must contain at least one prefix");
        }
        return prefixes;
    }

    private static int parseMaximumClasses(String value) {
        final int maximum;
        try {
            maximum = Integer.parseInt(value);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(MAXIMUM_PROPERTY + " must be a positive integer", error);
        }
        if (maximum < 1) {
            throw new IllegalArgumentException(MAXIMUM_PROPERTY + " must be a positive integer");
        }
        return maximum;
    }

    private static void writeReport(Path output, String reportJson) {
        Path parent = output.getParent();
        Path temporary = output.resolveSibling(output.getFileName() + ".tmp");
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(temporary, reportJson, StandardCharsets.UTF_8);
            try {
                Files.move(temporary, output,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING);
            }
            System.err.printf("RS Fabric class observation written: %s%n", output);
        } catch (IOException error) {
            System.err.printf("RS Fabric class observation failed: %s%n", error);
            error.printStackTrace(System.err);
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanupError) {
                error.addSuppressed(cleanupError);
            }
        }
    }
}
